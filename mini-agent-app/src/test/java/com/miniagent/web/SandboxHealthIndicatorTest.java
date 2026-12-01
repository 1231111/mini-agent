package com.miniagent.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.sandbox.SandboxRunJournal;
import com.miniagent.agent.sandbox.SandboxRuntimeProbe;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SandboxHealthIndicatorTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void disabledBackendIsReportedWithoutFailingApplicationHealth() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("disabled");
        SandboxRunJournal journal = mock(SandboxRunJournal.class);
        SandboxRuntimeProbe probe = mock(SandboxRuntimeProbe.class);
        when(journal.reaperStatus()).thenReturn(new SandboxRunJournal.ReaperStatus(null, null, null, 0, "not_checked"));
        when(probe.status()).thenReturn(new SandboxRuntimeProbe.ProbeStatus(false, false, null, "not_checked"));

        SandboxHealthIndicator indicator = indicator(properties, journal, probe,
                Instant.parse("2026-11-30T10:00:00Z"), Duration.ofMinutes(2));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        assertThat(indicator.status()).containsEntry("executionConfigured", false)
                .containsEntry("executionAvailable", false)
                .containsEntry("reason", "backend_disabled");
    }

    @Test
    void configuredBackendIsUnavailableUntilStartupProbePasses() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("linux-bwrap");
        SandboxRunJournal journal = mock(SandboxRunJournal.class);
        SandboxRuntimeProbe probe = mock(SandboxRuntimeProbe.class);
        when(journal.reaperStatus()).thenReturn(new SandboxRunJournal.ReaperStatus(null, null, null, 0, "not_checked"));
        when(probe.status()).thenReturn(new SandboxRuntimeProbe.ProbeStatus(false, false, null, "not_checked"));

        SandboxHealthIndicator indicator = indicator(properties, journal, probe,
                Instant.parse("2026-11-30T10:00:00Z"), Duration.ofMinutes(2));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(indicator.status()).containsEntry("executionConfigured", true)
                .containsEntry("executionAvailable", false)
                .containsEntry("reason", "backend_not_probed");
    }

    @Test
    void successfulProbeAndReconciliationExposeAvailableStatus() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("linux-bwrap");
        SandboxRunJournal journal = mock(SandboxRunJournal.class);
        SandboxRuntimeProbe probe = mock(SandboxRuntimeProbe.class);
        Instant checked = Instant.parse("2026-11-29T10:00:00Z");
        when(journal.isBlocked()).thenReturn(false);
        when(journal.reaperStatus()).thenReturn(new SandboxRunJournal.ReaperStatus(
                checked, checked, null, 2, ""));
        when(probe.status()).thenReturn(new SandboxRuntimeProbe.ProbeStatus(true, true, checked, ""));

        SandboxHealthIndicator indicator = indicator(properties, journal, probe, checked, Duration.ofMinutes(2));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        assertThat(indicator.status()).containsEntry("executionAvailable", true)
                .containsEntry("lastReapedCount", 2)
                .containsEntry("lastReaperSuccessAt", checked.toString());
    }

    @Test
    void uncertainCleanupOverridesSuccessfulStartupProbeAndNeverLeaksPathsOrKeys() throws Exception {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("linux-bwrap");
        properties.setReceiptSigningKey("secret-receipt-key-that-must-not-appear-123456");
        SandboxRunJournal journal = mock(SandboxRunJournal.class);
        SandboxRuntimeProbe probe = mock(SandboxRuntimeProbe.class);
        Instant checked = Instant.parse("2026-11-29T10:00:00Z");
        when(journal.isBlocked()).thenReturn(true);
        when(journal.reaperStatus()).thenReturn(new SandboxRunJournal.ReaperStatus(
                checked, checked, checked.plusSeconds(1), 0, "cleanup_unconfirmed"));
        when(probe.status()).thenReturn(new SandboxRuntimeProbe.ProbeStatus(true, true, checked, ""));

        SandboxHealthIndicator indicator = indicator(properties, journal, probe, checked, Duration.ofMinutes(2));
        var status = indicator.status();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(status).containsEntry("cleanupBlocked", true)
                .containsEntry("executionAvailable", false)
                .containsEntry("reason", "cleanup_unconfirmed")
                .containsEntry("lastReaperFailureReason", "cleanup_unconfirmed");
        String serialized = json.writeValueAsString(status);
        assertThat(serialized).doesNotContain("secret-receipt-key", "sandbox-staging", "D:\\", "/home/");
    }

    @Test
    void staleSuccessfulProbeIsNotReportedAsAvailable() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("linux-bwrap");
        SandboxRunJournal journal = mock(SandboxRunJournal.class);
        SandboxRuntimeProbe probe = mock(SandboxRuntimeProbe.class);
        Instant checked = Instant.parse("2026-11-30T10:00:00Z");
        Instant now = checked.plusSeconds(121);
        when(journal.isBlocked()).thenReturn(false);
        when(journal.reaperStatus()).thenReturn(new SandboxRunJournal.ReaperStatus(checked, checked, null, 0, ""));
        when(probe.status()).thenReturn(new SandboxRuntimeProbe.ProbeStatus(true, true, checked, ""));

        SandboxHealthIndicator indicator = indicator(properties, journal, probe, now, Duration.ofMinutes(2));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(indicator.status()).containsEntry("executionAvailable", false)
                .containsEntry("startupProbeFresh", false)
                .containsEntry("reason", "backend_probe_stale")
                .containsEntry("startupProbeAgeMs", 121_000L);
    }

    @Test
    void changingDisabledModeToUnknownOrMissingMakesHealthDown() {
        SandboxProperties properties = new SandboxProperties();
        SandboxRunJournal journal = mock(SandboxRunJournal.class);
        SandboxRuntimeProbe probe = mock(SandboxRuntimeProbe.class);
        Instant now = Instant.parse("2026-11-30T10:00:00Z");
        when(journal.reaperStatus()).thenReturn(new SandboxRunJournal.ReaperStatus(null, null, null, 0, "not_checked"));
        when(probe.status()).thenReturn(new SandboxRuntimeProbe.ProbeStatus(false, false, null, "not_checked"));
        SandboxHealthIndicator indicator = indicator(properties, journal, probe, now, Duration.ofMinutes(2));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);

        for (String mode : java.util.Arrays.asList("unknown", "docker", null)) {
            properties.setMode(mode);
            assertThat(indicator.health().getStatus()).as("invalid mode %s", mode).isEqualTo(Status.DOWN);
            assertThat(indicator.status()).containsEntry("executionAvailable", false)
                    .containsEntry("reason", "unsupported_backend_mode");
        }
        properties.setMode("test");
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        assertThat(indicator.status()).containsEntry("executionAvailable", false)
                .containsEntry("reason", "test_backend_not_available_for_application_execution");
    }

    @Test
    void futureOrMissingSuccessfulProbeTimestampCannotClaimExecutionAvailable() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("linux-bwrap");
        SandboxRunJournal journal = mock(SandboxRunJournal.class);
        SandboxRuntimeProbe probe = mock(SandboxRuntimeProbe.class);
        Instant now = Instant.parse("2026-11-30T10:00:00Z");
        when(journal.reaperStatus()).thenReturn(new SandboxRunJournal.ReaperStatus(now, now, null, 0, ""));
        SandboxHealthIndicator indicator = indicator(properties, journal, probe, now, Duration.ofMinutes(2));

        for (Instant timestamp : java.util.Arrays.asList(now.plusMillis(1), null)) {
            when(probe.status()).thenReturn(new SandboxRuntimeProbe.ProbeStatus(true, true, timestamp, ""));
            assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
            assertThat(indicator.status()).containsEntry("executionAvailable", false)
                    .containsEntry("startupProbeFresh", false)
                    .containsEntry("reason", "backend_probe_stale")
                    .containsEntry("startupProbeAgeMs", -1L);
        }
    }

    private static SandboxHealthIndicator indicator(SandboxProperties properties, SandboxRunJournal journal,
                                                     SandboxRuntimeProbe probe, Instant now, Duration maxAge) {
        return new SandboxHealthIndicator(properties, journal, probe,
                Clock.fixed(now, ZoneOffset.UTC), maxAge);
    }
}
