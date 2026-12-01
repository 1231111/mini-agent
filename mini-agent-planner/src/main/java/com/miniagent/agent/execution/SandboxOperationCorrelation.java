package com.miniagent.agent.execution;

import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.managed.SandboxInvocationContext;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Durable original-operation selector. Its fields grant neither dispatch nor settlement authority. */
public record SandboxOperationCorrelation(int schemaVersion, String operationReceiptId, int operationAttempt,
        String operationArgumentsHash, String effectReceiptId, int effectAttempt, String effectArgumentsHash,
        SandboxExecutionIdentity identity, String requestDigest, String commandSha256, String planNodeDigest) {
    public SandboxOperationCorrelation {
        if (schemaVersion != 1 || !hash(operationReceiptId) || !hash(effectReceiptId)
                || operationReceiptId.equals(effectReceiptId) || operationAttempt < 1 || effectAttempt < 1
                || !hash(operationArgumentsHash) || !hash(effectArgumentsHash) || identity == null
                || !hash(requestDigest) || !hash(commandSha256) || !hash(planNodeDigest))
            throw new IllegalArgumentException("SANDBOX_CORRELATION_INVALID");
    }

    /** Called only from the trusted pre-dispatch invocation, never from model/tool arguments. */
    public static SandboxOperationCorrelation create(ActionJournalKey operation, int operationAttempt,
            String operationArgumentsHash, ActionJournalKey effect, int effectAttempt, String effectArgumentsHash,
            SandboxExecutionRequest request, String command) {
        Objects.requireNonNull(operation, "operation"); Objects.requireNonNull(effect, "effect");
        Objects.requireNonNull(request, "request");
        var identity = request.identity();
        if (!operation.sessionId().equals(identity.sessionId()) || !effect.sessionId().equals(identity.sessionId())
                || !SandboxValidationContext.matches(identity)
                || !SandboxValidationContext.actionId(operation.sessionId(), operation.planVersion(),
                operation.nodeId(), operation.idempotencyKey(), operationAttempt).equals(identity.idempotencyKey()))
            throw new SecurityException("SANDBOX_CORRELATION_INVOCATION_MISMATCH");
        return new SandboxOperationCorrelation(1, receiptId(operation), operationAttempt, operationArgumentsHash,
                receiptId(effect), effectAttempt, effectArgumentsHash, identity, request.requestDigest(),
                commandDigest(command), digestFields(List.of("sandbox-plan-node-v1", operation.sessionId(),
                operation.planVersion(), operation.nodeId())));
    }

    public void requireCurrentScope() {
        if (!SandboxValidationContext.matches(identity))
            throw new SecurityException("SANDBOX_CORRELATION_SCOPE_MISMATCH");
    }

    public void requireDispatchInvocation() {
        requireCurrentScope();
        var invocation = SandboxInvocationContext.current();
        if (invocation == null || !invocation.executionId().equals(identity.executionId())
                || !invocation.actionId().equals(identity.idempotencyKey()))
            throw new SecurityException("SANDBOX_CORRELATION_INVOCATION_MISMATCH");
    }

    public void requireRequest(SandboxExecutionRequest request, String command) {
        requireCurrentScope();
        if (request == null || !identity.equals(request.identity()) || !requestDigest.equals(request.requestDigest())
                || !commandSha256.equals(commandDigest(command)))
            throw new SecurityException("SANDBOX_CORRELATION_REQUEST_MISMATCH");
    }

    public static String receiptId(ActionJournalKey key) {
        Objects.requireNonNull(key, "key");
        return digestFields(List.of(key.sessionId(), key.planVersion(), key.nodeId(), key.idempotencyKey()));
    }

    public static String commandDigest(String command) {
        if (command == null || command.isBlank()) throw new IllegalArgumentException("SANDBOX_COMMAND_REQUIRED");
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(command.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    public static String identityDigest(SandboxExecutionIdentity identity) {
        Objects.requireNonNull(identity, "identity");
        return digestFields(List.of("sandbox-identity-v1", identity.tenantId(), identity.ownerId(),
                identity.sessionId(), identity.executionId().toString(), identity.idempotencyKey().toString()));
    }

    private static String digestFields(List<String> values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static boolean hash(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
}
