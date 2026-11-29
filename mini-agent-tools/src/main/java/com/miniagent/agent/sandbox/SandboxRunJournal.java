package com.miniagent.agent.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.io.AgentDataPaths;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Durable, expiring execution leases. A different replica cannot reap an unexpired run. */
@Component
public class SandboxRunJournal {
    private static final Logger LOG = LoggerFactory.getLogger(SandboxRunJournal.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int REAPER_LOCK_SHARDS = 256;
    private final String workerInstanceId = UUID.randomUUID().toString();
    private final SandboxProperties properties;
    private final ContainerRuntime testRuntime;
    private final Clock clock;
    private volatile boolean blocked;
    private volatile ReaperStatus reaperStatus = new ReaperStatus(null, null, null, 0, "not_checked");

    /** Safe operational state; deliberately excludes paths and exception messages. */
    public record ReaperStatus(Instant lastAttemptAt, Instant lastSuccessfulAt,
                               Instant lastFailedAt, int lastReapedCount, String lastFailureReason) { }
    public SandboxRunJournal(SandboxProperties properties) { this(properties, null, Clock.systemUTC()); }
    @org.springframework.beans.factory.annotation.Autowired
    public SandboxRunJournal(SandboxProperties properties, AgentDataPaths dataPaths) {
        this(properties, null, Clock.systemUTC());
        // Ensure the data-root system property exists before startup reconciliation.
        dataPaths.root();
    }
    public SandboxRunJournal(SandboxProperties properties, ContainerRuntime runtime, Clock clock) {
        this.properties = properties; this.testRuntime = runtime; this.clock = clock;
    }
    public boolean isBlocked() { return blocked; }
    public ReaperStatus reaperStatus() { return reaperStatus; }

    @PostConstruct public void startup() { scheduledReap(); }
    @Scheduled(fixedDelayString = "${agent.tools.sandbox.reaper-delay-ms:30000}", initialDelayString = "${agent.tools.sandbox.reaper-delay-ms:30000}")
    public void scheduledReap() {
        if (!properties.enabled() || (!properties.isLinuxBubblewrapMode() && testRuntime == null)) return;
        Instant attemptedAt = clock.instant();
        try {
            int reaped = reapExpired();
            if (blocked) {
                recordReapFailure(attemptedAt, reaped, "cleanup_unconfirmed");
                LOG.error("Sandbox orphan reconciliation is incomplete; new sandbox executions are blocked");
            } else {
                ReaperStatus previous = reaperStatus;
                reaperStatus = new ReaperStatus(attemptedAt, clock.instant(), previous.lastFailedAt(),
                        reaped, previous.lastFailureReason());
            }
        } catch (Exception unavailable) {
            blocked = true;
            String reason = unavailable instanceof SecurityException
                    ? "reconciliation_policy_failure"
                    : unavailable instanceof IOException ? "reconciliation_io_failure"
                    : "reconciliation_failure";
            recordReapFailure(attemptedAt, 0, reason);
            LOG.error("Sandbox orphan reconciliation is unavailable; new sandbox executions are blocked: {}",
                    unavailable.getClass().getSimpleName());
        }
    }

    private void recordReapFailure(Instant attemptedAt, int reaped, String reason) {
        ReaperStatus previous = reaperStatus;
        reaperStatus = new ReaperStatus(attemptedAt, previous.lastSuccessfulAt(), clock.instant(),
                reaped, reason);
    }

    public String scopeId() throws IOException {
        String backendScope = properties.isLinuxBubblewrapMode() ? "linux-bwrap-v1" : properties.getRuntimeEndpoint();
        return WorkspaceSandbox.sha256(dataRoot().toString() + "\n" + backendScope + "\n" + properties.getWorkerId());
    }

    public synchronized void reserve(String id, String container, long owner, String session, Path workspace, int timeoutSeconds) throws IOException {
        reapExpired();
        if (blocked) throw new IOException("sandbox cleanup remains uncertain; operator reconciliation is required");
        requireId(id);
        if (!Objects.equals(container, "miniagent-sandbox-" + id) || owner <= 0 || session == null
                || !session.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,199}")
                || timeoutSeconds < 1 || timeoutSeconds > SandboxExecParams.MAX_TIMEOUT_SECONDS)
            throw new IOException("invalid sandbox reservation identity or budget");
        ObjectNode run = JSON.createObjectNode();
        run.put("schemaVersion", 1); run.put("executionId", id); run.put("scopeId", scopeId());
        run.put("container", container); run.put("backend", properties.isLinuxBubblewrapMode() ? "linux-bwrap" : "docker");
        run.put("workerInstanceId", workerInstanceId); run.put("ownerId", owner); run.put("sessionId", session);
        run.put("workspace", workspace.toAbsolutePath().normalize().toString());
        run.put("staging", dataRoot().resolve("sandbox-staging/run-" + id).toString());
        run.put("expiresAtEpochMs", clock.millis() + Duration.ofSeconds(timeoutSeconds + SandboxExecParams.OUTER_MARGIN_SECONDS + 30).toMillis());
        run.put("state", "PREPARED"); run.put("sourceSnapshotSha256", "");
        persist(file(id), run, false);
    }

    public void sourceStaged(String id, String sourceHash) throws IOException {
        Path file = file(id); ObjectNode run = read(file);
        run.put("sourceSnapshotSha256", sourceHash); run.put("state", "RUNNING"); persist(file, run, true);
    }

    public synchronized void complete(String id, boolean cleanupConfirmed) throws IOException {
        if (!cleanupConfirmed) blocked = true;
        try {
            Path file = file(id);
            if (!Files.exists(file)) return;
            if (cleanupConfirmed) { Files.delete(file); forceDirectory(file.getParent()); return; }
            ObjectNode run = read(file); run.put("state", "CLEANUP_UNKNOWN"); persist(file, run, true);
        } catch (IOException | RuntimeException failedJournal) {
            blocked = true;
            throw failedJournal;
        }
    }

    public synchronized int reapExpired() throws IOException {
        if (!properties.enabled() || (!properties.isLinuxBubblewrapMode() && testRuntime == null)) return 0;
        // An exception must retain the fail-closed state until a subsequent complete scan succeeds.
        blocked = true;
        properties.requireValid();
        Path journal = directory();
        int count = 0; boolean uncertain = false;
        try (var files = Files.list(journal)) {
            for (Path file : files.filter(path -> path.getFileName().toString().endsWith(".json")).toList()) {
                ObjectNode run = read(file);
                validateRecord(file, run);
                if (!scopeId().equals(run.path("scopeId").asText())) continue;
                // A different JVM instance ID is not proof that its worker crashed. In particular,
                // replicas may share this data root and worker ID while a lease is still active.
                // Let the bounded lease expire before attempting platform-level cleanup.
                if (!leaseExpired(run, clock.millis())) {
                    if ("CLEANUP_UNKNOWN".equals(run.path("state").asText())) uncertain = true;
                    continue;
                }
                String id = run.path("executionId").asText(); requireId(id);
                if (!file.getFileName().toString().equals(id + ".json")) throw new IOException("sandbox journal identity mismatch");
                try (FileChannel channel = FileChannel.open(reaperLock(journal, id), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                    FileLock lock;
                    try { lock = channel.tryLock(); } catch (OverlappingFileLockException busy) { uncertain = true; continue; }
                    if (lock == null) { uncertain = true; continue; }
                    try (lock) {
                        if (!Files.exists(file)) continue;
                        ObjectNode current = read(file);
                        validateRecord(file, current);
                        if (!leaseExpired(current, clock.millis())) continue;
                        if (reap(current)) { Files.deleteIfExists(file); forceDirectory(journal); count++; }
                        else uncertain = true;
                    }
                }
            }
        }
        blocked = uncertain;
        return count;
    }

    private boolean reap(ObjectNode run) throws IOException {
        String id = run.path("executionId").asText();
        String container = "miniagent-sandbox-" + id;
        if (!container.equals(run.path("container").asText())) throw new IOException("sandbox container identity mismatch");
        if (properties.isLinuxBubblewrapMode()) {
            if (!"linux-bwrap".equals(run.path("backend").asText())
                    || !run.path("workerInstanceId").asText().matches("[a-f0-9-]{36}"))
                return false;
            if (!LinuxBubblewrapBackend.stopAndConfirmUnit(container)) return false;
            Path expected = dataRoot().resolve("sandbox-staging/run-" + id);
            if (!expected.toString().equals(run.path("staging").asText())) return false;
            if (Files.exists(expected, LinkOption.NOFOLLOW_LINKS)) {
                if (!expected.equals(expected.toRealPath())) return false;
                WorkspaceSandbox.deleteTree(expected);
            }
            return true;
        }
        ContainerRuntime runtime = testRuntime;
        if (runtime == null) throw new IOException("no supported non-Docker sandbox runtime is configured");
        try {
            ContainerRuntime.Reply listed = call(runtime, List.of("container", "ls", "--all", "--filter", "name=^/" + container + "$", "--format", "{{.ID}}"));
            if (!listed.ok()) return false;
            if (!listed.output().isBlank()) {
                ContainerRuntime.Reply labels = call(runtime, List.of("inspect", "--format", "{{json .Config.Labels}}", container));
                if (!labels.ok()) return false;
                JsonNode parsed = JSON.readTree(labels.output());
                if (parsed == null || !"true".equals(parsed.path("miniagent.sandbox").asText())
                        || !scopeId().equals(parsed.path("miniagent.sandbox.scope").asText())) return false;
                call(runtime, List.of("rm", "--force", "--volumes", container));
                ContainerRuntime.Reply after = call(runtime, List.of("container", "ls", "--all", "--filter", "name=^/" + container + "$", "--format", "{{.ID}}"));
                if (!after.ok() || !after.output().isBlank()) return false;
            }
            Path expected = dataRoot().resolve("sandbox-staging/run-" + id);
            if (!expected.toString().equals(run.path("staging").asText())) return false;
            if (Files.exists(expected, LinkOption.NOFOLLOW_LINKS)) {
                if (!expected.equals(expected.toRealPath())) return false;
                WorkspaceSandbox.deleteTree(expected);
            }
            return true;
        } catch (Exception unconfirmed) { return false; }
    }

    private static ContainerRuntime.Reply call(ContainerRuntime runtime, List<String> args) throws IOException {
        return runtime.call(args, Duration.ofSeconds(8), 16 * 1024, 32 * 1024);
    }
    static Path reaperLock(Path journal, String id) throws IOException {
        requireId(id);
        int shard = id.hashCode() & (REAPER_LOCK_SHARDS - 1);
        return journal.resolve("reaper-" + String.format(Locale.ROOT, "%02x", shard) + ".lock");
    }
    static boolean leaseExpired(ObjectNode run, long nowEpochMs) {
        return run.path("expiresAtEpochMs").asLong(Long.MAX_VALUE) <= nowEpochMs;
    }
    private Path file(String id) throws IOException { requireId(id); return directory().resolve(id + ".json"); }
    public Path directory() throws IOException {
        Path root = dataRoot().resolve("sandbox-runs"); Files.createDirectories(root);
        if (!root.equals(root.toRealPath())) throw new IOException("sandbox journal root is linked");
        SandboxFilesystemPermissions.ownerOnlyDirectory(root);
        return root;
    }
    private static Path dataRoot() throws IOException {
        String configured = System.getProperty("miniagent.data.dir", "");
        if (configured.isBlank()) throw new IOException("sandbox data directory is missing");
        Path root = Path.of(configured).toAbsolutePath().normalize();
        if (!Files.isDirectory(root) || !root.equals(root.toRealPath())) throw new IOException("sandbox data directory is absent or linked");
        return root;
    }
    private static ObjectNode read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())
                || Files.size(file) > 16 * 1024) throw new IOException("invalid sandbox run journal");
        JsonNode value = JSON.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(Files.readString(file));
        if (!(value instanceof ObjectNode object)) throw new IOException("invalid sandbox run journal");
        return object;
    }
    private static void persist(Path file, ObjectNode record, boolean replace) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(record)); while (bytes.hasRemaining()) channel.write(bytes); channel.force(true);
            }
            if (replace) Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
            forceDirectory(file.getParent());
        } finally { Files.deleteIfExists(temp); }
    }
    private static void forceDirectory(Path directory) throws IOException {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"))
            try (FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) { parent.force(true); }
    }
    private static void validateRecord(Path file, ObjectNode run) throws IOException {
        String id = run.path("executionId").asText(); requireId(id);
        if (!file.getFileName().toString().equals(id + ".json") || run.path("schemaVersion").asInt() != 1
                || !run.path("scopeId").asText().matches("[a-f0-9]{64}")
                || !run.path("expiresAtEpochMs").isIntegralNumber() || run.path("expiresAtEpochMs").asLong() < 0
                || !Set.of("PREPARED", "RUNNING", "CLEANUP_UNKNOWN").contains(run.path("state").asText())
                || !run.path("ownerId").isIntegralNumber() || run.path("ownerId").asLong() <= 0
                || !run.path("sessionId").asText().matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,199}"))
            throw new IOException("invalid sandbox run journal fields");
    }
    private static void requireId(String id) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new IOException("invalid sandbox run id");
    }
}
