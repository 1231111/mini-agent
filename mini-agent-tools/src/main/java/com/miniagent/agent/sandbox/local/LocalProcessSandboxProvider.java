package com.miniagent.agent.sandbox.local;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionReceipt;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxExecutionState;
import com.miniagent.agent.sandbox.spi.SandboxOperationHandle;
import com.miniagent.agent.sandbox.spi.SandboxOperationStatus;
import com.miniagent.agent.sandbox.spi.SandboxProvider;
import com.miniagent.agent.sandbox.spi.SandboxProviderDescriptor;
import com.miniagent.agent.sandbox.spi.SandboxPlatform;
import com.miniagent.agent.sandbox.spi.SandboxSubmission;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Transport adapter for an operator-owned native sandbox helper.
 *
 * <p>The helper is the isolation boundary. This class deliberately does not
 * execute a command itself, does not invoke a shell, and does not manufacture
 * a completion receipt. A helper response is untrusted until
 * {@code SandboxProviderRegistry} validates its signed receipt and platform
 * acceptance evidence.</p>
 *
 * <p>The same adapter can be used by Windows, macOS, and Linux deployments;
 * each deployment supplies a different absolute helper executable and fixed
 * operator-owned arguments. A missing helper, changed executable, malformed
 * response, timeout, or transport error is fail-closed. Once the helper
 * process has started, the adapter cannot prove that it did not dispatch an
 * operation, so the result is UNKNOWN rather than a safe retry.</p>
 */
public final class LocalProcessSandboxProvider implements SandboxProvider {
    public static final String PROTOCOL_VERSION = "local-helper-v1";
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    private static final int MAX_REQUEST_BYTES = 32 * 1024;
    private static final int MAX_OPERATION_ID_LENGTH = 128;
    private static final int MAX_REJECTION_CODE_LENGTH = 128;
    private static final Duration PROCESS_GRACE = Duration.ofMillis(250);

    private final SandboxProviderDescriptor descriptor;
    private final Path helper;
    private final String helperSha256;
    private final List<String> fixedArguments;
    private final Duration processTimeout;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final AtomicBoolean transportPoisoned = new AtomicBoolean();

    /**
     * Creates an adapter bound to a single immutable helper executable.
     * {@code fixedArguments} are operator configuration, never model input.
     */
    public LocalProcessSandboxProvider(SandboxProviderDescriptor descriptor,
                                       Path helper,
                                       String helperSha256,
                                       List<String> fixedArguments,
                                       Duration processTimeout) {
        this(descriptor, helper, helperSha256, fixedArguments, processTimeout,
                Clock.systemUTC(), new ObjectMapper());
    }

    LocalProcessSandboxProvider(SandboxProviderDescriptor descriptor,
                                Path helper,
                                String helperSha256,
                                List<String> fixedArguments,
                                Duration processTimeout,
                                Clock clock,
                                ObjectMapper mapper) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.helper = requireAbsolutePath(helper);
        this.helperSha256 = requireDigest(helperSha256, "helper sha256");
        this.fixedArguments = List.copyOf(fixedArguments == null ? List.of() : fixedArguments);
        if (this.fixedArguments.size() > 64 || this.fixedArguments.stream().anyMatch(value -> value == null || value.indexOf('\0') >= 0
                || value.getBytes(StandardCharsets.UTF_8).length > 65_536))
            throw new IllegalArgumentException("fixed helper arguments are invalid");
        this.processTimeout = requireTimeout(processTimeout);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.mapper = Objects.requireNonNull(mapper, "mapper").copy().findAndRegisterModules()
                .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        if (!descriptor.clientPlatforms().contains(currentPlatform())
                || descriptor.runnerPlatform() != currentPlatform())
            throw new IllegalArgumentException("helper descriptor does not attest the current client platform");
    }

    @Override public SandboxProviderDescriptor descriptor() { return descriptor; }

    @Override
    public SandboxSubmission submit(SandboxExecutionRequest request) {
        Objects.requireNonNull(request, "request");
        String preflight = verifyHelper();
        if (preflight != null)
            return rejected(preflight);
        RunResult result = invoke("submit", request.identity().idempotencyKey().toString(), requestPayload(request));
        if (!result.started()) return rejected(result.failureCode());
        if (!result.completed() || result.exitCode() != 0) return unknownSubmission();
        try {
            JsonNode response = parseObject(result.output());
            if (!identityMatches(response.path("identity"), request.identity())
                    || !request.requestDigest().equals(response.path("requestDigest").asText("")))
                return unknownSubmission();
            String disposition = response.path("disposition").asText(response.path("status").asText(""));
            if ("REJECTED_BEFORE_DISPATCH".equals(disposition) || "REJECTED".equals(disposition)) {
                String code = boundedIdentifier(response.path("rejectionCode").asText(
                        response.path("code").asText("HELPER_REJECTED")), MAX_REJECTION_CODE_LENGTH);
                return rejected(code);
            }
            if (!"ACCEPTED".equals(disposition)) return unknownSubmission();
            String operationId = boundedIdentifier(response.path("operationId").asText(""), MAX_OPERATION_ID_LENGTH);
            if (operationId == null || !request.requestDigest().equals(response.path("requestDigest").asText("")))
                return unknownSubmission();
            SandboxOperationHandle operation = new SandboxOperationHandle(
                    descriptor.providerId(), operationId, request.identity(), request.requestDigest(), clock.instant());
            return new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, operation, clock.instant(), null);
        } catch (Exception malformed) {
            return unknownSubmission();
        }
    }

    @Override
    public SandboxOperationStatus status(SandboxOperationHandle operation) {
        return observeOperation("status", operation, null);
    }

    @Override
    public SandboxOperationStatus cancel(SandboxOperationHandle operation) {
        return observeOperation("cancel", operation, null);
    }

    @Override
    public SandboxOperationStatus observe(SandboxExecutionIdentity identity) {
        Objects.requireNonNull(identity, "identity");
        String preflight = verifyHelper();
        if (preflight != null) return unknown(identity, null);
        ObjectNode payload = mapper.createObjectNode().put("protocol", PROTOCOL_VERSION);
        payload.set("identity", identityPayload(identity));
        RunResult result = invoke("observe", identity.idempotencyKey().toString(), payload);
        if (!result.started() || !result.completed() || result.exitCode() != 0) return unknown(identity, null);
        try {
            JsonNode response = parseObject(result.output());
            String operationId = boundedIdentifier(response.path("operationId").asText(""), MAX_OPERATION_ID_LENGTH);
            String requestDigest = response.path("requestDigest").asText("");
            if (!identityMatches(response.path("identity"), identity) || operationId == null
                    || !requestDigest.matches("[a-f0-9]{64}")) return unknown(identity, null);
            SandboxOperationHandle operation = new SandboxOperationHandle(
                    descriptor.providerId(), operationId, identity,
                    requestDigest, clock.instant());
            return parseStatus(response, identity, operation);
        } catch (Exception malformed) {
            return unknown(identity, null);
        }
    }

    private SandboxOperationStatus observeOperation(String action, SandboxOperationHandle operation,
                                                     SandboxExecutionRequest request) {
        Objects.requireNonNull(operation, "operation");
        if (!descriptor.providerId().equals(operation.providerId())) return unknown(operation.identity(), operation);
        String preflight = verifyHelper();
        if (preflight != null) return unknown(operation.identity(), operation);
        RunResult result = invoke(action, operation.operationId(), request == null
                ? operationPayload(operation) : requestPayload(request));
        if (!result.started() || !result.completed() || result.exitCode() != 0)
            return unknown(operation.identity(), operation);
        try { return parseStatus(parseObject(result.output()), operation.identity(), operation); }
        catch (Exception malformed) { return unknown(operation.identity(), operation); }
    }

    private SandboxOperationStatus parseStatus(JsonNode response, SandboxExecutionIdentity identity,
                                               SandboxOperationHandle operation) {
        if (!identityMatches(response.path("identity"), identity)) return unknown(identity, operation);
        if (operation != null && (!operation.operationId().equals(response.path("operationId").asText(""))
                || !operation.requestDigest().equals(response.path("requestDigest").asText(""))))
            return unknown(identity, operation);
        SandboxExecutionState state;
        try { state = SandboxExecutionState.valueOf(response.path("state").asText("UNKNOWN")); }
        catch (RuntimeException invalid) { return unknown(identity, operation); }
        SandboxExecutionReceipt receipt = null;
        JsonNode receiptNode = response.get("receipt");
        if (receiptNode != null && receiptNode.isObject()) {
            try { receipt = mapper.treeToValue(receiptNode, SandboxExecutionReceipt.class); }
            catch (Exception invalid) { return unknown(identity, operation); }
        }
        if (state == SandboxExecutionState.UNKNOWN || state == SandboxExecutionState.CLEANUP_UNKNOWN)
            return new SandboxOperationStatus(state, identity, operation, clock.instant(), receipt);
        if (operation == null || state.terminal() && receipt == null) return unknown(identity, operation);
        try { return new SandboxOperationStatus(state, identity, operation, clock.instant(), receipt); }
        catch (RuntimeException invalid) { return unknown(identity, operation); }
    }

    private RunResult invoke(String action, String identityArgument, ObjectNode payload) {
        List<String> command = new ArrayList<>(fixedArguments.size() + 2);
        command.add(helper.toString());
        command.addAll(fixedArguments);
        command.add(action);
        command.add(identityArgument);
        Process process = null;
        boolean started = false;
        Thread outputThread = null;
        Thread inputThread = null;
        try {
            byte[] body = mapper.writeValueAsBytes(payload);
            if (body.length > MAX_REQUEST_BYTES)
                return new RunResult(false, false, -1, new byte[0], "HELPER_REQUEST_LIMIT");
            String preflight = verifyHelper();
            if (preflight != null) return new RunResult(false, false, -1, new byte[0], preflight);
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.directory(helper.getParent().toFile());
            // The helper receives only the explicit payload and fixed operator
            // configuration. Inheriting PATH, tokens, proxies, or user locale
            // would turn a provider transport into a credential leak.
            builder.environment().clear();
            process = builder.start();
            started = true;
            Process child = process;
            FutureTask<byte[]> outputRead = new FutureTask<>(() -> readBounded(child, MAX_OUTPUT_BYTES));
            outputThread = Thread.ofVirtual().name("sandbox-helper-output").start(outputRead);
            FutureTask<Void> inputWrite = new FutureTask<>(() -> {
                try (OutputStream input = child.getOutputStream()) { input.write(body); input.flush(); }
                return null;
            });
            inputThread = Thread.ofVirtual().name("sandbox-helper-input").start(inputWrite);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(processTimeout.toMillis());
            boolean completed = false;
            while (System.nanoTime() < deadline) {
                if (outputRead.isDone()) outputRead.get();
                if (inputWrite.isDone()) inputWrite.get();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                if (process.waitFor(Math.min(TimeUnit.NANOSECONDS.toMillis(remaining) + 1, 50), TimeUnit.MILLISECONDS)) {
                    completed = true;
                    break;
                }
            }
            if (!completed && !process.isAlive()) completed = true;
            if (!completed) {
                stopControlProcess(process, outputThread, inputThread);
                return new RunResult(true, false, -1, new byte[0], "HELPER_TIMEOUT");
            }
            byte[] output = outputRead.get(PROCESS_GRACE.toMillis(), TimeUnit.MILLISECONDS);
            inputWrite.get(PROCESS_GRACE.toMillis(), TimeUnit.MILLISECONDS);
            return new RunResult(true, true, process.exitValue(), output, "HELPER_FAILED");
        } catch (OutputLimitExceeded exceeded) {
            stopControlProcess(process, outputThread, inputThread);
            return new RunResult(started, false, -1, new byte[0], "HELPER_OUTPUT_LIMIT");
        } catch (InterruptedException interrupted) {
            stopControlProcess(process, outputThread, inputThread);
            Thread.currentThread().interrupt();
            return new RunResult(started, false, -1, new byte[0], "HELPER_INTERRUPTED");
        } catch (Exception failure) {
            stopControlProcess(process, outputThread, inputThread);
            return new RunResult(started, false, -1, new byte[0], started ? "HELPER_TRANSPORT_UNKNOWN" : "HELPER_UNAVAILABLE");
        }
    }

    /**
     * Reaps only the short-lived host control process tree and bounds our I/O
     * workers. This is never represented as VM cleanup evidence: callers still
     * receive UNKNOWN and must reconcile the VM operation via the helper later.
     */
    private void stopControlProcess(Process process, Thread outputThread, Thread inputThread) {
        if (process != null) {
            ProcessHandle root = process.toHandle();
            try {
                List<ProcessHandle> children = root.descendants().limit(256).toList();
                for (int index = children.size() - 1; index >= 0; index--) {
                    ProcessHandle child = children.get(index);
                    if (child.isAlive()) child.destroyForcibly();
                }
            } catch (RuntimeException ignored) { }
            if (root.isAlive()) root.destroyForcibly();
            try { process.waitFor(PROCESS_GRACE.toMillis(), TimeUnit.MILLISECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
        if (outputThread != null) outputThread.interrupt();
        if (inputThread != null) inputThread.interrupt();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROCESS_GRACE.toMillis());
        joinUntil(outputThread, deadline);
        joinUntil(inputThread, deadline);
        if (outputThread != null && outputThread.isAlive() || inputThread != null && inputThread.isAlive())
            transportPoisoned.set(true);
    }

    private static void joinUntil(Thread thread, long deadline) {
        if (thread == null || thread == Thread.currentThread()) return;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) return;
        try { TimeUnit.NANOSECONDS.timedJoin(thread, remaining); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private byte[] readBounded(Process process, int maxBytes) throws IOException, InterruptedException {
        // Drain concurrently with process wait so a full OS pipe cannot deadlock
        // the helper. The byte limit stops an output flood and causes the whole
        // operation to remain UNKNOWN because dispatch may already have begun.
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        InputStream input = process.getInputStream();
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("helper output cancelled");
            // Never enter an unbounded pipe read. A detached child may retain
            // stdout after its controller exits, so EOF is not a completion gate.
            int available = input.available();
            if (available <= 0) {
                if (!process.isAlive()) break;
                Thread.sleep(5);
                continue;
            }
            int count = input.read(buffer, 0, Math.min(buffer.length, available));
            if (count < 0) break;
            if (count == 0) continue;
            if (output.size() > maxBytes - count) throw new OutputLimitExceeded();
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private String verifyHelper() {
        try {
            if (transportPoisoned.get()) return "HELPER_TRANSPORT_POISONED";
            if (!Files.isRegularFile(helper, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(helper)
                    || !Files.isExecutable(helper) || !helper.toRealPath().equals(helper))
                return "HELPER_UNAVAILABLE";
            Path parent = helper.getParent();
            while (parent != null) {
                BasicFileAttributes parentAttributes = Files.readAttributes(parent, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                // Following realpath exposes Windows junctions/reparse aliases,
                // which Files.isSymbolicLink alone does not reject.
                if (Files.isSymbolicLink(parent) || !parentAttributes.isDirectory()
                        || parentAttributes.isOther() || !parent.toRealPath().equals(parent))
                    return "HELPER_UNAVAILABLE";
                parent = parent.getParent();
            }
            BasicFileAttributes attributes = Files.readAttributes(helper, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() <= 0 || attributes.size() > 256L * 1024 * 1024)
                return "HELPER_UNAVAILABLE";
            String actual = fileSha256(helper);
            return MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII),
                    helperSha256.getBytes(StandardCharsets.US_ASCII)) ? null : "HELPER_IDENTITY_CHANGED";
        } catch (Exception unavailable) { return "HELPER_UNAVAILABLE"; }
    }

    private ObjectNode requestPayload(SandboxExecutionRequest request) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("protocol", PROTOCOL_VERSION).put("requestDigest", request.requestDigest());
        payload.set("identity", identityPayload(request.identity()));
        payload.put("inputSha256", request.input().sha256()).put("artifactId", request.input().artifactId());
        payload.put("inputByteCount", request.input().byteCount()).put("inputFileCount", request.input().fileCount());
        payload.put("policyDigest", request.policy().digest());
        payload.set("policy", mapper.valueToTree(request.policy()));
        payload.set("requestedLimits", mapper.valueToTree(request.requestedLimits()));
        payload.put("executableProfileId", request.command().executableProfileId());
        payload.put("workingDirectory", request.command().workingDirectory());
        payload.set("arguments", mapper.valueToTree(request.command().arguments()));
        payload.set("environmentBindingIds", mapper.valueToTree(request.command().environmentBindingIds()));
        return payload;
    }

    private ObjectNode identityPayload(SandboxExecutionIdentity identity) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tenantId", identity.tenantId()).put("ownerId", identity.ownerId())
                .put("sessionId", identity.sessionId()).put("executionId", identity.executionId().toString())
                .put("idempotencyKey", identity.idempotencyKey().toString());
        return payload;
    }

    private ObjectNode operationPayload(SandboxOperationHandle operation) {
        ObjectNode payload = mapper.createObjectNode().put("protocol", PROTOCOL_VERSION);
        payload.set("identity", identityPayload(operation.identity()));
        payload.put("requestDigest", operation.requestDigest()).put("operationId", operation.operationId());
        return payload;
    }

    private JsonNode parseObject(byte[] output) throws IOException {
        JsonNode parsed = mapper.readTree(output);
        if (parsed == null || !parsed.isObject() || !PROTOCOL_VERSION.equals(parsed.path("protocol").asText("")))
            throw new IOException("helper response has no supported protocol envelope");
        return parsed;
    }

    private SandboxSubmission rejected(String code) {
        return new SandboxSubmission(SandboxSubmission.Disposition.REJECTED_BEFORE_DISPATCH, null,
                clock.instant(), code == null || !validIdentifier(code) ? "HELPER_UNAVAILABLE" : code);
    }

    private SandboxSubmission unknownSubmission() {
        return new SandboxSubmission(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH, null, clock.instant(), null);
    }

    private SandboxOperationStatus unknown(SandboxExecutionIdentity identity, SandboxOperationHandle operation) {
        return new SandboxOperationStatus(SandboxExecutionState.UNKNOWN, identity, operation, clock.instant(), null);
    }

    private static Path requireAbsolutePath(Path path) {
        Objects.requireNonNull(path, "helper");
        if (!path.isAbsolute() || path.toString().isBlank()) throw new IllegalArgumentException("helper must be absolute");
        return path.normalize();
    }

    private static String requireDigest(String value, String field) {
        if (value == null || !value.matches("[a-f0-9]{64}")) throw new IllegalArgumentException(field + " must be SHA-256");
        return value;
    }

    private static Duration requireTimeout(Duration value) {
        if (value == null || value.toMillis() < 1 || value.toMillis() > 900_000)
            throw new IllegalArgumentException("helper timeout must be between 1ms and 15min");
        return value;
    }

    private static String boundedIdentifier(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max
                || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0," + (max - 1) + "}")) return null;
        return value;
    }

    private static SandboxPlatform currentPlatform() { return SandboxPlatform.detectCurrent(); }

    private static boolean validIdentifier(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    }

    private static boolean identityMatches(JsonNode node, SandboxExecutionIdentity expected) {
        return node != null && node.isObject()
                && expected.tenantId().equals(node.path("tenantId").asText(""))
                && expected.ownerId().equals(node.path("ownerId").asText(""))
                && expected.sessionId().equals(node.path("sessionId").asText(""))
                && expected.executionId().toString().equals(node.path("executionId").asText(""))
                && expected.idempotencyKey().toString().equals(node.path("idempotencyKey").asText(""));
    }

    private static String fileSha256(Path path) throws IOException, NoSuchAlgorithmException {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() <= 0 || before.size() > 256L * 1024 * 1024)
            throw new IOException("helper file size or type is invalid");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long count = 0;
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) { count += read; if (count > before.size()) throw new IOException("helper changed while hashing"); digest.update(buffer, 0, read); }
            }
        }
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (count != before.size() || !after.isRegularFile() || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) throw new IOException("helper changed while hashing");
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private record RunResult(boolean started, boolean completed, int exitCode, byte[] output, String failureCode) { }
    private static final class OutputLimitExceeded extends IOException { }
}
