package com.miniagent.agent.sandbox.spi;

import java.time.Instant;

/**
 * Raw provider observation. Terminal state is not trusted until its receipt is
 * validated against the original request and externally attested platform evidence.
 * UNKNOWN and CLEANUP_UNKNOWN remain explicit until authoritative reconciliation.
 */
public record SandboxOperationStatus(SandboxExecutionState state, SandboxExecutionIdentity identity,
                                     SandboxOperationHandle operation,
                                     Instant observedAt, SandboxExecutionReceipt receipt) {
    public SandboxOperationStatus {
        if (state == null || identity == null || observedAt == null) throw new IllegalArgumentException("sandbox status is incomplete");
        if (operation == null && !state.outcomeRequiresReconciliation())
            throw new IllegalArgumentException("status without provider operation identity must remain unknown");
        if (operation != null && !operation.identity().equals(identity))
            throw new IllegalArgumentException("status identity differs from operation identity");
        if (receipt != null && receipt.state() != state)
            throw new IllegalArgumentException("status state cannot differ from its signed receipt state");
        if (receipt != null && (!receipt.identity().equals(identity)
                || operation != null && (!receipt.operationId().equals(operation.operationId())
                || !receipt.providerId().equals(operation.providerId())
                || !receipt.requestDigest().equals(operation.requestDigest()))))
            throw new IllegalArgumentException("receipt binding differs from status or operation identity");
        if (state.terminal() && !state.outcomeRequiresReconciliation() && receipt == null)
            throw new IllegalArgumentException("definitive terminal status requires a signed receipt");
    }
}
