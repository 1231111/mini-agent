package com.miniagent.agent.sandbox.spi;

import java.time.Instant;

/** Submit result preserves the dispatch boundary. UNKNOWN_AFTER_DISPATCH is not a rejection or safe-to-retry signal. */
public record SandboxSubmission(Disposition disposition, SandboxOperationHandle operation,
                               Instant observedAt, String rejectionCode) {
    public enum Disposition { ACCEPTED, REJECTED_BEFORE_DISPATCH, UNKNOWN_AFTER_DISPATCH }

    public SandboxSubmission {
        if (disposition == null || observedAt == null) throw new IllegalArgumentException("sandbox submission result is incomplete");
        if (disposition == Disposition.ACCEPTED && operation == null)
            throw new IllegalArgumentException("accepted submission must include operation identity");
        if (disposition == Disposition.REJECTED_BEFORE_DISPATCH
                && (operation != null || !SandboxValidation.identifier(rejectionCode)))
            throw new IllegalArgumentException("pre-dispatch rejection must have a bounded code and no operation");
        if (disposition == Disposition.UNKNOWN_AFTER_DISPATCH && rejectionCode != null)
            throw new IllegalArgumentException("unknown dispatched outcome cannot be represented as a rejection");
        if (operation != null && rejectionCode != null)
            throw new IllegalArgumentException("submission cannot be both accepted and rejected");
    }
}
