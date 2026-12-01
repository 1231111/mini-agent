package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileSandboxOutputVerifierTest {
    @TempDir Path root;
    private SandboxExecutionRequest request;
    private SandboxExecutionReceipt receipt;
    private byte[] output;
    private String digest;

    @BeforeEach void setUp() throws Exception {
        root = root.toRealPath();
        OwnerContext.setCurrentUser(7L); OwnerContext.setCurrentTenant("tenant-7");
        WorkspaceContext.setSessionOverride("session-7");
        var limits = new SandboxResourceLimits(1_000, 1_048_576, 1_024, 2, 1_000, 64);
        var policy = new SandboxExecutionPolicy("python-tests", "v1", Set.of(SandboxCapability.NETWORK_ISOLATION),
                Set.of("python"), Set.of(), Set.of(), limits, 1_024, 10, false,
                new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
        request = new SandboxExecutionRequest(new SandboxExecutionIdentity("tenant-7", "7", "session-7", UUID.randomUUID(), UUID.randomUUID()),
                new SandboxInputArtifact("input", "a".repeat(64), 10, 1), policy,
                new SandboxCommand("python", List.of(), "workspace", Set.of()), limits);
        output = "test output".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        digest = SandboxCanonicalizer.sha256(output);
        Files.write(root.resolve(digest + ".blob"), output);
        receipt = mock(SandboxExecutionReceipt.class);
        when(receipt.identity()).thenReturn(request.identity()); when(receipt.requestDigest()).thenReturn(request.requestDigest());
        when(receipt.outputSha256()).thenReturn(digest); when(receipt.artifactSha256ById()).thenReturn(Map.of("report", digest));
    }
    @AfterEach void clear() {
        OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant(); WorkspaceContext.clearAll();
    }

    @Test void opensOnlyTheSignedDigestNamesAndExactOwnerScope() throws Exception {
        var channel = new FileSandboxOutputVerifier(root);
        try (var snapshot = channel.open(request, receipt)) {
            try (var input = snapshot.openOutput()) { assertThat(input.readAllBytes()).isEqualTo(output); }
            assertThat(snapshot.artifactIds()).containsExactly("report");
            assertThatThrownBy(() -> snapshot.openArtifact("../escape")).isInstanceOf(java.io.IOException.class);
            try (var input = snapshot.openArtifact("report")) { assertThat(input.readAllBytes()).isEqualTo(output); }
        }
        OwnerContext.setCurrentUser(8L);
        assertThatThrownBy(() -> channel.open(request, receipt)).isInstanceOf(java.io.IOException.class);
    }

    @Test void changingThePinnedRootOrGrowingTheBlobCannotPass() throws Exception {
        Path spool = Files.createDirectory(root.resolve("spool"));
        Files.write(spool.resolve(digest + ".blob"), output);
        var channel = new FileSandboxOutputVerifier(spool);
        try (var snapshot = channel.open(request, receipt)) {
            try (var stream = snapshot.openOutput()) {
                Files.write(spool.resolve(digest + ".blob"), new byte[65]);
                assertThatThrownBy(stream::readAllBytes).isInstanceOf(java.io.IOException.class);
            } catch (java.io.IOException expectedVersionFailure) {
                assertThat(expectedVersionFailure).hasMessageContaining("bounded");
            }
        }
        Files.move(spool, root.resolve("retired-spool")); Files.createDirectory(spool);
        assertThatThrownBy(() -> channel.open(request, receipt)).isInstanceOf(java.io.IOException.class);
    }

    @Test void forgedRequestBindingAndNonDigestOutputReferencesAreRefused() throws Exception {
        var channel = new FileSandboxOutputVerifier(root);
        when(receipt.requestDigest()).thenReturn("b".repeat(64));
        assertThatThrownBy(() -> channel.open(request, receipt)).isInstanceOf(java.io.IOException.class);
        when(receipt.requestDigest()).thenReturn(request.requestDigest());
        when(receipt.outputSha256()).thenReturn("../outside");
        try (var snapshot = channel.open(request, receipt)) {
            assertThatThrownBy(snapshot::openOutput).isInstanceOf(java.io.IOException.class);
        }
    }
}
