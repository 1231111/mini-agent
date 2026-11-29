package com.miniagent.agent.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The run journal is the recovery boundary: an expired record is only removed after the
 * named container and staging directory have been independently proven gone.
 */
class SandboxRunJournalTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IMAGE = "busybox@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec";
    @TempDir Path data;
    private SandboxProperties properties;
    private Path workspace;
    private String previousData;

    @BeforeEach
    void setUp() throws Exception {
        previousData = System.getProperty("miniagent.data.dir");
        System.setProperty("miniagent.data.dir", data.toRealPath().toString());
        workspace = Files.createDirectories(data.resolve("workspace/7")).toRealPath();
        properties = new SandboxProperties();
        properties.setMode("test");
        properties.setImage(IMAGE);
        properties.setRuntimeExecutable(Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString());
        properties.setRuntimeEndpoint(System.getProperty("os.name", "").toLowerCase().contains("win")
                ? "npipe:////./pipe/docker_engine" : "unix:///run/user/1000/docker.sock");
        properties.setReceiptSigningKey("journal-test-signing-key-with-at-least-32-characters");
    }

    @AfterEach
    void tearDown() {
        if (previousData == null) System.clearProperty("miniagent.data.dir");
        else System.setProperty("miniagent.data.dir", previousData);
    }

    @Test
    void expiredSameScopeOrphanIsRemovedOnlyAfterAllEvidenceConfirmsCleanup() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        SandboxRunJournal journal = new SandboxRunJournal(properties, runtime, fixedClock(1_000_000));
        runtime.scope = journal.scopeId();
        String id = UUID.randomUUID().toString();
        journal.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        expire(journal, id);

        assertThat(journal.reapExpired()).isEqualTo(1);
        assertThat(journal.isBlocked()).isFalse();
        assertThat(Files.exists(journal.directory().resolve(id + ".json"))).isFalse();
        assertThat(runtime.operations).containsSubsequence("container", "inspect", "rm", "container");
    }

    @Test
    void differentWorkerScopeLeavesAnotherWorkerJournalUntouched() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        SandboxRunJournal owner = new SandboxRunJournal(properties, runtime, fixedClock(2_000_000));
        runtime.scope = owner.scopeId();
        String id = UUID.randomUUID().toString();
        owner.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        expire(owner, id);

        SandboxProperties otherProperties = configured();
        otherProperties.setWorkerId("worker-b");
        SandboxRunJournal other = new SandboxRunJournal(otherProperties, runtime, fixedClock(2_000_000));
        assertThat(other.reapExpired()).isZero();
        assertThat(Files.exists(owner.directory().resolve(id + ".json"))).isTrue();
        assertThat(owner.reapExpired()).isEqualTo(1);
    }

    @Test
    void scheduledReaperPublishesLastSuccessfulScanWithoutStoringFilesystemDetails() throws Exception {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        SandboxRunJournal journal = new SandboxRunJournal(properties, new FakeRuntime(),
                Clock.fixed(now, ZoneOffset.UTC));

        journal.scheduledReap();

        assertThat(journal.isBlocked()).isFalse();
        assertThat(journal.reaperStatus().lastAttemptAt()).isEqualTo(now);
        assertThat(journal.reaperStatus().lastSuccessfulAt()).isEqualTo(now);
        assertThat(journal.reaperStatus().lastFailedAt()).isNull();
        assertThat(journal.reaperStatus().lastFailureReason()).isEqualTo("not_checked");
    }

    @Test
    void scheduledReaperPublishesBoundedFailureCodeAndKeepsDispatchBlocked() throws Exception {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        SandboxRunJournal journal = new SandboxRunJournal(properties, new FakeRuntime(),
                Clock.fixed(now, ZoneOffset.UTC));
        Files.writeString(journal.directory().resolve("corrupt-path-secret.json"), "not-json");

        journal.scheduledReap();

        assertThat(journal.isBlocked()).isTrue();
        assertThat(journal.reaperStatus().lastAttemptAt()).isEqualTo(now);
        assertThat(journal.reaperStatus().lastSuccessfulAt()).isNull();
        assertThat(journal.reaperStatus().lastFailedAt()).isEqualTo(now);
        assertThat(journal.reaperStatus().lastFailureReason()).isEqualTo("reconciliation_io_failure");
        assertThat(journal.reaperStatus().lastFailureReason()).doesNotContain("corrupt-path-secret");
    }

    @Test
    void competingReaperLockDefersCleanupAndTemporarilyBlocksNewWork() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        SandboxRunJournal journal = new SandboxRunJournal(properties, runtime, fixedClock(3_000_000));
        runtime.scope = journal.scopeId();
        String id = UUID.randomUUID().toString();
        journal.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        expire(journal, id);
        try (FileChannel channel = FileChannel.open(SandboxRunJournal.reaperLock(journal.directory(), id),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            assertThat(journal.reapExpired()).isZero();
            assertThat(journal.isBlocked()).isTrue();
        }
        assertThat(journal.reapExpired()).isEqualTo(1);
    }

    @Test
    void cleanupFailureBlocksDispatchAndKeepsRecordForOperatorReconciliation() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        runtime.rmSucceeds = false;
        SandboxRunJournal journal = new SandboxRunJournal(properties, runtime, fixedClock(4_000_000));
        runtime.scope = journal.scopeId();
        String id = UUID.randomUUID().toString();
        journal.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        expire(journal, id);

        assertThat(journal.reapExpired()).isZero();
        assertThat(journal.isBlocked()).isTrue();
        assertThat(Files.exists(journal.directory().resolve(id + ".json"))).isTrue();
        assertThatThrownBy(() -> journal.reserve(UUID.randomUUID().toString(), "container", 7, "session-a", workspace, 1))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("cleanup remains uncertain");
    }

    @Test
    void malformedJournalBlocksStartupInsteadOfDispatchingBlindly() throws Exception {
        SandboxRunJournal journal = new SandboxRunJournal(properties, new FakeRuntime(), fixedClock(5_000_000));
        Files.createDirectories(journal.directory());
        Files.writeString(journal.directory().resolve(UUID.randomUUID() + ".json"), "{not-json");
        journal.scheduledReap();
        assertThat(journal.isBlocked()).isTrue();
    }

    @Test
    void futureLeaseIsNeverReapedByASecondReplicaOfTheSameWorker() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        SandboxRunJournal owner = new SandboxRunJournal(properties, runtime, fixedClock(6_000_000));
        String id = UUID.randomUUID().toString();
        owner.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 300);
        SandboxRunJournal second = new SandboxRunJournal(properties, runtime, fixedClock(6_000_100));
        second.startup();
        assertThat(second.isBlocked()).isFalse();
        assertThat(runtime.operations).isEmpty();
        assertThat(Files.exists(owner.directory().resolve(id + ".json"))).isTrue();
    }

    @Test
    void differentJvmIdentityDoesNotOverrideAnUnexpiredNativeLease() {
        ObjectNode run = JSON.createObjectNode();
        run.put("workerInstanceId", UUID.randomUUID().toString());
        run.put("expiresAtEpochMs", 7_000_000);

        assertThat(SandboxRunJournal.leaseExpired(run, 6_999_999)).isFalse();
        assertThat(SandboxRunJournal.leaseExpired(run, 7_000_000)).isTrue();
    }

    @Test
    void cleanupUnknownSurvivesRestartAndOnlySuccessfulReconciliationUnblocks() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        SandboxRunJournal owner = new SandboxRunJournal(properties, runtime, fixedClock(7_000_000));
        runtime.scope = owner.scopeId();
        String id = UUID.randomUUID().toString();
        owner.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        owner.complete(id, false);
        SandboxRunJournal restarted = new SandboxRunJournal(properties, runtime, fixedClock(7_000_100));
        restarted.startup();
        assertThat(restarted.isBlocked()).isTrue();
        assertThat(runtime.operations).isEmpty();
        expire(restarted, id);
        restarted.scheduledReap();
        assertThat(restarted.isBlocked()).isFalse();
        assertThat(Files.exists(owner.directory().resolve(id + ".json"))).isFalse();
    }

    @Test
    void matchingNameWithWrongScopeLabelCannotBeRemoved() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        runtime.scope = "0".repeat(64);
        SandboxRunJournal journal = new SandboxRunJournal(properties, runtime, fixedClock(8_000_000));
        String id = UUID.randomUUID().toString();
        journal.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        expire(journal, id);
        assertThat(journal.reapExpired()).isZero();
        assertThat(journal.isBlocked()).isTrue();
        assertThat(runtime.operations).doesNotContain("rm");
    }

    @Test
    void failedListCannotProveContainerAbsence() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        runtime.listSucceeds = false;
        SandboxRunJournal journal = new SandboxRunJournal(properties, runtime, fixedClock(9_000_000));
        String id = UUID.randomUUID().toString();
        journal.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        expire(journal, id);
        assertThat(journal.reapExpired()).isZero();
        assertThat(journal.isBlocked()).isTrue();
        assertThat(Files.exists(journal.directory().resolve(id + ".json"))).isTrue();
    }

    @Test
    void missingLeaseFieldDoesNotSilentlyCreateAnImmortalOrphan() throws Exception {
        SandboxRunJournal journal = new SandboxRunJournal(properties, new FakeRuntime(), fixedClock(10_000_000));
        String id = UUID.randomUUID().toString();
        journal.reserve(id, "miniagent-sandbox-" + id, 7, "session-a", workspace, 1);
        Path file = journal.directory().resolve(id + ".json");
        ObjectNode record = (ObjectNode) JSON.readTree(Files.readString(file));
        record.remove("expiresAtEpochMs");
        Files.writeString(file, record.toString());
        journal.startup();
        assertThat(journal.isBlocked()).isTrue();
    }

    @Test
    void reaperLockFilesStayBoundedAcrossManyCompletedExecutionIds() throws Exception {
        SandboxRunJournal journal = new SandboxRunJournal(properties, new FakeRuntime(), fixedClock(11_000_000));
        Path directory = journal.directory();
        for (int i = 0; i < 300; i++) {
            Path lock = SandboxRunJournal.reaperLock(directory, UUID.randomUUID().toString());
            try (FileChannel ignored = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { }
        }
        try (var files = Files.list(directory)) {
            var lockFiles = files.map(path -> path.getFileName().toString())
                    .filter(name -> name.matches("reaper-[0-9a-f]{2}\\.lock"))
                    .toList();
            assertThat(lockFiles).isNotEmpty().hasSizeLessThanOrEqualTo(256);
            assertThat(lockFiles).noneMatch(name -> name.matches("[a-f0-9-]{36}\\.lock"));
        }
    }

    private void expire(SandboxRunJournal journal, String id) throws Exception {
        Path file = journal.directory().resolve(id + ".json");
        ObjectNode record = (ObjectNode) JSON.readTree(Files.readString(file));
        record.put("expiresAtEpochMs", 0);
        Files.writeString(file, JSON.writeValueAsString(record), StandardOpenOption.TRUNCATE_EXISTING);
    }

    private SandboxProperties configured() {
        SandboxProperties result = new SandboxProperties();
        result.setMode(properties.getMode()); result.setImage(properties.getImage());
        result.setRuntimeExecutable(properties.getRuntimeExecutable());
        result.setRuntimeEndpoint(properties.getRuntimeEndpoint());
        result.setReceiptSigningKey(properties.getReceiptSigningKey());
        return result;
    }

    private static Clock fixedClock(long millis) {
        return Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
    }

    static final class FakeRuntime implements ContainerRuntime {
        final java.util.ArrayList<String> operations = new java.util.ArrayList<>();
        boolean rmSucceeds = true;
        boolean present = true;
        boolean listSucceeds = true;
        String scope;

        @Override
        public Reply call(List<String> arguments, Duration timeout, int captureBytes, int hardBytes) {
            String operation = arguments.getFirst();
            operations.add(operation);
            return switch (operation) {
                case "container" -> listSucceeds ? ok(present ? "container-id\n" : "")
                        : new Reply(1, "daemon unavailable", 18, false, false, false, false);
                case "inspect" -> ok("{\"miniagent.sandbox\":\"true\",\"miniagent.sandbox.scope\":\""
                        + scope + "\"}");
                case "rm" -> { if (rmSucceeds) { present = false; yield ok(""); }
                    yield new Reply(1, "remove failed", 12, false, false, false, false); }
                default -> ok("");
            };
        }

        private static Reply ok(String output) {
            return new Reply(0, output, output.length(), false, false, false, false);
        }
    }
}
