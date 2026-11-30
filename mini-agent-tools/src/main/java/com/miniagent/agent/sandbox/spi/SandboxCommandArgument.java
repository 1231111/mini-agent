package com.miniagent.agent.sandbox.spi;

/** Arguments are references only: raw values cannot carry credentials or arbitrary path strings. */
public record SandboxCommandArgument(Kind kind, String value) {
    public enum Kind { WORKSPACE_PATH, PROFILE_BINDING }

    public SandboxCommandArgument {
        if (kind == null) throw new IllegalArgumentException("argument kind is required");
        SandboxValidation.required(value, "command argument", 4096);
        if (kind == Kind.WORKSPACE_PATH) SandboxValidation.relativeWorkspacePath(value, "workspace argument");
        if (kind == Kind.PROFILE_BINDING && !SandboxValidation.identifier(value))
            throw new IllegalArgumentException("argument profile binding id is invalid");
    }

    public static SandboxCommandArgument workspacePath(String value) { return new SandboxCommandArgument(Kind.WORKSPACE_PATH, value); }
    public static SandboxCommandArgument profileBinding(String value) { return new SandboxCommandArgument(Kind.PROFILE_BINDING, value); }
}
