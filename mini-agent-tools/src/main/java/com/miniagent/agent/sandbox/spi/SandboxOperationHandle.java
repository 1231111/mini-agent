package com.miniagent.agent.sandbox.spi;

import java.time.Instant;

/** Opaque provider operation identity bound to the caller idempotency identity and request digest. */
public record SandboxOperationHandle(String providerId, String operationId,
                                     SandboxExecutionIdentity identity, String requestDigest,
                                     Instant acceptedAt) {
    public SandboxOperationHandle {
        if (!SandboxValidation.identifier(providerId) || !SandboxValidation.identifier(operationId)
                || identity == null || !SandboxValidation.hash(requestDigest) || acceptedAt == null)
            throw new IllegalArgumentException("sandbox operation handle is invalid");
    }
}
