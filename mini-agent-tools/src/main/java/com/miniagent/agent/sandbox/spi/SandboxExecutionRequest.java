package com.miniagent.agent.sandbox.spi;

/** Complete immutable request passed to a provider; it contains references and profile IDs, not host paths/secrets. */
public record SandboxExecutionRequest(SandboxExecutionIdentity identity,
                                      SandboxInputArtifact input,
                                      SandboxExecutionPolicy policy,
                                      SandboxCommand command,
                                      SandboxResourceLimits requestedLimits) {
    public SandboxExecutionRequest {
        if (identity == null || input == null || policy == null || command == null || requestedLimits == null)
            throw new IllegalArgumentException("sandbox execution request is incomplete");
        policy.validateInput(input);
        policy.validateCommand(command, requestedLimits);
    }

    public String requestDigest() { return SandboxCanonicalizer.requestDigest(this); }
}
