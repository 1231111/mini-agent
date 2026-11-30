package com.miniagent.agent.sandbox.spi;

/**
 * Isolation provider boundary. Implementations must make submit idempotent on identity.idempotencyKey,
 * expose durable observations, and never fall back to host execution. Transport loss after dispatch is UNKNOWN.
 * Executable and environment binding IDs must resolve only to operator-configured non-secret profiles;
 * providers must not accept secrets, secret values, or arbitrary environment values in task requests.
 */
public interface SandboxProvider {
    SandboxProviderDescriptor descriptor();

    SandboxSubmission submit(SandboxExecutionRequest request);

    /** Returns raw transport state; the caller must verify any terminal receipt before trusting it. */
    SandboxOperationStatus status(SandboxOperationHandle operation);

    /** Requests cancellation; the returned observation, not this call, establishes the resulting state. */
    SandboxOperationStatus cancel(SandboxOperationHandle operation);

    /** Recovers a lost submit/status response using the original idempotency identity. */
    SandboxOperationStatus observe(SandboxExecutionIdentity identity);
}
