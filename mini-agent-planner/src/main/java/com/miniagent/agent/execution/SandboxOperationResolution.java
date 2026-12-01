package com.miniagent.agent.execution;

import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.spi.SandboxCleanupState;
import com.miniagent.agent.sandbox.spi.SandboxExecutionState;

import java.util.Objects;

/** Opaque, freshly revalidated settlement authority for one original correlated sandbox operation. */
public final class SandboxOperationResolution {
    private final SandboxOperationCorrelation correlation;
    private final ManagedSandboxProofRef proof;
    private final ActionExecutionStatus status;
    private final ManagedSandboxExecutionCoordinator.CompletedExecution completion;
    private final ManagedSandboxExecutionCoordinator.VerifiedFailure failure;
    private final ManagedSandboxValidationVerifier verifier;
    private final String command;

    private SandboxOperationResolution(SandboxOperationCorrelation correlation, ManagedSandboxProofRef proof,
                                       ActionExecutionStatus status,
                                       ManagedSandboxExecutionCoordinator.CompletedExecution completion,
                                       ManagedSandboxExecutionCoordinator.VerifiedFailure failure,
                                       ManagedSandboxValidationVerifier verifier, String command) {
        this.correlation = correlation; this.proof = proof; this.status = status;
        this.completion = completion; this.failure = failure; this.verifier = verifier; this.command = command;
    }

    public static SandboxOperationResolution verified(SandboxOperationCorrelation correlation,
            ManagedSandboxExecutionCoordinator.CompletedExecution completion,
            ManagedSandboxValidationVerifier verifier, String command) {
        Objects.requireNonNull(correlation, "correlation"); Objects.requireNonNull(completion, "completion");
        Objects.requireNonNull(verifier, "verifier");
        correlation.requireRequest(completion.request(), command);
        if (completion.receipt().state() != SandboxExecutionState.SUCCEEDED
                || completion.receipt().cleanupState() != SandboxCleanupState.CONFIRMED
                || completion.receipt().exitCode() == null || completion.receipt().exitCode() != 0
                || !verifier.verify(completion, command))
            throw new SecurityException("SANDBOX_RECONCILIATION_PROOF_REJECTED");
        return new SandboxOperationResolution(correlation, ManagedSandboxProofRef.from(completion),
                ActionExecutionStatus.SUCCEEDED, completion, null, verifier, command);
    }

    public static SandboxOperationResolution verified(SandboxOperationCorrelation correlation,
            ManagedSandboxExecutionCoordinator.VerifiedFailure failure,
            ManagedSandboxValidationVerifier verifier, String command) {
        Objects.requireNonNull(correlation, "correlation"); Objects.requireNonNull(failure, "failure");
        Objects.requireNonNull(verifier, "verifier");
        correlation.requireRequest(failure.request(), command);
        if (failure.receipt().state() != SandboxExecutionState.FAILED
                || failure.receipt().cleanupState() != SandboxCleanupState.CONFIRMED
                || failure.receipt().exitCode() == null || failure.receipt().exitCode() == 0
                || !verifier.verify(failure, command))
            throw new SecurityException("SANDBOX_RECONCILIATION_PROOF_REJECTED");
        return new SandboxOperationResolution(correlation, ManagedSandboxProofRef.from(failure),
                ActionExecutionStatus.FAILED, null, failure, verifier, command);
    }

    public SandboxOperationCorrelation correlation() { return correlation; }
    public ManagedSandboxProofRef proof() { return proof; }
    public ActionExecutionStatus status() { return status; }
    public String proofDigest() { return SandboxOperationCorrelation.commandDigest(proof.toJson()); }
    public void requireCurrentScope() {
        correlation.requireCurrentScope();
        boolean valid = completion != null ? verifier.verify(completion, command) : verifier.verify(failure, command);
        if (!valid) throw new SecurityException("SANDBOX_RECONCILIATION_PROOF_REJECTED");
    }
}
