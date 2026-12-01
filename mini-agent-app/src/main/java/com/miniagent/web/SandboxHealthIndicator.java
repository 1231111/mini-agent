package com.miniagent.web;

import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.sandbox.SandboxRunJournal;
import com.miniagent.agent.sandbox.SandboxRuntimeProbe;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reports whether the isolated code-execution path is operational. Detailed status is available
 * only on the system-admin API; the public actuator health endpoint hides component details.
 */
@RestController("sandboxHealthIndicator")
@RequestMapping("/api/admin/sandbox")
public class SandboxHealthIndicator implements HealthIndicator {
    private final SandboxProperties properties;
    private final SandboxRunJournal journal;
    private final SandboxRuntimeProbe runtimeProbe;
    private final Clock clock;
    private final Duration probeMaxAge;

    /** Spring wiring keeps the freshness bound configurable and fail-closed. */
    @Autowired
    public SandboxHealthIndicator(SandboxProperties properties, SandboxRunJournal journal,
                                  SandboxRuntimeProbe runtimeProbe,
                                  @Value("${agent.tools.sandbox.health-probe-max-age-ms:120000}") long probeMaxAgeMs) {
        this(properties, journal, runtimeProbe, Clock.systemUTC(), Duration.ofMillis(probeMaxAgeMs));
    }

    /** Compatibility constructor for direct tests and non-Spring callers. */
    public SandboxHealthIndicator(SandboxProperties properties, SandboxRunJournal journal,
                                  SandboxRuntimeProbe runtimeProbe) {
        this(properties, journal, runtimeProbe, Clock.systemUTC(), Duration.ofMinutes(2));
    }

    SandboxHealthIndicator(SandboxProperties properties, SandboxRunJournal journal,
                          SandboxRuntimeProbe runtimeProbe, Clock clock, Duration probeMaxAge) {
        this.properties = properties;
        this.journal = journal;
        this.runtimeProbe = runtimeProbe;
        this.clock = clock;
        if (probeMaxAge == null || probeMaxAge.isNegative() || probeMaxAge.isZero())
            throw new IllegalArgumentException("sandbox probe max age must be positive");
        this.probeMaxAge = probeMaxAge;
    }

    @Override
    public Health health() {
        Map<String, Object> status = status();
        if ("disabled".equals(properties.getMode()) || properties.isTestOnlyMode()) {
            // These modes intentionally provide no application execution path.
            // An unrecognized mode is a configuration failure, not a healthy
            // disabled backend, including after a runtime configuration change.
            return Health.up().withDetails(status).build();
        }
        return Boolean.TRUE.equals(status.get("executionAvailable"))
                ? Health.up().withDetails(status).build()
                : Health.down().withDetails(status).build();
    }

    /** Protected by SecurityConfig's /api/admin/** SYSTEM_ADMIN rule. */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> statusEndpoint() {
        Map<String, Object> status = status();
        return ResponseEntity.ok(status);
    }

    Map<String, Object> status() {
        SandboxRuntimeProbe.ProbeStatus probe = runtimeProbe.status();
        SandboxRunJournal.ReaperStatus reaper = journal.reaperStatus();
        boolean configured = properties.isLinuxBubblewrapMode();
        Instant now = clock.instant();
        boolean probeFresh = probe.isFreshAt(now, probeMaxAge);
        boolean available = configured && probe.checked() && probe.available() && probeFresh && !journal.isBlocked();
        String reason = !configured ? disabledReason()
                : journal.isBlocked() ? "cleanup_unconfirmed"
                : !probe.checked() ? "backend_not_probed"
                : !probe.available() ? probe.reason()
                : !probeFresh ? "backend_probe_stale"
                : "";

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", safeMode(properties.getMode()));
        result.put("executionConfigured", configured);
        result.put("executionAvailable", available);
        result.put("cleanupBlocked", journal.isBlocked());
        result.put("reason", reason);
        result.put("startupProbeChecked", probe.checked());
        result.put("startupProbeAvailable", probe.available());
        result.put("startupProbeFresh", probeFresh);
        result.put("startupProbeAgeMs", probe.ageMillisAt(now));
        result.put("startupProbeAt", iso(probe.checkedAt()));
        result.put("startupProbeReason", probe.reason());
        result.put("lastReaperAttemptAt", iso(reaper.lastAttemptAt()));
        result.put("lastReaperSuccessAt", iso(reaper.lastSuccessfulAt()));
        result.put("lastReaperFailureAt", iso(reaper.lastFailedAt()));
        result.put("lastReapedCount", reaper.lastReapedCount());
        result.put("lastReaperFailureReason", reaper.lastFailureReason());
        return java.util.Collections.unmodifiableMap(result);
    }

    private String disabledReason() {
        if (properties.isTestOnlyMode()) return "test_backend_not_available_for_application_execution";
        if ("disabled".equals(properties.getMode())) return "backend_disabled";
        return "unsupported_backend_mode";
    }

    private static String safeMode(String mode) {
        if ("disabled".equals(mode) || "test".equals(mode) || "linux-bwrap".equals(mode)) return mode;
        return "unsupported";
    }

    private static String iso(java.time.Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
