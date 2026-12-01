package com.miniagent.agent.sandbox;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class SandboxRuntimeProbeTest {
    @Test
    void doesNotProbeDockerOrPretendAnUnsupportedBackendIsAvailable() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("disabled");
        assertThatThrownBy(() -> new SandboxRuntimeProbe(properties, null).verifyAvailable())
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("no production sandbox backend is selected");
    }

    @Test
    void injectedLegacyRuntimeIsNeverContacted() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("docker");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        ContainerRuntime runtime = (args, timeout, capture, hard) -> {
            calls.incrementAndGet();
            throw new AssertionError("retired runtime must not be contacted");
        };
        assertThatThrownBy(() -> new SandboxRuntimeProbe(properties, null, runtime).verifyAvailable())
                .isInstanceOf(java.io.IOException.class).hasMessageContaining("Docker sandbox mode is retired");
        org.assertj.core.api.Assertions.assertThat(calls.get()).isZero();
    }

    @Test
    void invalidModeFailsConfigurationBeforeAnyBackendProbe() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("unknown-backend");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend() {
            @Override public void probe(SandboxProperties ignored) { calls.incrementAndGet(); }
        };
        SandboxRuntimeProbe probe = new SandboxRuntimeProbe(properties, null, backend,
                Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC));

        assertThatThrownBy(probe::verifyAvailable)
                .isInstanceOf(IOException.class).hasMessageContaining("sandbox mode must be disabled");
        org.assertj.core.api.Assertions.assertThat(calls.get()).isZero();
        org.assertj.core.api.Assertions.assertThat(probe.status().reason()).isEqualTo("backend_configuration_failed");
    }

    @Test
    void disabledModePassesConfigurationButNeverContactsBackend() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("disabled");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend() {
            @Override public void probe(SandboxProperties ignored) { calls.incrementAndGet(); }
        };
        SandboxRuntimeProbe probe = new SandboxRuntimeProbe(properties, null, backend,
                Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC));

        assertThatThrownBy(probe::verifyAvailable)
                .isInstanceOf(IOException.class).hasMessageContaining("no production sandbox backend");
        org.assertj.core.api.Assertions.assertThat(calls.get()).isZero();
    }

    @Test
    void disabledModeStartupValidatesWithoutProbing() {
        SandboxProperties properties = new SandboxProperties();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend() {
            @Override public void probe(SandboxProperties ignored) { calls.incrementAndGet(); }
        };
        SandboxRuntimeProbe probe = new SandboxRuntimeProbe(properties, null, backend,
                Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC));

        assertThatCode(probe::validateSelectedBackendAtStartup).doesNotThrowAnyException();

        assertThat(calls.get()).isZero();
        assertThat(probe.status()).isEqualTo(new SandboxRuntimeProbe.ProbeStatus(false, false, null, "not_checked"));
    }

    @Test
    void retiredUnknownMissingAndInvalidTestModesRejectStartupBeforeBackendContact() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend() {
            @Override public void probe(SandboxProperties ignored) { calls.incrementAndGet(); }
        };
        for (String mode : java.util.Arrays.asList("docker", "unknown", null, "test")) {
            SandboxProperties properties = new SandboxProperties();
            properties.setMode(mode);
            SandboxRuntimeProbe probe = new SandboxRuntimeProbe(properties, null, backend,
                    Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC));

            assertThat(properties.validationErrors()).as("invalid mode %s", mode).isNotEmpty();
            assertThatThrownBy(probe::validateSelectedBackendAtStartup)
                    .as("invalid mode %s", mode).isInstanceOf(IllegalStateException.class);
        }
        assertThat(calls.get()).isZero();
    }

    @Test
    void probeFreshnessRejectsMissingFutureAndUnboundedTimestamps() {
        Instant checked = Instant.parse("2026-11-30T10:00:00Z");
        Duration maxAge = Duration.ofMinutes(2);
        var success = new SandboxRuntimeProbe.ProbeStatus(true, true, checked, "");
        assertThat(success.isFreshAt(checked, maxAge)).isTrue();
        assertThat(success.isFreshAt(checked.plus(maxAge), maxAge)).isTrue();
        assertThat(success.isFreshAt(checked.plus(maxAge).plusNanos(1), maxAge)).isFalse();
        assertThat(success.isFreshAt(checked.minusNanos(1), maxAge)).isFalse();
        assertThat(success.ageMillisAt(checked.minusNanos(1))).isEqualTo(-1);
        assertThat(success.isFreshAt(null, maxAge)).isFalse();
        assertThat(success.isFreshAt(checked, Duration.ZERO)).isFalse();
        assertThat(success.isFreshAt(checked, Duration.ofSeconds(-1))).isFalse();
        assertThat(success.isFreshAt(checked, null)).isFalse();
        var missing = new SandboxRuntimeProbe.ProbeStatus(true, true, null, "");
        assertThat(missing.isFreshAt(checked, maxAge)).isFalse();
        assertThat(missing.ageMillisAt(checked)).isEqualTo(-1);
        assertThat(new SandboxRuntimeProbe.ProbeStatus(false, true, checked, "").isFreshAt(checked, maxAge)).isFalse();
        assertThat(new SandboxRuntimeProbe.ProbeStatus(true, true, Instant.MIN, "").ageMillisAt(Instant.MAX))
                .isEqualTo(-1);
    }

    @Test
    void configuredBackendStartupProbeRecordsSuccess() {
        SandboxProperties properties = validLinuxProperties();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend() {
            @Override public void probe(SandboxProperties ignored) { }
        };
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        SandboxRuntimeProbe probe = new SandboxRuntimeProbe(properties, null, backend,
                Clock.fixed(now, ZoneOffset.UTC));

        probe.validateSelectedBackendAtStartup();

        org.assertj.core.api.Assertions.assertThat(probe.status())
                .isEqualTo(new SandboxRuntimeProbe.ProbeStatus(true, true, now, ""));
    }

    @Test
    void configuredBackendProbeFailureRecordsOnlySafeReasonCode() {
        SandboxProperties properties = validLinuxProperties();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend() {
            @Override public void probe(SandboxProperties ignored) throws IOException {
                throw new IOException("secret /home/customer/private/path");
            }
        };
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        SandboxRuntimeProbe probe = new SandboxRuntimeProbe(properties, null, backend,
                Clock.fixed(now, ZoneOffset.UTC));

        org.assertj.core.api.Assertions.assertThatThrownBy(probe::validateSelectedBackendAtStartup)
                .isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThat(probe.status())
                .isEqualTo(new SandboxRuntimeProbe.ProbeStatus(true, false, now, "backend_probe_failed"));
        org.assertj.core.api.Assertions.assertThat(probe.status().reason()).doesNotContain("customer", "/home");
    }

    @Test
    void periodicProbeUpdatesPreviouslyHealthyStatusWhenTheRuntimeDisappears() {
        SandboxProperties properties = validLinuxProperties();
        var unavailable = new java.util.concurrent.atomic.AtomicBoolean();
        LinuxBubblewrapBackend backend = new LinuxBubblewrapBackend() {
            @Override public void probe(SandboxProperties ignored) throws IOException {
                if (unavailable.get()) throw new IOException("runtime vanished at /private/path");
            }
        };
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        SandboxRuntimeProbe probe = new SandboxRuntimeProbe(properties, null, backend,
                Clock.fixed(now, ZoneOffset.UTC));

        probe.validateSelectedBackendAtStartup();
        org.assertj.core.api.Assertions.assertThat(probe.status().available()).isTrue();

        unavailable.set(true);
        probe.refreshSelectedBackendStatus();

        org.assertj.core.api.Assertions.assertThat(probe.status().available()).isFalse();
        org.assertj.core.api.Assertions.assertThat(probe.status().reason()).isEqualTo("backend_probe_failed")
                .doesNotContain("private", "/private");
    }

    private static SandboxProperties validLinuxProperties() {
        return new SandboxProperties() {
            { setMode("linux-bwrap"); setReceiptSigningKey("test-key-that-is-long-enough-for-sandbox-tests"); }
            @Override public void requireValid() { }
        };
    }
}
