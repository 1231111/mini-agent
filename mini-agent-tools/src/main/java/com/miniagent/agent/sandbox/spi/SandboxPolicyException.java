package com.miniagent.agent.sandbox.spi;

/** A fail-closed rejection before dispatch because the request is outside trusted policy. */
public final class SandboxPolicyException extends IllegalArgumentException {
    public SandboxPolicyException(String message) { super(message); }
}
