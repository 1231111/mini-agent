package com.miniagent.config.security;

import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxRequestFactory;
import com.miniagent.agent.sandbox.managed.SandboxOperationJournal;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Boundary tests; mocked capabilities do not constitute VM or platform acceptance evidence. */
class LocalVmSandboxValidationVerifierTest {
    private static final String TENANT = "tenant-7";
    private static final String SESSION = "validation-session";
    private static final String EXECUTION = "planner-execution-1";
    private static final String COMMAND = "python3 -m unittest";
    private static final UUID EXECUTION_ID = SandboxValidationContext.executionId(TENANT, 7L, SESSION, EXECUTION);
    private static final SandboxExecutionIdentity IDENTITY = new SandboxExecutionIdentity(TENANT, "7", SESSION,
            EXECUTION_ID, UUID.fromString("45b84505-bd93-4e7c-91ce-0cb7955a4cae"));
    @TempDir Path workspace;
    private ManagedSandboxExecutionCoordinator coordinator;
    private ManagedSandboxRequestFactory factory;
    private LocalVmSandboxConfiguration.SandboxValidationVerifier verifier;
    private ManagedSandboxExecutionCoordinator.Result result;
    private ManagedSandboxExecutionCoordinator.CompletedExecution completion;
    private ManagedSandboxExecutionCoordinator.VerifiedFailure failure;
    private SandboxExecutionRequest request;
    private SandboxValidationContext.Scope validationScope;

    @BeforeEach void setUp() throws Exception {
        workspace = workspace.toRealPath();
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant(TENANT);
        WorkspaceContext.setSessionOverride(SESSION);
        WorkspaceContext.setRootOverride(workspace);
        validationScope = SandboxValidationContext.bind(EXECUTION_ID);
        coordinator = mock(ManagedSandboxExecutionCoordinator.class);
        factory = mock(ManagedSandboxRequestFactory.class);
        verifier = new LocalVmSandboxConfiguration.SandboxValidationVerifier(coordinator, factory);
        request = mock(SandboxExecutionRequest.class);
        when(request.identity()).thenReturn(IDENTITY);
        when(request.requestDigest()).thenReturn("a".repeat(64));
        when(request.input()).thenReturn(new SandboxInputArtifact("input-1", "b".repeat(64), 10, 1));
        var provider = new SandboxOperationJournal.ProviderBinding("vm-provider", "c".repeat(64), "d".repeat(64));
        completion = mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class);
        when(completion.request()).thenReturn(request);
        when(completion.provider()).thenReturn(provider);
        when(completion.outputSha256()).thenReturn("e".repeat(64));
        when(completion.artifactSha256ById()).thenReturn(Map.of("artifact-1", "f".repeat(64)));
        when(completion.journalVersion()).thenReturn(4L);
        failure = mock(ManagedSandboxExecutionCoordinator.VerifiedFailure.class);
        when(failure.request()).thenReturn(request);
        when(failure.provider()).thenReturn(provider);
        when(failure.outputSha256()).thenReturn("e".repeat(64));
        when(failure.artifactSha256ById()).thenReturn(Map.of("artifact-1", "f".repeat(64)));
        when(failure.journalVersion()).thenReturn(4L);
        result = mock(ManagedSandboxExecutionCoordinator.Result.class);
        when(result.completion()).thenReturn(Optional.of(completion));
        when(result.failure()).thenReturn(Optional.empty());
        when(coordinator.resume(IDENTITY)).thenReturn(result);
        when(factory.matchesCurrentSnapshot(request, COMMAND, workspace)).thenReturn(true);
    }

    @AfterEach void cleanUp() {
        if (validationScope != null) validationScope.close();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void missingTrustedExecutionContextRejectsSelectorWithoutResumingAnything() {
        try (var ignored = SandboxValidationContext.bind((UUID) null)) {
            assertThat(verifier.verify(ManagedSandboxProofRef.from(completion), COMMAND)).isFalse();
        }
        verifyNoInteractions(coordinator, factory);
    }

    @Test void matchingDurableCompletionAndFreshSourceAreRequiredForSuccess() throws Exception {
        assertThat(verifier.verify(ManagedSandboxProofRef.from(completion), COMMAND)).isTrue();
        verify(coordinator).resume(IDENTITY);
        verify(factory).matchesCurrentSnapshot(request, COMMAND, workspace);
    }

    @Test void changedRequestOutputOrProviderSelectorCannotBorrowTheDurableCompletion() throws Exception {
        ManagedSandboxProofRef original = ManagedSandboxProofRef.from(completion);
        for (ManagedSandboxProofRef tampered : java.util.List.of(
                changed(original, "1".repeat(64), original.outputSha256(), original.providerId()),
                changed(original, original.requestDigest(), "2".repeat(64), original.providerId()),
                changed(original, original.requestDigest(), original.outputSha256(), "another-provider"))) {
            assertThat(verifier.verify(tampered, COMMAND)).isFalse();
        }
        verify(factory, never()).matchesCurrentSnapshot(any(), any(), any());
    }

    @Test void changedSourceAndUnavailableSnapshotKeepTheGateClosed() throws Exception {
        ManagedSandboxProofRef reference = ManagedSandboxProofRef.from(completion);
        when(factory.matchesCurrentSnapshot(request, COMMAND, workspace)).thenReturn(false);
        assertThat(verifier.verify(reference, COMMAND)).isFalse();
        when(factory.matchesCurrentSnapshot(request, COMMAND, workspace)).thenThrow(new IOException("CAS read unavailable"));
        assertThat(verifier.verify(reference, COMMAND)).isFalse();
    }

    @Test void unavailableCoordinatorAndWrongExecutionIdentityFailClosed() {
        ManagedSandboxProofRef reference = ManagedSandboxProofRef.from(completion);
        when(coordinator.resume(IDENTITY)).thenThrow(new IllegalStateException("journal unavailable"));
        assertThat(verifier.verify(reference, COMMAND)).isFalse();
        try (var ignored = SandboxValidationContext.bind(UUID.randomUUID())) {
            assertThat(verifier.verify(reference, COMMAND)).isFalse();
        }
    }

    @Test void verifiedFailureCanOnlyResolveItsFailureOutcome() {
        when(result.completion()).thenReturn(Optional.empty());
        when(result.failure()).thenReturn(Optional.of(failure));
        ManagedSandboxProofRef failedReference = ManagedSandboxProofRef.from(failure);
        assertThat(verifier.verify(failedReference, COMMAND)).isTrue();
        assertThat(failedReference.outcome()).isEqualTo(ManagedSandboxProofRef.Outcome.VERIFIED_FAILURE);
        assertThat(verifier.verify(ManagedSandboxProofRef.from(completion), COMMAND)).isFalse();
        when(result.completion()).thenReturn(Optional.of(completion));
        when(result.failure()).thenReturn(Optional.empty());
        assertThat(verifier.verify(failedReference, COMMAND)).isFalse();
    }

    @Test void blankOrMissingSelectorsAreRejectedBeforeAnyResume() {
        assertThat(verifier.verify((ManagedSandboxProofRef) null, COMMAND)).isFalse();
        assertThat(verifier.verify(ManagedSandboxProofRef.from(completion), " ")).isFalse();
        verifyNoInteractions(coordinator, factory);
    }

    private static ManagedSandboxProofRef changed(ManagedSandboxProofRef reference,
                                                 String requestDigest, String outputSha256, String provider) {
        return new ManagedSandboxProofRef(reference.schemaVersion(), reference.outcome(), reference.identity(),
                requestDigest, reference.inputSha256(), outputSha256, provider, reference.descriptorSha256(),
                reference.acceptanceEvidenceSha256(), reference.journalVersion(), reference.artifactSha256ById());
    }
}
