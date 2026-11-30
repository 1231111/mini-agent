package com.miniagent.agent.sandbox.spi;

import java.util.Set;

/** Immutable trusted policy profile supplied by server-side orchestration, never by an agent response. */
public record SandboxExecutionPolicy(String profileId, String profileVersion,
                                     Set<SandboxCapability> requiredCapabilities,
                                     Set<String> allowedExecutableProfileIds,
                                     Set<String> allowedArgumentBindingIds,
                                     Set<String> allowedEnvironmentBindingIds,
                                     SandboxResourceLimits maximumLimits,
                                     long maximumInputBytes, int maximumInputFiles,
                                     boolean requireArtifactOutput,
                                     SandboxEgressPolicy egressPolicy,
                                     long receiptValidityMillis) {
    public SandboxExecutionPolicy {
        if (!SandboxValidation.identifier(profileId) || !SandboxValidation.identifier(profileVersion)
                || maximumLimits == null || maximumInputBytes <= 0 || maximumInputFiles <= 0
                || egressPolicy == null || receiptValidityMillis <= 0)
            throw new IllegalArgumentException("sandbox execution policy is incomplete");
        requiredCapabilities = Set.copyOf(requiredCapabilities == null ? Set.of() : requiredCapabilities);
        allowedExecutableProfileIds = Set.copyOf(allowedExecutableProfileIds == null ? Set.of() : allowedExecutableProfileIds);
        allowedArgumentBindingIds = Set.copyOf(allowedArgumentBindingIds == null ? Set.of() : allowedArgumentBindingIds);
        allowedEnvironmentBindingIds = Set.copyOf(allowedEnvironmentBindingIds == null ? Set.of() : allowedEnvironmentBindingIds);
        if (requiredCapabilities.isEmpty() || allowedExecutableProfileIds.isEmpty())
            throw new IllegalArgumentException("sandbox policy must specify required capabilities and executable profiles");
        if (requireArtifactOutput && !requiredCapabilities.contains(SandboxCapability.ARTIFACT_DIGESTS))
            throw new IllegalArgumentException("artifact output requirement needs artifact digest capability");
        if (allowedExecutableProfileIds.stream().anyMatch(id -> !SandboxValidation.identifier(id))
                || allowedArgumentBindingIds.stream().anyMatch(id -> !SandboxValidation.identifier(id))
                || allowedEnvironmentBindingIds.stream().anyMatch(id -> !SandboxValidation.identifier(id)))
            throw new IllegalArgumentException("sandbox policy contains an invalid profile binding");
        if (egressPolicy.mode() == SandboxEgressPolicy.Mode.DENY_ALL
                && !requiredCapabilities.contains(SandboxCapability.NETWORK_ISOLATION))
            throw new IllegalArgumentException("deny-all egress requires enforced network isolation");
        if (egressPolicy.mode() == SandboxEgressPolicy.Mode.CONTROLLED_PROXY
                && !requiredCapabilities.contains(SandboxCapability.CONTROLLED_PROXY_EGRESS))
            throw new IllegalArgumentException("controlled egress requires an explicitly required proxy capability");
    }

    public String digest() { return SandboxCanonicalizer.policyDigest(this); }

    public void validateCommand(SandboxCommand command, SandboxResourceLimits requestedLimits) {
        if (command == null || !allowedExecutableProfileIds.contains(command.executableProfileId()))
            throw new SandboxPolicyException("executable profile is not allowed by the selected policy");
        if (command.arguments().stream().filter(argument -> argument.kind() == SandboxCommandArgument.Kind.PROFILE_BINDING)
                .map(SandboxCommandArgument::value).anyMatch(id -> !allowedArgumentBindingIds.contains(id)))
            throw new SandboxPolicyException("argument profile binding is not allowed by the selected policy");
        if (!allowedEnvironmentBindingIds.containsAll(command.environmentBindingIds()))
            throw new SandboxPolicyException("environment binding is not allowed by the selected policy");
        if (requestedLimits == null || !requestedLimits.isWithin(maximumLimits))
            throw new SandboxPolicyException("requested resources exceed the selected policy ceiling");
    }

    public void validateInput(SandboxInputArtifact input) {
        if (input == null || input.byteCount() > maximumInputBytes || input.fileCount() > maximumInputFiles)
            throw new SandboxPolicyException("input artifact exceeds the selected policy ceiling");
    }

}
