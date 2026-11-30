package com.miniagent.agent.sandbox.spi;

/** Content-addressed immutable input bundle reference. It deliberately has no local filesystem path. */
public record SandboxInputArtifact(String artifactId, String sha256, long byteCount, int fileCount) {
    public SandboxInputArtifact {
        if (!SandboxValidation.identifier(artifactId) || !SandboxValidation.hash(sha256)
                || byteCount <= 0 || fileCount <= 0)
            throw new IllegalArgumentException("sandbox input artifact reference is invalid");
    }
}
