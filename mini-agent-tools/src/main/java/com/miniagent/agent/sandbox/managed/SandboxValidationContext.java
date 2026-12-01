package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.UUID;

/** Trusted logical execution selector bound by orchestration, never by a model or receipt JSON. */
public final class SandboxValidationContext {
    @FunctionalInterface
    public interface Scope extends AutoCloseable { @Override void close(); }
    private static final ThreadLocal<UUID> EXPECTED_EXECUTION = new ThreadLocal<>();
    private SandboxValidationContext() { }

    public static Scope bind(String executionId) {
        if (executionId == null || executionId.isBlank()) return bind((UUID) null);
        try {
            return bind(executionId(OwnerContext.currentTenantId(), OwnerContext.currentUserId(),
                    WorkspaceContext.getSessionOverride(), executionId));
        } catch (RuntimeException unavailable) {
            // Missing authentication or a revoked workspace is a fail-closed validation context,
            // not a reason to abort unrelated planning. Any proof check will return false.
            return bind((UUID) null);
        }
    }

    public static Scope bind(UUID expected) {
        UUID previous = EXPECTED_EXECUTION.get();
        if (expected == null) EXPECTED_EXECUTION.remove(); else EXPECTED_EXECUTION.set(expected);
        return () -> { if (previous == null) EXPECTED_EXECUTION.remove(); else EXPECTED_EXECUTION.set(previous); };
    }

    public static boolean matches(SandboxExecutionIdentity identity) {
        return identity != null && EXPECTED_EXECUTION.get() != null
                && EXPECTED_EXECUTION.get().equals(identity.executionId())
                && Objects.equals(identity.tenantId(), OwnerContext.currentTenantId())
                && OwnerContext.currentUserId() != null && OwnerContext.currentUserId() > 0
                && identity.ownerId().equals(OwnerContext.currentUserId().toString())
                && Objects.equals(identity.sessionId(), WorkspaceContext.getSessionOverride());
    }

    public static UUID executionId(String tenant, Long user, String session, String execution) {
        if (tenant == null || tenant.isBlank() || user == null || user <= 0 || session == null || session.isBlank()
                || execution == null || execution.isBlank())
            throw new IllegalArgumentException("sandbox logical execution identity is incomplete");
        return stableUuid("sandbox-logical-execution-v1", tenant, user.toString(), session, execution);
    }

    public static UUID actionId(String session, String version, String node, String idempotencyKey, int attempt) {
        if (attempt < 1) throw new IllegalArgumentException("sandbox attempt must be positive");
        return stableUuid("sandbox-action-v1", session, version, node, idempotencyKey, Integer.toString(attempt));
    }

    private static UUID stableUuid(String domain, String... fields) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeUTF(domain);
                for (String field : fields) {
                    byte[] encoded = Objects.requireNonNull(field, "sandbox identity field").getBytes(StandardCharsets.UTF_8);
                    out.writeInt(encoded.length); out.write(encoded);
                }
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
            // RFC 9562 version 8 custom deterministic UUID; the full SHA-256 is not a secret.
            digest[6] = (byte) ((digest[6] & 0x0f) | 0x80);
            digest[8] = (byte) ((digest[8] & 0x3f) | 0x80);
            ByteBuffer buffer = ByteBuffer.wrap(digest);
            return new UUID(buffer.getLong(), buffer.getLong());
        } catch (IOException | NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
