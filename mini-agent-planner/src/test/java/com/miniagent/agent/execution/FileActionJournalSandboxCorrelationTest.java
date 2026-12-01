package com.miniagent.agent.execution;

import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.managed.SandboxInvocationContext;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.managed.SandboxOperationJournal;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FileActionJournalSandboxCorrelationTest {
    @TempDir Path root;
    private static final String COMMAND = "print(1)";

    @Test void trustedCorrelationSurvivesRestartWithoutGrantingDispatchOrOrdinarySettlement() {
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "tenant"))) {
            String previous = WorkspaceContext.getSessionOverride();
            WorkspaceContext.setSessionOverride("session");
            try (var execution = SandboxValidationContext.bind("execution")) {
                var operation = new ActionJournalKey("session", "plan", "node", "call");
                var effect = new ActionJournalKey("session", "execution", "effect", "effect");
                SandboxOperationCorrelation correlation;
                try (var journal = new FileActionJournal(new AgentDataPaths(root.toString()))) {
                    journal.initialize();
                    journal.claim(operation, "sandbox_exec", "a".repeat(64), false);
                    journal.claimEffect(effect, "sandbox_exec", "b".repeat(64));
                    correlation = correlation(operation, effect);
                    bind(journal, correlation);
                    bind(journal, correlation);
                    assertThat(journal.sandboxOperation(effect, 1)).contains(correlation);
                    assertThat(journal.sandboxOperation(effect, 2)).isEmpty();
                    assertThat(journal.claimEffect(effect, "sandbox_exec", "b".repeat(64)).acquired()).isFalse();
                }
                try (var restarted = new FileActionJournal(new AgentDataPaths(root.toString()))) {
                    restarted.initialize();
                    assertThat(restarted.sandboxOperation(effect, 1)).contains(correlation);
                    assertThat(restarted.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
                    assertThatThrownBy(() -> restarted.append(new ActionJournalEntry(operation, "sandbox_exec", "a".repeat(64),
                            ActionExecutionStatus.SUCCEEDED, 1, System.currentTimeMillis(), "", "", "c".repeat(64))))
                            .isInstanceOf(IllegalStateException.class);
                    try (var anotherExecution = SandboxValidationContext.bind("other-execution")) {
                        assertThatThrownBy(() -> restarted.sandboxOperation(effect, 1)).isInstanceOf(SecurityException.class);
                    }
                }
            } finally { WorkspaceContext.setSessionOverride(previous); }
        }
    }

    @Test void correlationFactoryRejectsARequestForAnotherActionAttempt() {
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "tenant"))) {
            String previous = WorkspaceContext.getSessionOverride(); WorkspaceContext.setSessionOverride("session");
            try (var execution = SandboxValidationContext.bind("execution")) {
                var operation = new ActionJournalKey("session", "plan", "node", "call");
                var effect = new ActionJournalKey("session", "execution", "effect", "effect");
                assertThatThrownBy(() -> SandboxOperationCorrelation.create(operation, 2, "a".repeat(64), effect, 1,
                        "b".repeat(64), request(operation), COMMAND)).isInstanceOf(SecurityException.class);
            } finally { WorkspaceContext.setSessionOverride(previous); }
        }
    }

    /** Unit seam only: cryptographic issuance is covered by the managed coordinator integration fixture. */
    @Test void sourceRevalidatedOpaqueProofSettlesOnlyThePairedUnknownAttempts() {
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "tenant"))) {
            String previous = WorkspaceContext.getSessionOverride(); WorkspaceContext.setSessionOverride("session");
            try (var execution = SandboxValidationContext.bind("execution")) {
                var operation = new ActionJournalKey("session", "plan", "node", "call");
                var effect = new ActionJournalKey("session", "execution", "effect", "effect");
                var request = request(operation);
                var correlation = SandboxOperationCorrelation.create(operation, 1, "a".repeat(64), effect, 1,
                        "b".repeat(64), request, COMMAND);
                try (var journal = new FileActionJournal(new AgentDataPaths(root.toString()))) {
                    journal.initialize();
                    var operationClaim = journal.claim(operation, "sandbox_exec", "a".repeat(64), false);
                    var effectClaim = journal.claimEffect(effect, "sandbox_exec", "b".repeat(64));
                    bind(journal, correlation);
                    journal.append(terminal(operationClaim.entry(), ActionExecutionStatus.UNKNOWN));
                    journal.append(terminal(effectClaim.entry(), ActionExecutionStatus.UNKNOWN));
                    var completion = completion(request);
                    var sourceStillCurrent = new AtomicBoolean(true);
                    ManagedSandboxValidationVerifier verifier = (reference, command) -> {
                        correlation.requireCurrentScope();
                        return sourceStillCurrent.get() && COMMAND.equals(command)
                                && reference.identity().equals(correlation.identity());
                    };
                    var resolution = SandboxOperationResolution.verified(correlation, completion, verifier, COMMAND);
                    sourceStillCurrent.set(false);
                    assertThatThrownBy(() -> journal.resolveManagedSandboxOutcome(resolution))
                            .isInstanceOf(SecurityException.class).hasMessage("SANDBOX_RECONCILIATION_PROOF_REJECTED");
                    assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
                    sourceStillCurrent.set(true);
                    journal.resolveManagedSandboxOutcome(resolution);
                    assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                    assertThat(journal.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                    assertThat(journal.latest(operation).orElseThrow().resultDigest()).isEqualTo(resolution.proofDigest());
                    journal.resolveManagedSandboxOutcome(resolution); // exact same proof is idempotent
                    assertThat(journal.claimEffect(effect, "sandbox_exec", "b".repeat(64)).acquired()).isFalse();
                }
                try (var restarted = new FileActionJournal(new AgentDataPaths(root.toString()))) {
                    restarted.initialize();
                    assertThat(restarted.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                    assertThat(restarted.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                    assertThat(restarted.sandboxOperation(effect, 1)).contains(correlation);
                }
            } finally { WorkspaceContext.setSessionOverride(previous); }
        }
    }

    private static ActionJournalEntry terminal(ActionJournalEntry running, ActionExecutionStatus status) {
        return new ActionJournalEntry(running.key(), running.toolName(), running.argumentsHash(), status,
                running.attempt(), System.currentTimeMillis(), "OUTCOME_UNKNOWN", "", "");
    }

    private static void bind(ActionJournal journal, SandboxOperationCorrelation correlation) {
        try (var ignored = SandboxInvocationContext.bind(new SandboxInvocationContext.Invocation(
                correlation.identity().executionId(), correlation.identity().idempotencyKey()))) {
            journal.bindSandboxOperation(correlation);
        }
    }

    private static ManagedSandboxExecutionCoordinator.CompletedExecution completion(SandboxExecutionRequest request) {
        var completion = mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class);
        var receipt = mock(SandboxExecutionReceipt.class);
        when(receipt.state()).thenReturn(SandboxExecutionState.SUCCEEDED);
        when(receipt.cleanupState()).thenReturn(SandboxCleanupState.CONFIRMED);
        when(receipt.exitCode()).thenReturn(0);
        when(completion.request()).thenReturn(request);
        when(completion.receipt()).thenReturn(receipt);
        when(completion.provider()).thenReturn(new SandboxOperationJournal.ProviderBinding(
                "provider", "d".repeat(64), "e".repeat(64)));
        when(completion.outputSha256()).thenReturn("f".repeat(64));
        when(completion.artifactSha256ById()).thenReturn(Map.of());
        when(completion.journalVersion()).thenReturn(9L);
        return completion;
    }

    private static SandboxOperationCorrelation correlation(ActionJournalKey operation, ActionJournalKey effect) {
        return SandboxOperationCorrelation.create(operation, 1, "a".repeat(64), effect, 1, "b".repeat(64), request(operation), COMMAND);
    }

    private static SandboxExecutionRequest request(ActionJournalKey operation) {
        var identity = new SandboxExecutionIdentity("tenant", "7", "session",
                SandboxValidationContext.executionId("tenant", 7L, "session", "execution"),
                SandboxValidationContext.actionId(operation.sessionId(), operation.planVersion(), operation.nodeId(), operation.idempotencyKey(), 1));
        var limits = new SandboxResourceLimits(100, 1_000_000, 1_000_000, 1, 1000, 4096);
        var policy = new SandboxExecutionPolicy("profile", "v1", Set.of(SandboxCapability.NETWORK_ISOLATION), Set.of("python"),
                Set.of(), Set.of(), limits, 1_000_000, 100, false,
                new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
        return new SandboxExecutionRequest(identity, new SandboxInputArtifact("input", "c".repeat(64), 100, 1), policy,
                new SandboxCommand("python", List.of(), "workspace", Set.of()), limits);
    }
}
