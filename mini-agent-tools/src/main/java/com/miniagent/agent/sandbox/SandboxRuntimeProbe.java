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
    public record ProbeStatus(boolean checked, boolean available, Instant checkedAt, String reason) {
        /** A successful probe is usable only for a bounded interval. */
        public boolean isFreshAt(Instant now, java.time.Duration maxAge) {
            if (!checked || checkedAt == null || now == null || maxAge == null || maxAge.isNegative() || maxAge.isZero()) return false;
            try {
                java.time.Duration age = java.time.Duration.between(checkedAt, now);
                return !age.isNegative() && age.compareTo(maxAge) <= 0;
            } catch (RuntimeException invalidClock) {
                return false;
            }
        }

        public long ageMillisAt(Instant now) {
            if (checkedAt == null || now == null) return -1;
            try {
                java.time.Duration age = java.time.Duration.between(checkedAt, now);
                return age.isNegative() ? -1 : age.toMillis();
            } catch (RuntimeException invalidClock) {
                return -1;
            }
        }
    }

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
        // Validate every configured mode before deciding that it is disabled.
        // A typo or retired backend must fail startup rather than silently
        // becoming a healthy-looking disabled execution path.
        properties.requireValid();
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
            validateConfigurationForProbe();
            if (!properties.isLinuxBubblewrapMode())
                throw new IOException("no production sandbox backend is selected; sandbox_exec remains disabled");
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
        try { properties.requireValid(); }
        catch (RuntimeException invalid) {
            status = new ProbeStatus(true, false, clock.instant(), "backend_configuration_failed");
            return;
        }
        if (!properties.isLinuxBubblewrapMode()) return;
        try { verifyAvailable(); }
        catch (IOException | RuntimeException unavailable) {
            // verifyAvailable stores a sanitized reason and remains fail-closed.
        }
    }

    public ProbeStatus status() { return status; }

    private void validateConfigurationForProbe() throws IOException {
        try {
            properties.requireValid();
        } catch (IllegalStateException invalid) {
            throw new ConfigurationFailure(invalid.getMessage(), invalid);
        }
    }

    private static String reasonCode(Throwable failure) {
        if (failure instanceof ConfigurationFailure) return "backend_configuration_failed";
        if (failure instanceof SecurityException) return "backend_policy_failure";
        if (failure instanceof IOException) return "backend_probe_failed";
        return "backend_configuration_failed";
    }

    private static final class ConfigurationFailure extends IOException {
        private ConfigurationFailure(String message, Throwable cause) { super(message, cause); }
    }
}
