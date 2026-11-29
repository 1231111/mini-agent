package com.miniagent.agent.sandbox;

import com.miniagent.common.io.AgentDataPaths;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Probes only an explicitly selected native backend. No runtime is started implicitly.
 */
@Component
public final class SandboxRuntimeProbe {
    private final SandboxProperties properties;
    private final LinuxBubblewrapBackend linuxBubblewrap;

    public SandboxRuntimeProbe(SandboxProperties properties, AgentDataPaths ignoredDataPaths) {
        this.properties = properties;
        this.linuxBubblewrap = new LinuxBubblewrapBackend();
    }

    SandboxRuntimeProbe(SandboxProperties properties, AgentDataPaths ignoredDataPaths, ContainerRuntime ignoredRuntime) {
        this(properties, ignoredDataPaths);
    }

    /** Does not start, inspect, or contact a container runtime. */
    public void verifyAvailable() throws IOException {
        if ("docker".equalsIgnoreCase(properties.getMode())) {
            throw new IOException("Docker sandbox mode is retired and unsupported");
        }
        if (!properties.isLinuxBubblewrapMode())
            throw new IOException("no production sandbox backend is selected; sandbox_exec remains disabled");
        try { properties.requireValid(); }
        catch (IllegalStateException invalid) { throw new IOException(invalid.getMessage(), invalid); }
        linuxBubblewrap.probe(properties);
    }
}
