package com.miniagent.agent.sandbox;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
