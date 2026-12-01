package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.artifact.SandboxBundleCodec;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class WasiCandidateRequestFactoryTest {
    private final OwnerScopedSandboxArtifactStore artifacts = mock(OwnerScopedSandboxArtifactStore.class);
    private final Map<String, byte[]> blobs = new HashMap<>();
    private final SandboxBundleCodec codec = new SandboxBundleCodec();
    private final ManagedSandboxRequestFactory factory = new ManagedSandboxRequestFactory(artifacts, true);
    private static final String HARNESS = "assert candidate.product([2, 3]) == 6\n";
    private static final String BAD = "def product(values):\n    return sum(values)\n";
    private static final String GOOD = "def product(values):\n    return values[0] * values[1]\n";

    @BeforeEach void setUp() throws Exception {
        OwnerContext.setCurrentUser(31L); OwnerContext.setCurrentTenant("wasi-candidate");
        WorkspaceContext.setSessionOverride("session");
        when(artifacts.putInput(any())).thenAnswer(invocation -> {
            List<SandboxBundleCodec.Entry> entries = invocation.getArgument(0);
            byte[] bytes = codec.encode(entries);
            SandboxInputArtifact artifact = codec.validate(new ByteArrayInputStream(bytes));
            blobs.put(artifact.sha256(), bytes); return artifact;
        });
        when(artifacts.openVerified(any())).thenAnswer(invocation -> {
            SandboxExecutionRequest request = invocation.getArgument(0);
            return new ByteArrayInputStream(blobs.get(request.input().sha256()));
        });
    }

    @AfterEach void clear() {
        OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant(); WorkspaceContext.clearAll();
    }

    @Test void changedCandidateBindsNewInputWhileFrozenHarnessRemainsVerifiable() throws Exception {
        UUID execution = UUID.randomUUID();
        var failed = factory.create(execution, UUID.randomUUID(), HARNESS, BAD, 45, null);
        var corrected = factory.create(execution, UUID.randomUUID(), HARNESS, GOOD, 45, null);
        assertThat(corrected.identity()).isNotEqualTo(failed.identity());
        assertThat(corrected.input().sha256()).isNotEqualTo(failed.input().sha256());
        assertThat(corrected.requestDigest()).isNotEqualTo(failed.requestDigest());
        assertThat(corrected.input().fileCount()).isEqualTo(2);
        var entries = codec.decode(blobs.get(corrected.input().sha256()));
        assertThat(entries).extracting(SandboxBundleCodec.Entry::relativePath)
                .containsExactly("input/candidate.py", "input/main.py");
        assertThat(new String(entries.get(0).content(), StandardCharsets.UTF_8)).isEqualTo(GOOD);
        assertThat(new String(entries.get(1).content(), StandardCharsets.UTF_8)).isEqualTo(HARNESS);
        assertThat(factory.matchesCurrentSnapshot(corrected, HARNESS, GOOD, null)).isTrue();
        assertThat(factory.matchesCurrentSnapshot(corrected, HARNESS, BAD, null)).isFalse();
        assertThat(factory.matchesCurrentSnapshot(corrected, HARNESS, (String) null, null)).isFalse();
        // A durable verifier resolves the candidate from this exact request's sealed CAS input.
        assertThat(factory.matchesCurrentSnapshot(corrected, HARNESS, null)).isTrue();
        assertThat(factory.matchesCurrentSnapshot(corrected, HARNESS + "# changed", null)).isFalse();
    }

    @Test void absentCandidatePreservesDirectSourceAndNeverInheritsAnotherCandidate() throws Exception {
        String source = "print(6)\n";
        var request = factory.create(UUID.randomUUID(), UUID.randomUUID(), source, 45, null);
        var entries = codec.decode(blobs.get(request.input().sha256()));
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().relativePath()).isEqualTo("input/main.py");
        assertThat(new String(entries.getFirst().content(), StandardCharsets.UTF_8)).isEqualTo(source);
        assertThat(factory.matchesCurrentSnapshot(request, source, (String) null, null)).isTrue();
        assertThat(factory.matchesCurrentSnapshot(request, source, GOOD, null)).isFalse();
    }

    @Test void malformedOrOversizedCandidateFailsBeforeCasPublication() throws Exception {
        for (String candidate : List.of(" ", "\u0000", "\ud800", "#".repeat(65_536))) {
            assertThatThrownBy(() -> factory.create(UUID.randomUUID(), UUID.randomUUID(), HARNESS, candidate, 45, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verify(artifacts, never()).putInput(any());
        var vmFactory = new ManagedSandboxRequestFactory(artifacts);
        assertThatThrownBy(() -> vmFactory.create(UUID.randomUUID(), UUID.randomUUID(), HARNESS, GOOD, 45, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only by the WASI profile");
    }
}
