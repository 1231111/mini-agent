package com.miniagent.agent.sandbox.spi;

/** No eligible provider may be invoked. Callers must not substitute a host process or implicit default. */
public final class SandboxProviderUnavailableException extends IllegalStateException {
    public SandboxProviderUnavailableException(String message) { super(message); }
}
