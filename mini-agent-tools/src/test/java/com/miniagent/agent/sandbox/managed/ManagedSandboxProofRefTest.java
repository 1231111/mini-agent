package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManagedSandboxProofRefTest {
    private static ManagedSandboxProofRef ref() {
        return new ManagedSandboxProofRef(1, ManagedSandboxProofRef.Outcome.SUCCESS,
                new SandboxExecutionIdentity("tenant-1", "7", "session-1", UUID.randomUUID(), UUID.randomUUID()),
                "a".repeat(64), "b".repeat(64), "c".repeat(64), "provider-1", "d".repeat(64),
                "e".repeat(64), 4, Map.of("result-main", "f".repeat(64)));
    }

    @Test void strictCodecRoundTripsAndRejectsTrailingOrUnknownFields() {
        ManagedSandboxProofRef expected = ref();
        assertThat(ManagedSandboxProofRef.fromJsonStrict(expected.toJson())).isEqualTo(expected);
        assertThatThrownBy(() -> ManagedSandboxProofRef.fromJsonStrict(expected.toJson() + " {}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ManagedSandboxProofRef.fromJsonStrict(expected.toJson()
                .replace("\"schemaVersion\":1", "\"unknown\":true,\"schemaVersion\":1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void successReferenceRequiresOutputDigestAndUsesExplicitOutcome() {
        assertThatThrownBy(() -> new ManagedSandboxProofRef(1, ManagedSandboxProofRef.Outcome.SUCCESS,
                ref().identity(), "a".repeat(64), "b".repeat(64), null, "provider-1", "d".repeat(64),
                "e".repeat(64), 1, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        ManagedSandboxProofRef failure = new ManagedSandboxProofRef(1, ManagedSandboxProofRef.Outcome.VERIFIED_FAILURE,
                ref().identity(), "a".repeat(64), "b".repeat(64), null, "provider-1", "d".repeat(64),
                "e".repeat(64), 1, Map.of());
        assertThat(failure.outcome()).isEqualTo(ManagedSandboxProofRef.Outcome.VERIFIED_FAILURE);
    }
}
