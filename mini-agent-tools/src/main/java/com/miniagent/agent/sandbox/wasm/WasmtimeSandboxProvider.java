package com.miniagent.agent.sandbox.wasm;

import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.artifact.SandboxBundleCodec;
import com.miniagent.agent.sandbox.managed.SandboxExecutionProfiles;
import com.miniagent.agent.sandbox.managed.ManagedSandboxRequestFactory;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Real local WASI Python provider. Guest gets stdin/stdout; worker runs as the app OS identity. */
public final class WasmtimeSandboxProvider implements SandboxProvider, AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WasmtimeSandboxProvider.class);
    public static final String VERSION = "wasmtime-51.0.0-wasi-python-v1";
    public static final String ISOLATION = "wasmtime-wasi-no-preopen-v1";
    private final SandboxProviderDescriptor descriptor;
    private final SandboxPlatformAcceptanceEvidence evidence;
    private final String keyId;
    private final PrivateKey key;
    private final OwnerScopedSandboxArtifactStore artifacts;
    private final WasmOperationStore operations;
    private final Path library, module, workerDirectory;
    private final String libraryDigest, moduleDigest;
    private final ConcurrentHashMap<SandboxExecutionIdentity, AtomicBoolean> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SandboxExecutionIdentity, Thread> tasks = new ConcurrentHashMap<>();
    private final Semaphore workers = new Semaphore(2, true);
    private static final int MAX_PENDING = 32;
    private final Object admissionGate = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Worker worker;

    @FunctionalInterface interface Worker {
        WasmtimeWorkerProcess.Result execute(WasmtimeWorker.Request request, long timeoutMillis,
                                             BooleanSupplier cancelled) throws Exception;
    }

    public WasmtimeSandboxProvider(SandboxProviderDescriptor descriptor, SandboxPlatformAcceptanceEvidence evidence,
            String keyId, PrivateKey key, OwnerScopedSandboxArtifactStore artifacts, WasmOperationStore operations,
            Path library, String libraryDigest, Path module, String moduleDigest, Path workerDirectory) throws IOException {
        this(descriptor, evidence, keyId, key, artifacts, operations, library, libraryDigest, module, moduleDigest,
                workerDirectory, (request, timeoutMillis, cancelled) ->
                        new WasmtimeWorkerProcess(workerDirectory).execute(request, timeoutMillis, cancelled));
    }

    WasmtimeSandboxProvider(SandboxProviderDescriptor descriptor, SandboxPlatformAcceptanceEvidence evidence,
            String keyId, PrivateKey key, OwnerScopedSandboxArtifactStore artifacts, WasmOperationStore operations,
            Path library, String libraryDigest, Path module, String moduleDigest, Path workerDirectory, Worker worker) throws IOException {
        this.descriptor = Objects.requireNonNull(descriptor); this.evidence = Objects.requireNonNull(evidence);
        this.keyId = Objects.requireNonNull(keyId); this.key = Objects.requireNonNull(key);
        this.artifacts = Objects.requireNonNull(artifacts); this.operations = Objects.requireNonNull(operations);
        this.library = library; this.libraryDigest = libraryDigest; this.module = module; this.moduleDigest = moduleDigest;
        this.workerDirectory = workerDirectory;
        this.worker = Objects.requireNonNull(worker);
        verifyRuntime();
        if (!descriptor.capabilities().equals(SandboxExecutionProfiles.WASM_CAPABILITIES)
                || descriptor.maximumLimits().scope() != SandboxResourceLimits.Scope.WASM_STORE)
            throw new IllegalArgumentException("WASM_PROVIDER_CAPABILITIES_INVALID");
    }

    @Override public SandboxProviderDescriptor descriptor() { return descriptor; }

    @Override public SandboxSubmission submit(SandboxExecutionRequest request) {
        requireScope(request.identity());
        if (closed.get()) throw new IllegalStateException("WASM_PROVIDER_CLOSED");
        if (!SandboxExecutionProfiles.WASI_PYTHON.equals(request.command().executableProfileId())
                || request.requestedLimits().scope() != SandboxResourceLimits.Scope.WASM_STORE
                || !request.requestedLimits().isWithin(descriptor.maximumLimits())
                || !request.command().environmentBindingIds().isEmpty())
            throw new IllegalArgumentException("WASM_EXECUTION_PROFILE_REJECTED");
        try {
            verifyRuntime();
            List<SandboxBundleCodec.Entry> entries;
            try (var input = artifacts.openVerified(request)) {
                entries = new SandboxBundleCodec(70_000, 2).decode(input.readNBytes(70_001));
            }
            Map<String, byte[]> inputFiles = new HashMap<>();
            for (var entry : entries) inputFiles.put(entry.relativePath(), entry.content());
            if (inputFiles.size() != entries.size() || !inputFiles.containsKey("input/main.py")
                    || inputFiles.size() < 1 || inputFiles.size() > 2
                    || inputFiles.keySet().stream().anyMatch(name -> !Set.of("input/main.py", "input/candidate.py").contains(name)))
                throw new IOException("WASM_INPUT_PROFILE_INVALID");
            String source = decodeSource(inputFiles.get("input/main.py"));
            String candidate = inputFiles.containsKey("input/candidate.py")
                    ? decodeSource(inputFiles.get("input/candidate.py")) : null;
            if (source.getBytes(StandardCharsets.UTF_8).length + (candidate == null ? 0 : candidate.getBytes(StandardCharsets.UTF_8).length)
                    > ManagedSandboxRequestFactory.MAX_COMMAND_BYTES)
                throw new IOException("WASM_INPUT_PROFILE_INVALID");
            SandboxOperationHandle operation = new SandboxOperationHandle(descriptor.providerId(),
                    request.identity().idempotencyKey().toString(), request.identity(), request.requestDigest(), Instant.now());
            long acceptedNanos = System.nanoTime();
            synchronized (admissionGate) {
                // close and every accepted-task registration are ordered by this same gate.
                if (closed.get()) throw new IllegalStateException("WASM_PROVIDER_CLOSED");
                if (!operations.reserve(request, operation)) {
                    var previous = operations.find(request.identity()).orElseThrow();
                    return new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, previous.operation(), Instant.now(), null);
                }
                // Overflow is a durable original-operation failure, never an ambiguous rejection or replay.
                if (tasks.size() >= MAX_PENDING) {
                    completeWithoutWorker(request, operation, 75, "WASM_QUEUE_FULL: no worker launched", false, false);
                } else {
                    AtomicBoolean cancel = new AtomicBoolean();
                    active.put(request.identity(), cancel);
                    OwnerContext owner = OwnerContext.capture();
                    Thread task = Thread.ofVirtual().name("wasmtime-operation").unstarted(() -> {
                        try (var scope = OwnerContext.bind(owner)) {
                            WorkspaceContext.setSessionOverride(request.identity().sessionId());
                            executeQueued(request, operation, source, candidate, cancel, acceptedNanos);
                        } finally {
                            WorkspaceContext.clearAll();
                            synchronized (admissionGate) {
                                active.remove(request.identity(), cancel); tasks.remove(request.identity());
                            }
                        }
                    });
                    tasks.put(request.identity(), task);
                    try { task.start(); }
                    catch (RuntimeException failedLaunch) {
                        tasks.remove(request.identity()); active.remove(request.identity(), cancel);
                        completeWithoutWorker(request, operation, 70, "WASM_WORKER_SCHEDULING_FAILED: no worker launched", false, false);
                    }
                }
            }
            return new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, operation, Instant.now(), null);
        } catch (IOException unavailable) { throw new IllegalStateException("WASM_DISPATCH_UNAVAILABLE", unavailable); }
    }

    @Override public SandboxOperationStatus status(SandboxOperationHandle operation) {
        SandboxOperationStatus result = observe(operation.identity());
        if (result.operation() != null && (!operation.operationId().equals(result.operation().operationId())
                || !operation.requestDigest().equals(result.operation().requestDigest())))
            throw new IllegalArgumentException("WASM_OPERATION_HANDLE_MISMATCH");
        return result;
    }

    @Override public SandboxOperationStatus cancel(SandboxOperationHandle operation) {
        requireScope(operation.identity());
        AtomicBoolean token = active.get(operation.identity());
        if (token != null) token.set(true);
        return status(operation);
    }

    @Override public SandboxOperationStatus observe(SandboxExecutionIdentity identity) {
        requireScope(identity);
        var status = operations.find(identity).orElseGet(() ->
                new SandboxOperationStatus(SandboxExecutionState.UNKNOWN, identity, null, Instant.now(), null));
        if (!status.state().terminal() && !active.containsKey(identity))
            return new SandboxOperationStatus(SandboxExecutionState.UNKNOWN, identity, status.operation(), Instant.now(), null);
        return status;
    }

    private void executeQueued(SandboxExecutionRequest request, SandboxOperationHandle operation, String source, String candidate,
                                AtomicBoolean cancel, long acceptedNanos) {
        boolean acquired = false;
        try {
            while (!acquired) {
                if (cancel.get() || Thread.currentThread().isInterrupted()) {
                    completeWithoutWorker(request, operation, 130, "WASM_CANCELLED: queued operation; no worker launched", false, true);
                    return;
                }
                long remaining = remainingMillis(request, acceptedNanos);
                if (remaining <= 0) {
                    completeWithoutWorker(request, operation, 124, "WASM_TIMEOUT: queue deadline exceeded; no worker launched", true, false);
                    return;
                }
                acquired = workers.tryAcquire(Math.min(25, remaining), TimeUnit.MILLISECONDS);
            }
            if (cancel.get()) {
                completeWithoutWorker(request, operation, 130, "WASM_CANCELLED: queued operation; no worker launched", false, true);
                return;
            }
            if (remainingMillis(request, acceptedNanos) <= 0) {
                completeWithoutWorker(request, operation, 124, "WASM_TIMEOUT: queue deadline exceeded; no worker launched", true, false);
                return;
            }
            executeOriginal(request, operation, source, candidate, cancel, acceptedNanos);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            completeWithoutWorker(request, operation, 130, "WASM_CANCELLED: queued operation; no worker launched", false, true);
        } finally { if (acquired) workers.release(); }
    }

    private static long remainingMillis(SandboxExecutionRequest request, long acceptedNanos) {
        return request.requestedLimits().timeoutMillis() - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acceptedNanos);
    }

    private void executeOriginal(SandboxExecutionRequest request, SandboxOperationHandle operation, String source, String candidate,
                                  AtomicBoolean cancel, long acceptedNanos) {
        Instant started = Instant.now();
        try {
            var limits = request.requestedLimits();
            var wire = new WasmtimeWorker.Request(library.toString(), libraryDigest, module.toString(), moduleDigest,
                    source, candidate, limits.fuel(), limits.memoryBytes(), Math.toIntExact(limits.outputBytes()));
            var result = worker.execute(wire, Math.max(1, remainingMillis(request, acceptedNanos)), cancel::get);
            if (!result.exited()) return;
            int exit;
            byte[] output;
            boolean timedOut = result.timedOut();
            if (result.cancelled()) { exit = 130; output = "WASM_CANCELLED: worker exit confirmed".getBytes(StandardCharsets.UTF_8); }
            else if (result.timedOut()) { exit = 124; output = "WASM_TIMEOUT: worker exit confirmed".getBytes(StandardCharsets.UTF_8); }
            else {
                var response = Objects.requireNonNull(result.response());
                byte[] stdout = Base64.getDecoder().decode(response.stdoutBase64());
                byte[] stderr = Base64.getDecoder().decode(response.stderrBase64());
                if ((long) stdout.length + stderr.length > limits.outputBytes()) return;
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                bytes.write(stdout);
                if (stderr.length > 0) { bytes.write("\n[stderr]\n".getBytes(StandardCharsets.UTF_8)); bytes.write(stderr); }
                exit = response.outputLimitExceeded() ? 1 : response.exitCode();
                if (response.trapped() && exit == 0) exit = 1;
                if (exit != 0 && stderr.length == 0) bytes.write(("\n" + response.reasonCode()).getBytes(StandardCharsets.UTF_8));
                output = bytes.toByteArray();
                if (output.length > limits.outputBytes()) output = Arrays.copyOf(output, Math.toIntExact(limits.outputBytes()));
            }
            Instant finished = Instant.now();
            if (exit == 0 && remainingMillis(request, acceptedNanos) <= 0) {
                exit = 124; timedOut = true;
                output = "WASM_TIMEOUT: deadline exceeded before success publication".getBytes(StandardCharsets.UTF_8);
            }
            SandboxExecutionState state = result.cancelled() ? SandboxExecutionState.CANCELLED
                    : exit == 0 ? SandboxExecutionState.SUCCEEDED : SandboxExecutionState.FAILED;
            publishOutcome(request, operation, started, finished, state, exit, output,
                    timedOut, result.cancelled());
        } catch (Exception uncertain) {
            retainUnknown(uncertain);
            // A lost worker, protocol, output or durable commit leaves the existing operation unresolved.
        }
    }

    private static String decodeSource(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IOException("WASM_INPUT_PROFILE_INVALID", invalid);
        }
    }

    private void completeWithoutWorker(SandboxExecutionRequest request, SandboxOperationHandle operation,
                                        int exit, String reason, boolean timedOut, boolean cancelled) {
        try {
            byte[] output = reason.getBytes(StandardCharsets.UTF_8);
            if (output.length > request.requestedLimits().outputBytes())
                output = Arrays.copyOf(output, Math.toIntExact(request.requestedLimits().outputBytes()));
            publishOutcome(request, operation, null, Instant.now(), cancelled ? SandboxExecutionState.CANCELLED
                    : SandboxExecutionState.FAILED, exit, output, timedOut, cancelled);
        } catch (Exception uncertain) { retainUnknown(uncertain); }
    }

    private void publishOutcome(SandboxExecutionRequest request, SandboxOperationHandle operation, Instant started,
                                 Instant finished, SandboxExecutionState state, int exit, byte[] output,
                                 boolean timedOut, boolean cancelled) throws Exception {
        var limits = request.requestedLimits();
        String outputDigest = artifacts.putReceiptBlob(request, output, limits.outputBytes());
        Instant issued = Instant.now();
        var unsigned = new SandboxExecutionReceipt(1, descriptor.providerId(), descriptor.providerVersion(), operation.operationId(),
                request.identity(), request.requestDigest(), request.input().sha256(), request.policy().digest(), evidence.signedEvidenceDigest(),
                descriptor.runnerPlatform(), descriptor.runnerPlatform(), ISOLATION, VERSION, state,
                issued, issued.plusMillis(request.policy().receiptValidityMillis()), operation.acceptedAt(), started, finished,
                limits, limits, SandboxCanonicalizer.egressDigest(request.policy().egressPolicy()),
                SandboxCanonicalizer.sha256((started == null ? "No worker launched; guest received no capabilities"
                        : "WASI preview1: no preopens, no environment, no sockets, no process imports").getBytes(StandardCharsets.UTF_8)),
                true, SandboxCleanupState.CONFIRMED, exit, timedOut, cancelled, false,
                outputDigest, Map.of(), keyId, "pending");
        var receipt = signed(unsigned);
        operations.complete(request, new SandboxOperationStatus(state, request.identity(), operation, issued, receipt));
    }

    private static void retainUnknown(Exception uncertain) {
        String code = uncertain.getMessage() != null && uncertain.getMessage().matches("[A-Z][A-Z0-9_]{1,100}")
                ? uncertain.getMessage() : "WASM_EXECUTION_OUTCOME_UNKNOWN";
        LOG.warn("Wasmtime operation retained unresolved: {} ({})", code, uncertain.getClass().getSimpleName());
    }

    private SandboxExecutionReceipt signed(SandboxExecutionReceipt receipt) throws Exception {
        Signature signature = Signature.getInstance("Ed25519"); signature.initSign(key); signature.update(receipt.canonicalPayload());
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(receipt);
        tree.put("signature", Base64.getEncoder().encodeToString(signature.sign()));
        return json.treeToValue(tree, SandboxExecutionReceipt.class);
    }

    private void verifyRuntime() throws IOException {
        WasmtimeWorker.readPinned(library, libraryDigest, 128 * 1024 * 1024);
        WasmtimeWorker.readPinned(module, moduleDigest, 64 * 1024 * 1024);
    }

    private static void requireScope(SandboxExecutionIdentity identity) {
        if (!identity.tenantId().equals(OwnerContext.currentTenantId())
                || OwnerContext.currentUserId() == null || !identity.ownerId().equals(OwnerContext.currentUserId().toString())
                || !identity.sessionId().equals(WorkspaceContext.getSessionOverride()))
            throw new SecurityException("WASM_OWNER_SESSION_REQUIRED");
    }

    @Override public void close() {
        List<Thread> accepted;
        synchronized (admissionGate) {
            closed.set(true); active.values().forEach(token -> token.set(true));
            accepted = List.copyOf(tasks.values());
        }
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        for (Thread task : accepted) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IllegalStateException("WASM_SHUTDOWN_CLEANUP_UNCONFIRMED");
            try { task.join(java.time.Duration.ofNanos(remaining)); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IllegalStateException("WASM_SHUTDOWN_INTERRUPTED", stopped); }
            if (task.isAlive()) throw new IllegalStateException("WASM_SHUTDOWN_CLEANUP_UNCONFIRMED");
        }
    }
}
