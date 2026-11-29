package com.miniagent.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.sandbox.SandboxRunJournal;
import com.miniagent.agent.sandbox.SandboxRuntimeProbe;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.time.Instant;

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

        SandboxHealthIndicator indicator = new SandboxHealthIndicator(properties, journal, probe);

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

        SandboxHealthIndicator indicator = new SandboxHealthIndicator(properties, journal, probe);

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

        SandboxHealthIndicator indicator = new SandboxHealthIndicator(properties, journal, probe);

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

        SandboxHealthIndicator indicator = new SandboxHealthIndicator(properties, journal, probe);
        var status = indicator.status();

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(status).containsEntry("cleanupBlocked", true)
                .containsEntry("executionAvailable", false)
                .containsEntry("reason", "cleanup_unconfirmed")
                .containsEntry("lastReaperFailureReason", "cleanup_unconfirmed");
        String serialized = json.writeValueAsString(status);
        assertThat(serialized).doesNotContain("secret-receipt-key", "sandbox-staging", "D:\\", "/home/");
    }
}
