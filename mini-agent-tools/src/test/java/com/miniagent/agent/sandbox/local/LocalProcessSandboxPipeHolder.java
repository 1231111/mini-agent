package com.miniagent.agent.sandbox.local;

/** Child deliberately retains inherited process pipes until the controller tree is terminated. */
public final class LocalProcessSandboxPipeHolder {
    private LocalProcessSandboxPipeHolder() { }
    public static void main(String[] args) throws Exception { Thread.sleep(30_000); }
}
