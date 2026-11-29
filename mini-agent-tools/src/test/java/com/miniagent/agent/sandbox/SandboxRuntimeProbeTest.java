package com.miniagent.agent.sandbox;

import org.junit.jupiter.api.Test;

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
}
