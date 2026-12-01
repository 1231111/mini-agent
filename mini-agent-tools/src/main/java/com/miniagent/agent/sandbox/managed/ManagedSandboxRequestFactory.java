package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.artifact.SandboxBundleCodec;
import com.miniagent.agent.sandbox.spi.SandboxCapability;
import com.miniagent.agent.sandbox.spi.SandboxCommand;
import com.miniagent.agent.sandbox.spi.SandboxCommandArgument;
import com.miniagent.agent.sandbox.spi.SandboxEgressPolicy;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionPolicy;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.sandbox.spi.SandboxResourceLimits;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.effect.NativeSandboxSnapshotReader;
import com.miniagent.common.context.OwnerContext;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Builds a fixed offline VM request from authenticated context and a stable workspace snapshot.
 * Arbitrary command text is stored only as a bounded CAS bundle entry; the provider receives a
 * profile id and a workspace-relative script reference, never executable text or a host path.
 */
public final class ManagedSandboxRequestFactory {
    public static final String EXECUTABLE_PROFILE = "offline-shell-script-v1";
    public static final String POLICY_PROFILE = "offline-managed-vm-v1";
    public static final int MAX_COMMAND_BYTES = 64 * 1024;
    public static final int MAX_TIMEOUT_SECONDS = 300;
    public static final String COMMAND_DIRECTORY = ".miniagent-sandbox";

    private static final Pattern OWNER_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final long MAXIMUM_MEMORY_BYTES = 1024L * 1024 * 1024;
    private static final long MAXIMUM_SCRATCH_BYTES = 128L * 1024 * 1024;
    private static final int MAXIMUM_PROCESSES = 128;
    private static final long MAXIMUM_OUTPUT_BYTES = 4L * 1024 * 1024;
    private static final long MAXIMUM_CPU_MILLIS = 300_000;
    private static final long MAXIMUM_TIMEOUT_MILLIS = 300_000;
    private static final long RECEIPT_VALIDITY_MILLIS = 60_000;
    private static final Set<SandboxCapability> MANDATORY_CAPABILITIES = Set.of(
            SandboxCapability.DISPOSABLE_MICRO_VM,
            SandboxCapability.IMMUTABLE_INPUT_SNAPSHOT,
            SandboxCapability.BOUNDED_SCRATCH_STORAGE,
            SandboxCapability.NETWORK_ISOLATION,
            SandboxCapability.ENFORCED_CPU_LIMIT,
            SandboxCapability.ENFORCED_MEMORY_LIMIT,
            SandboxCapability.ENFORCED_PROCESS_LIMIT,
            SandboxCapability.ENFORCED_STORAGE_LIMIT,
            SandboxCapability.ENFORCED_TIMEOUT,
            SandboxCapability.ENFORCED_OUTPUT_LIMIT,
            SandboxCapability.DURABLE_OPERATION_STATUS,
            SandboxCapability.CANCELLATION_AND_CLEANUP,
            SandboxCapability.SIGNED_RECEIPTS);
    private static final Set<String> IGNORED_DIRECTORIES = Set.of(
            ".git", ".svn", ".hg", ".idea", ".vscode", ".gradle", ".terraform",
            "target", "build", "dist", "out", "node_modules", "coverage", "htmlcov",
            ".next", ".nuxt", ".turbo", ".cache", "__pycache__", ".pytest_cache",
            ".mypy_cache", ".ruff_cache", ".tox", ".venv", "venv", "vendor", "obj");
    private static final Set<String> SECRET_DIRECTORIES = Set.of(
            ".ssh", ".aws", ".azure", ".gcloud", ".kube", ".gnupg", ".docker",
            ".secrets", "secrets", "credentials", "certificates", "private-keys", "terraform.tfstate.d");
    private static final Set<String> SECRET_FILES = Set.of(
            ".npmrc", ".pypirc", ".netrc", ".git-credentials", "credentials", "credentials.json",
            "secrets.json", "secrets.yaml", "secrets.yml", "service-account.json", "service_account.json",
            "terraform.tfstate", "terraform.tfstate.backup", ".envrc", "id_rsa", "id_dsa", "id_ecdsa",
            "id_ed25519", "known_hosts");
    private static final Set<String> SECRET_EXTENSIONS = Set.of(
            ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx", ".secret", ".secrets", ".token");

    private final OwnerScopedSandboxArtifactStore artifactStore;
    private final boolean wasiInline;
    private final SandboxBundleCodec codec = new SandboxBundleCodec();

    public ManagedSandboxRequestFactory(OwnerScopedSandboxArtifactStore artifactStore) {
        this(artifactStore, false);
    }

    public ManagedSandboxRequestFactory(OwnerScopedSandboxArtifactStore artifactStore, boolean wasiInline) {
        this.artifactStore = Objects.requireNonNull(artifactStore, "owner-scoped sandbox artifact store is required");
        this.wasiInline = wasiInline;
    }

    public boolean usesInlineWasi() { return wasiInline; }

    /**
     * Creates an immutable input snapshot and publishes it to the current owner's CAS.
     * The supplied command is UTF-8 source for the fixed in-VM shell profile, not a host command.
     */
    public SandboxExecutionRequest create(UUID executionId, UUID actionId, String command,
                                          int timeoutSeconds, Path workspace) throws IOException {
        return create(executionId, actionId, command, null, timeoutSeconds, workspace);
    }

    /** The optional candidate is separate from the frozen acceptance harness and is included in the same immutable CAS input. */
    public SandboxExecutionRequest create(UUID executionId, UUID actionId, String command, String candidate,
                                          int timeoutSeconds, Path workspace) throws IOException {
        if (executionId == null || actionId == null) throw new IllegalArgumentException("sandbox execution and action ids are required");
        byte[] commandBytes = encodeCommand(command);
        byte[] candidateBytes = encodeCandidate(candidate);
        if (candidateBytes != null && commandBytes.length + candidateBytes.length > MAX_COMMAND_BYTES)
            throw new IllegalArgumentException("sandbox harness and candidate exceed their combined UTF-8 byte limit");
        Scope scope = currentScope();
        if (wasiInline) {
            SandboxInputArtifact input = artifactStore.putInput(inlineEntries(commandBytes, candidateBytes));
            SandboxExecutionIdentity identity = new SandboxExecutionIdentity(scope.tenantId(), scope.ownerId(),
                    scope.sessionId(), executionId, actionId);
            if (!scope.equals(currentScope())) throw new SecurityException("sandbox owner changed during input publication");
            SandboxResourceLimits limits = wasiLimits(timeoutSeconds);
            return new SandboxExecutionRequest(identity, input, wasiPolicy(),
                    new SandboxCommand(SandboxExecutionProfiles.WASI_PYTHON,
                            List.of(SandboxCommandArgument.workspacePath("input/main.py")), "input", Set.of()), limits);
        }
        if (candidate != null) throw new IllegalArgumentException("candidate source is supported only by the WASI profile");
        Path root = canonicalWorkspace(workspace);
        String scriptPath = commandPath(actionId);
        Snapshot snapshot = captureStable(root, scriptPath, commandBytes);
        if (!scope.equals(currentScope())) throw new SecurityException("sandbox owner or workspace session changed during capture");

        SandboxInputArtifact stored = artifactStore.putInput(snapshot.entries());
        if (!snapshot.artifact().equals(stored)) throw new IOException("sandbox CAS publication differs from the verified snapshot");

        SandboxExecutionIdentity identity = new SandboxExecutionIdentity(scope.tenantId(), scope.ownerId(),
                scope.sessionId(), executionId, actionId);
        SandboxResourceLimits limits = requestedLimits(timeoutSeconds);
        SandboxExecutionPolicy policy = policy();
        SandboxCommand commandProfile = new SandboxCommand(EXECUTABLE_PROFILE,
                List.of(SandboxCommandArgument.workspacePath(scriptPath)), "workspace", Set.of());
        return new SandboxExecutionRequest(identity, stored, policy, commandProfile, limits);
    }

    /** Captures and validates the workspace input without writing it to the owner's CAS. */
    public SandboxInputArtifact captureCurrentInput(UUID actionId, String command, Path workspace) throws IOException {
        return captureCurrentInput(actionId, command, null, workspace);
    }

    public SandboxInputArtifact captureCurrentInput(UUID actionId, String command, String candidate, Path workspace) throws IOException {
        if (actionId == null) throw new IllegalArgumentException("sandbox action id is required");
        byte[] commandBytes = encodeCommand(command);
        byte[] candidateBytes = encodeCandidate(candidate);
        if (candidateBytes != null && commandBytes.length + candidateBytes.length > MAX_COMMAND_BYTES)
            throw new IllegalArgumentException("sandbox harness and candidate exceed their combined UTF-8 byte limit");
        Scope scope = currentScope();
        if (wasiInline) return codec.validate(new ByteArrayInputStream(codec.encode(inlineEntries(commandBytes, candidateBytes))));
        if (candidate != null) throw new IllegalArgumentException("candidate source is supported only by the WASI profile");
        Snapshot snapshot = captureStable(canonicalWorkspace(workspace), commandPath(actionId), commandBytes);
        if (!scope.equals(currentScope())) throw new SecurityException("sandbox owner or workspace session changed during capture");
        return snapshot.artifact();
    }

    /** Recomputes the complete input locally, without publishing, and rejects changed owner, script, or files. */
    public void verifyCurrentInput(SandboxExecutionRequest request, String command, Path workspace) throws IOException {
        if (!matchesCurrentSnapshot(request, command, workspace))
            throw new IOException("sandbox workspace input changed after request creation");
    }

    public void verifyCurrentInput(SandboxExecutionRequest request, String command, String candidate, Path workspace) throws IOException {
        if (!matchesCurrentSnapshot(request, command, candidate, workspace))
            throw new IOException("sandbox workspace input changed after request creation");
    }

    /**
     * Revalidates the frozen command and owner-scoped input. A durable proof verifier
     * has only the frozen harness, so an optional candidate is resolved from this
     * exact request's verified CAS bundle. Live tool invocations use the overload
     * that also compares the current candidate argument.
     */
    public boolean matchesCurrentSnapshot(SandboxExecutionRequest request, String command, Path workspace) throws IOException {
        return matchesCurrentSnapshot(request, command, null, workspace, false);
    }

    /** Verifies both caller-supplied pieces for a live tool invocation. */
    public boolean matchesCurrentSnapshot(SandboxExecutionRequest request, String command, String candidate,
                                          Path workspace) throws IOException {
        return matchesCurrentSnapshot(request, command, candidate, workspace, true);
    }

    private boolean matchesCurrentSnapshot(SandboxExecutionRequest request, String command, String candidate,
                                           Path workspace, boolean compareCandidate) throws IOException {
        Objects.requireNonNull(request, "sandbox request is required");
        Scope scope = currentScope();
        SandboxExecutionIdentity identity = request.identity();
        if (!identity.tenantId().equals(scope.tenantId()) || !identity.ownerId().equals(scope.ownerId())
                || !identity.sessionId().equals(scope.sessionId()))
            throw new SecurityException("sandbox request does not match the authenticated owner and workspace session");
        if (wasiInline) {
            if (!request.command().executableProfileId().equals(SandboxExecutionProfiles.WASI_PYTHON)
                    || !request.command().workingDirectory().equals("input")
                    || !request.command().arguments().equals(List.of(SandboxCommandArgument.workspacePath("input/main.py")))
                    || !request.command().environmentBindingIds().isEmpty()
                    || !request.policy().equals(wasiPolicy())
                    || request.requestedLimits().scope() != SandboxResourceLimits.Scope.WASM_STORE)
                return false;
            List<SandboxBundleCodec.Entry> currentEntries = readWasiEntries(request);
            var byPath = currentEntries.stream().collect(java.util.stream.Collectors.toMap(
                    SandboxBundleCodec.Entry::relativePath, entry -> entry));
            var harness = byPath.get("input/main.py");
            var sealedCandidate = byPath.get("input/candidate.py");
            if (currentEntries.size() != byPath.size() || currentEntries.size() < 1 || currentEntries.size() > 2
                    || harness == null || !java.util.Arrays.equals(harness.content(), encodeCommand(command))) return false;
            if ((sealedCandidate == null) != (currentEntries.size() == 1)) return false;
            if (compareCandidate) {
                byte[] expectedCandidate = encodeCandidate(candidate);
                if (expectedCandidate != null && encodeCommand(command).length + expectedCandidate.length > MAX_COMMAND_BYTES)
                    return false;
                if (expectedCandidate == null && sealedCandidate != null) return false;
                if (expectedCandidate != null && (sealedCandidate == null
                        || !java.util.Arrays.equals(sealedCandidate.content(), expectedCandidate))) return false;
            }
            SandboxInputArtifact current = codec.validate(new ByteArrayInputStream(codec.encode(currentEntries)));
            return scope.equals(currentScope()) && current.equals(request.input());
        }
        if (candidate != null) throw new IllegalArgumentException("candidate source is supported only by the WASI profile");
        if (!request.command().executableProfileId().equals(EXECUTABLE_PROFILE)
                || !request.command().workingDirectory().equals("workspace")
                || !request.command().arguments().equals(List.of(SandboxCommandArgument.workspacePath(commandPath(identity.idempotencyKey())))))
            throw new SecurityException("sandbox request does not use the fixed offline command profile");
        Snapshot snapshot = captureStable(canonicalWorkspace(workspace), commandPath(identity.idempotencyKey()), encodeCommand(command));
        if (!scope.equals(currentScope())) throw new SecurityException("sandbox owner or workspace session changed during capture");
        return snapshot.artifact().equals(request.input());
    }

    private Snapshot captureStable(Path root, String scriptPath, byte[] commandBytes) throws IOException {
        // Java path/DirectoryStream checks do not fstat the exact opened file.
        // Never use them for publication: only the native descriptor reader
        // can establish inode, ctime, nlink and namespace binding together.
        if (!NativeSandboxSnapshotReader.available())
            throw new IOException("sandbox snapshot needs an available native descriptor backend");
        long commandRecordBytes = 4L + Long.BYTES + 32L
                + scriptPath.getBytes(StandardCharsets.UTF_8).length + commandBytes.length;
        long sourceBudget = SandboxBundleCodec.DEFAULT_MAX_BUNDLE_BYTES - commandRecordBytes;
        if (sourceBudget <= 8L + Integer.BYTES) throw new IOException("sandbox command script leaves no room for source files");
        var captured = NativeSandboxSnapshotReader.capture(root, sourceBudget,
                SandboxBundleCodec.DEFAULT_MAX_FILES - 1,
                relative -> { requireUnreserved(relative); return !isSecretFile(relative); },
                relative -> { requireUnreserved(relative); return !isExcludedDirectory(relative); });
        List<SandboxBundleCodec.Entry> entries = new ArrayList<>(captured.size() + 1);
        for (var file : captured) entries.add(new SandboxBundleCodec.Entry("workspace/" + file.relativePath(), file.bytes()));
        entries.add(new SandboxBundleCodec.Entry(scriptPath, commandBytes));
        byte[] encoded = codec.encode(entries);
        SandboxInputArtifact artifact = codec.validate(new ByteArrayInputStream(encoded));
        return new Snapshot(List.copyOf(entries), artifact);
    }

    private List<SandboxBundleCodec.Entry> readWasiEntries(SandboxExecutionRequest request) throws IOException {
        try (var input = artifactStore.openVerified(request)) {
            return new SandboxBundleCodec(70_000, 2).decode(input.readNBytes(70_001));
        }
    }

    private static List<SandboxBundleCodec.Entry> inlineEntries(byte[] harness, byte[] candidate) {
        if (candidate == null) return List.of(new SandboxBundleCodec.Entry("input/main.py", harness));
        return List.of(new SandboxBundleCodec.Entry("input/candidate.py", candidate),
                new SandboxBundleCodec.Entry("input/main.py", harness));
    }

    private static byte[] encodeCandidate(String candidate) throws IOException {
        if (candidate == null) return null;
        return encodeBoundedUtf8(candidate, MAX_COMMAND_BYTES, "sandbox candidate source");
    }

    private static byte[] encodeBoundedUtf8(String source, int maximum, String label) throws IOException {
        if (source == null || source.isBlank()) throw new IllegalArgumentException(label + " is required");
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(source));
            if (encoded.remaining() <= 0 || encoded.remaining() > maximum)
                throw new IllegalArgumentException(label + " exceeds its UTF-8 byte limit");
            byte[] bytes = new byte[encoded.remaining()]; encoded.get(bytes);
            for (byte value : bytes) if (value == 0) throw new IllegalArgumentException(label + " contains NUL");
            return bytes;
        } catch (CharacterCodingException invalidUnicode) {
            throw new IllegalArgumentException(label + " is not valid Unicode", invalidUnicode);
        }
    }

    public static SandboxResourceLimits wasiLimits(int timeoutSeconds) {
        return SandboxResourceLimits.wasm(2_000_000_000L, 256L * 1024 * 1024,
                Math.max(1, Math.min(60, timeoutSeconds)) * 1_000L, 1024L * 1024);
    }

    private static SandboxExecutionPolicy wasiPolicy() {
        return new SandboxExecutionPolicy("offline-wasi-python-v1", "v1", SandboxExecutionProfiles.WASM_CAPABILITIES,
                Set.of(SandboxExecutionProfiles.WASI_PYTHON), Set.of(), Set.of(), wasiLimits(60),
                MAX_COMMAND_BYTES + 4096, 2, false,
                new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()),
                24L * 60 * 60 * 1000);
    }

    private static void requireUnreserved(String relative) {
        String first = relative.split("/", 2)[0];
        if (first.equalsIgnoreCase(COMMAND_DIRECTORY))
            throw new SecurityException("reserved sandbox command directory already exists");
    }

    private static Path canonicalWorkspace(Path workspace) throws IOException {
        if (workspace == null || !workspace.isAbsolute() || !workspace.normalize().equals(workspace))
            throw new IOException("sandbox workspace must be an absolute normalized canonical directory");
        Path canonical = workspace.toRealPath();
        if (!canonical.equals(workspace)) throw new IOException("sandbox workspace path is not canonical");
        Path override = WorkspaceContext.getRootOverride();
        if (override == null || !override.isAbsolute() || !override.normalize().equals(canonical)
                || !override.toRealPath().equals(canonical))
            throw new SecurityException("sandbox workspace must equal the current canonical workspace override");
        return canonical;
    }

    private static Scope currentScope() {
        OwnerContext owner = OwnerContext.capture();
        Long userId = owner.userId();
        String tenant = owner.tenantId();
        String session = WorkspaceContext.getSessionOverride();
        String user = userId == null || userId <= 0 ? null : Long.toString(userId);
        if (!validId(tenant) || !validId(user) || !validId(session))
            throw new SecurityException("authenticated tenant, positive user, and workspace session are required");
        return new Scope(tenant, user, session);
    }

    private static boolean validId(String value) { return value != null && OWNER_ID.matcher(value).matches(); }

    private static byte[] encodeCommand(String command) throws IOException {
        if (command == null || command.isBlank()) throw new IllegalArgumentException("sandbox command script is required");
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(command));
            if (encoded.remaining() <= 0 || encoded.remaining() > MAX_COMMAND_BYTES)
                throw new IllegalArgumentException("sandbox command script exceeds its UTF-8 byte limit");
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            for (byte value : bytes) if (value == 0) throw new IllegalArgumentException("sandbox command script contains NUL");
            return bytes;
        } catch (CharacterCodingException invalidUnicode) {
            throw new IllegalArgumentException("sandbox command script is not valid Unicode", invalidUnicode);
        }
    }

    private static String commandPath(UUID actionId) {
        return "workspace/" + COMMAND_DIRECTORY + "/command-" + actionId + ".sh";
    }

    private static SandboxResourceLimits requestedLimits(int timeoutSeconds) {
        int clampedSeconds = Math.max(1, Math.min(MAX_TIMEOUT_SECONDS, timeoutSeconds));
        return new SandboxResourceLimits(MAXIMUM_CPU_MILLIS, MAXIMUM_MEMORY_BYTES, MAXIMUM_SCRATCH_BYTES,
                MAXIMUM_PROCESSES, clampedSeconds * 1_000L, MAXIMUM_OUTPUT_BYTES);
    }

    private static SandboxExecutionPolicy policy() {
        SandboxResourceLimits maximum = new SandboxResourceLimits(MAXIMUM_CPU_MILLIS, MAXIMUM_MEMORY_BYTES,
                MAXIMUM_SCRATCH_BYTES, MAXIMUM_PROCESSES, MAXIMUM_TIMEOUT_MILLIS, MAXIMUM_OUTPUT_BYTES);
        return new SandboxExecutionPolicy(POLICY_PROFILE, "v1", MANDATORY_CAPABILITIES,
                Set.of(EXECUTABLE_PROFILE), Set.of(), Set.of(), maximum,
                SandboxBundleCodec.DEFAULT_MAX_BUNDLE_BYTES, SandboxBundleCodec.DEFAULT_MAX_FILES, false,
                new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()),
                RECEIPT_VALIDITY_MILLIS);
    }

    private record Scope(String tenantId, String ownerId, String sessionId) { }
    private record Snapshot(List<SandboxBundleCodec.Entry> entries, SandboxInputArtifact artifact) { }

    private static boolean isExcludedDirectory(String relativePath) {
        for (String part : relativePath.split("/", -1)) {
            String lower = part.toLowerCase(Locale.ROOT);
            if (IGNORED_DIRECTORIES.contains(lower) || SECRET_DIRECTORIES.contains(lower)) return true;
        }
        return false;
    }

    private static boolean isSecretFile(String relativePath) {
        String[] parts = relativePath.split("/", -1);
        for (int index = 0; index < parts.length - 1; index++)
            if (SECRET_DIRECTORIES.contains(parts[index].toLowerCase(Locale.ROOT))) return true;
        String name = parts[parts.length - 1].toLowerCase(Locale.ROOT);
        if (name.equals(".env") || name.startsWith(".env.") || SECRET_FILES.contains(name)) return true;
        if (name.startsWith("id_") || name.contains("service-account") || name.contains("service_account")) return true;
        for (String extension : SECRET_EXTENSIONS) if (name.endsWith(extension)) return true;
        return name.endsWith(".pem") || name.endsWith(".key");
    }

}
