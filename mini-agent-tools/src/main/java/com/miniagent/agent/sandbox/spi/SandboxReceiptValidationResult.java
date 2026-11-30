package com.miniagent.agent.sandbox.spi;

import java.util.List;

/** Validation facts retain the provider-observed state, including UNKNOWN and CLEANUP_UNKNOWN. */
public record SandboxReceiptValidationResult(SandboxExecutionState observedState,
                                             boolean signatureTrusted,
                                             boolean identityBound,
                                             boolean requestBound,
                                             boolean evidenceBound,
                                             boolean withinValidity,
                                             boolean cleanupConfirmed,
                                             List<String> violations) {
    public SandboxReceiptValidationResult {
        if (observedState == null) throw new IllegalArgumentException("observed state is required");
        violations = List.copyOf(violations == null ? List.of() : violations);
    }

    public boolean trustedObservation() {
        return signatureTrusted && identityBound && requestBound && evidenceBound && withinValidity && violations.isEmpty();
    }

    public boolean trustedCompletion() {
        return trustedObservation() && observedState == SandboxExecutionState.SUCCEEDED && cleanupConfirmed;
    }

    /** Unknown remains unknown even if the signed observation itself is authentic. */
    public boolean requiresReconciliation() { return observedState.outcomeRequiresReconciliation(); }
}
