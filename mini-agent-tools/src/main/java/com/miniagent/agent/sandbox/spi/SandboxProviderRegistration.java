package com.miniagent.agent.sandbox.spi;

import java.util.List;

/** Operator-registered provider plus externally signed acceptance evidence. */
public record SandboxProviderRegistration(SandboxProvider provider,
                                         List<SandboxPlatformAcceptanceEvidence> platformEvidence) {
    public SandboxProviderRegistration {
        if (provider == null) throw new IllegalArgumentException("sandbox provider is required");
        platformEvidence = List.copyOf(platformEvidence == null ? List.of() : platformEvidence);
        if (platformEvidence.isEmpty()) throw new IllegalArgumentException("externally signed platform evidence is required");
    }
}
