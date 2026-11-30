package com.miniagent.agent.sandbox.spi;

import java.util.Set;

/** Provider claims are not trusted until bound to externally signed platform acceptance evidence. */
public record SandboxProviderDescriptor(String providerId, String providerVersion,
                                        Set<SandboxPlatform> clientPlatforms,
                                        SandboxPlatform runnerPlatform, String isolationKind,
                                        Set<SandboxCapability> capabilities,
                                        SandboxResourceLimits maximumLimits) {
    public SandboxProviderDescriptor {
        if (!SandboxValidation.identifier(providerId) || !SandboxValidation.identifier(providerVersion))
            throw new IllegalArgumentException("provider id and version must be stable identifiers");
        clientPlatforms = Set.copyOf(clientPlatforms == null ? Set.of() : clientPlatforms);
        capabilities = Set.copyOf(capabilities == null ? Set.of() : capabilities);
        if (clientPlatforms.isEmpty() || runnerPlatform == null || capabilities.isEmpty() || maximumLimits == null)
            throw new IllegalArgumentException("provider descriptor is incomplete");
        isolationKind = SandboxValidation.required(isolationKind, "isolation kind", 128);
        if (!isolationKind.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))
            throw new IllegalArgumentException("isolation kind must be a stable identifier");
    }
}
