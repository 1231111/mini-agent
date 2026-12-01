package com.miniagent.agent.sandbox.managed;

/**
 * Revalidates a proof selector against the original durable operation, independent
 * output channel, authenticated execution scope and a freshly captured source input.
 * An implementation must fail closed when any authority is unavailable.
 */
@FunctionalInterface
public interface ManagedSandboxValidationVerifier {
    boolean verify(ManagedSandboxProofRef reference, String command);

    default boolean verify(ManagedSandboxExecutionCoordinator.CompletedExecution completion, String command) {
        return completion != null && verify(ManagedSandboxProofRef.from(completion), command);
    }

    default boolean verify(ManagedSandboxExecutionCoordinator.VerifiedFailure failure, String command) {
        return failure != null && verify(ManagedSandboxProofRef.from(failure), command);
    }
}
