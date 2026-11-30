package com.miniagent.agent.sandbox.spi;

import java.util.List;
import java.util.Set;

/** Selects a trusted executable profile; callers provide arguments, never an executable path or shell string. */
public record SandboxCommand(String executableProfileId, List<SandboxCommandArgument> arguments,
                             String workingDirectory, Set<String> environmentBindingIds) {
    public SandboxCommand {
        if (!SandboxValidation.identifier(executableProfileId))
            throw new IllegalArgumentException("executable profile id is invalid");
        arguments = List.copyOf(arguments == null ? List.of() : arguments);
        if (arguments.stream().anyMatch(java.util.Objects::isNull))
            throw new IllegalArgumentException("command arguments cannot contain null");
        workingDirectory = SandboxValidation.relativeWorkspacePath(workingDirectory, "working directory");
        environmentBindingIds = Set.copyOf(environmentBindingIds == null ? Set.of() : environmentBindingIds);
        if (environmentBindingIds.stream().anyMatch(id -> !SandboxValidation.identifier(id)))
            throw new IllegalArgumentException("environment bindings must be profile identifiers");
    }
}
