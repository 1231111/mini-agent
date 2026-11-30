package com.miniagent.agent.sandbox.spi;

import java.util.List;

/** Network policy is supplied by trusted orchestration; task input cannot select a proxy or destination. */
public record SandboxEgressPolicy(Mode mode, String proxyProfileId, List<String> allowedDomains) {
    public enum Mode { DENY_ALL, CONTROLLED_PROXY }

    public SandboxEgressPolicy {
        if (mode == null) throw new IllegalArgumentException("sandbox egress mode is required");
        allowedDomains = allowedDomains == null ? List.of() : List.copyOf(allowedDomains);
        if (mode == Mode.DENY_ALL) {
            if (proxyProfileId != null && !proxyProfileId.isBlank() || !allowedDomains.isEmpty())
                throw new IllegalArgumentException("deny-all egress cannot contain a proxy or destinations");
        } else {
            if (proxyProfileId == null || !SandboxValidation.identifier(proxyProfileId)
                    || allowedDomains.isEmpty())
                throw new IllegalArgumentException("controlled egress requires a trusted proxy profile and domain allowlist");
            if (allowedDomains.stream().anyMatch(domain -> !SandboxValidation.domain(domain)
                    || !domain.equals(domain.toLowerCase(java.util.Locale.ROOT))))
                throw new IllegalArgumentException("egress domains must be lower-case normalized DNS names");
            if (allowedDomains.stream().distinct().count() != allowedDomains.size())
                throw new IllegalArgumentException("egress domains must be unique");
        }
    }
}
