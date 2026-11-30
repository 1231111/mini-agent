package com.miniagent.agent.sandbox;

import com.miniagent.common.io.AgentDataPaths;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Probes only an explicitly selected native backend. No runtime is started implicitly.
 */
@Component
public final class SandboxRuntimeProbe {
    private final SandboxProperties properties;
    private final LinuxBubblewrapBackend linuxBubblewrap;
    private final Clock clock;
    private volatile ProbeStatus status = new ProbeStatus(false, false, null, "not_checked");

    /** Safe probe summary; the failure code never contains command output, paths, or secrets. */
    public record ProbeStatus(boolean checked, boolean available, Instant checkedAt, String reason) { }

    @Autowired
    public SandboxRuntimeProbe(SandboxProperties properties, AgentDataPaths ignoredDataPaths) {
        this(properties, ignoredDataPaths, new LinuxBubblewrapBackend(), Clock.systemUTC());
    }

    SandboxRuntimeProbe(SandboxProperties properties, AgentDataPaths ignoredDataPaths, ContainerRuntime ignoredRuntime) {
        this(properties, ignoredDataPaths);
    }

    SandboxRuntimeProbe(SandboxProperties properties, AgentDataPaths ignoredDataPaths,
                        LinuxBubblewrapBackend linuxBubblewrap, Clock clock) {
        this.properties = properties;
        this.linuxBubblewrap = linuxBubblewrap;
        this.clock = clock;
    }

    @PostConstruct
    void validateSelectedBackendAtStartup() {
        if (!properties.isLinuxBubblewrapMode()) return;
        try {
            verifyAvailable();
        } catch (IOException unavailable) {
            throw new IllegalStateException("Configured sandbox backend failed its startup probe", unavailable);
        }
    }

    /** Does not start, inspect, or contact a container runtime. */
    public void verifyAvailable() throws IOException {
        Instant checkedAt = clock.instant();
        try {
            if ("docker".equalsIgnoreCase(properties.getMode())) {
                throw new IOException("Docker sandbox mode is retired and unsupported");
            }
            if (!properties.isLinuxBubblewrapMode())
                throw new IOException("no production sandbox backend is selected; sandbox_exec remains disabled");
            try { properties.requireValid(); }
            catch (IllegalStateException invalid) { throw new IOException(invalid.getMessage(), invalid); }
            linuxBubblewrap.probe(properties);
            status = new ProbeStatus(true, true, checkedAt, "");
        } catch (IOException | RuntimeException unavailable) {
            status = new ProbeStatus(true, false, checkedAt, reasonCode(unavailable));
            if (unavailable instanceof IOException io) throw io;
            throw unavailable;
        }
    }

    /** Keeps operator health aligned with the current runtime, not only the startup probe. */
    @Scheduled(fixedDelayString = "${agent.tools.sandbox.health-probe-delay-ms:60000}",
            initialDelayString = "${agent.tools.sandbox.health-probe-delay-ms:60000}")
    public void refreshSelectedBackendStatus() {
        if (!properties.isLinuxBubblewrapMode()) return;
        try { verifyAvailable(); }
        catch (IOException | RuntimeException unavailable) {
            // verifyAvailable stores a sanitized reason and remains fail-closed.
        }
    }

    public ProbeStatus status() { return status; }

    private static String reasonCode(Throwable failure) {
        if (failure instanceof SecurityException) return "backend_policy_failure";
        if (failure instanceof IOException) return "backend_probe_failed";
        return "backend_configuration_failed";
    }
}
