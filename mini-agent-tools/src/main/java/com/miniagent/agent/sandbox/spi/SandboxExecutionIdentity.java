package com.miniagent.agent.sandbox.spi;

import java.util.UUID;

/** Tenant-scoped idempotency identity; never contains workspace paths or credentials. */
public record SandboxExecutionIdentity(String tenantId, String ownerId, String sessionId,
                                       UUID executionId, UUID idempotencyKey) {
    public SandboxExecutionIdentity {
        if (!SandboxValidation.identifier(tenantId) || !SandboxValidation.identifier(ownerId)
                || !SandboxValidation.identifier(sessionId) || executionId == null || idempotencyKey == null)
            throw new IllegalArgumentException("sandbox execution identity is incomplete or invalid");
    }
}
