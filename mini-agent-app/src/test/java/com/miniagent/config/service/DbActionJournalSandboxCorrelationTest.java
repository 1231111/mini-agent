package com.miniagent.config.service;

import com.miniagent.agent.execution.*;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.managed.SandboxInvocationContext;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.migration.*;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DbActionJournalSandboxCorrelationTest {
    @TempDir Path root;

    @Test void persistsExactOriginalAttemptAndRejectsChangedBindingAndCrossOwnerLookup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:sandbox_correlation_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V28__DurableActionClaims().migrate(context);
            new V31__ActionReceiptSessionScopeHash().migrate(context);
            new V51__ActionReceiptEventHistory().migrate(context);
            new V52__ActionEffectObservationEvidence().migrate(context);
            new V44__DurableGoalContinuation().migrate(context);
            new V57__GoalDispatchAdmissions().migrate(context);
            new V58__FileTargetClaims().migrate(context);
            new V61__SandboxActionCorrelations().migrate(context);
        }
        var jdbc = new JdbcTemplate(source);
        var journal = new DbActionJournal(source, new DataSourceTransactionManager(source), new AgentDataPaths(root.toString()));
        journal.initialize();
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "tenant"))) {
            String previous = WorkspaceContext.getSessionOverride(); WorkspaceContext.setSessionOverride("session");
            try (var execution = SandboxValidationContext.bind("execution")) {
                var operation = new ActionJournalKey("session", "plan", "node", "call");
                var effect = new ActionJournalKey("session", "execution", "effect", "effect");
                journal.claim(operation, "sandbox_exec", "a".repeat(64), false);
                journal.claimEffect(effect, "sandbox_exec", "b".repeat(64));
                var correlation = SandboxOperationCorrelation.create(operation, 1, "a".repeat(64), effect, 1,
                        "b".repeat(64), request(operation), "print(1)");
                bind(journal, correlation); bind(journal, correlation);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_action_correlation", Integer.class)).isOne();
                assertThat(journal.sandboxOperation(effect, 1)).contains(correlation);
                assertThat(journal.sandboxOperation(effect, 2)).isEmpty();
                var changed = new SandboxOperationCorrelation(1, correlation.operationReceiptId(), 1,
                        correlation.operationArgumentsHash(), correlation.effectReceiptId(), 1, correlation.effectArgumentsHash(),
                        correlation.identity(), "d".repeat(64), correlation.commandSha256(), correlation.planNodeDigest());
                assertThatThrownBy(() -> bind(journal, changed)).isInstanceOf(IllegalStateException.class)
                        .hasMessage("SANDBOX_CORRELATION_CONFLICT");
                try (var otherOwner = OwnerContext.bind(new OwnerContext(8L, "tenant"))) {
                    assertThatThrownBy(() -> journal.sandboxOperation(effect, 1)).isInstanceOf(SecurityException.class);
                }
                var restarted = new DbActionJournal(source, new DataSourceTransactionManager(source), new AgentDataPaths(root.toString()));
                restarted.initialize();
                assertThat(restarted.sandboxOperation(effect, 1)).contains(correlation);
                assertThat(restarted.claimEffect(effect, "sandbox_exec", "b".repeat(64)).acquired()).isFalse();
            } finally { WorkspaceContext.setSessionOverride(previous); }
        }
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

    private static void bind(ActionJournal journal, SandboxOperationCorrelation correlation) {
        try (var ignored = SandboxInvocationContext.bind(new SandboxInvocationContext.Invocation(
                correlation.identity().executionId(), correlation.identity().idempotencyKey()))) {
            journal.bindSandboxOperation(correlation);
        }
    }

    /** Storage transaction seam: mocked opaque authority is not a cryptographic acceptance fixture. */
    @Test void pairedUnknownSettlementAndEventsCommitTogetherOrRollBackTogether() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:sandbox_settle_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V28__DurableActionClaims().migrate(context);
            new V31__ActionReceiptSessionScopeHash().migrate(context);
            new V51__ActionReceiptEventHistory().migrate(context);
            new V52__ActionEffectObservationEvidence().migrate(context);
            new V44__DurableGoalContinuation().migrate(context);
            new V57__GoalDispatchAdmissions().migrate(context);
            new V58__FileTargetClaims().migrate(context);
            new V61__SandboxActionCorrelations().migrate(context);
        }
        var jdbc = new JdbcTemplate(source);
        var journal = new DbActionJournal(source, new DataSourceTransactionManager(source), new AgentDataPaths(root.toString()));
        journal.initialize();
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "tenant"))) {
            String previous = WorkspaceContext.getSessionOverride(); WorkspaceContext.setSessionOverride("session");
            try (var execution = SandboxValidationContext.bind("execution")) {
                var operation = new ActionJournalKey("session", "plan", "node", "call");
                var effect = new ActionJournalKey("session", "execution", "effect", "effect");
                var op = journal.claim(operation, "sandbox_exec", "a".repeat(64), false).entry();
                var eff = journal.claimEffect(effect, "sandbox_exec", "b".repeat(64)).entry();
                var correlation = SandboxOperationCorrelation.create(operation, 1, "a".repeat(64), effect, 1,
                        "b".repeat(64), request(operation), "print(1)");
                bind(journal, correlation);
                journal.append(unknown(op)); journal.append(unknown(eff));
                SandboxOperationResolution resolution = mock(SandboxOperationResolution.class);
                when(resolution.correlation()).thenReturn(correlation);
                when(resolution.status()).thenReturn(ActionExecutionStatus.SUCCEEDED);
                when(resolution.proofDigest()).thenReturn("d".repeat(64));
                jdbc.execute("ALTER TABLE agent_action_receipt_event ADD CONSTRAINT ck_reject_managed"
                        + " CHECK (event_source <> 'MANAGED_SANDBOX_RECONCILE')");
                assertThatThrownBy(() -> journal.resolveManagedSandboxOutcome(resolution)).isInstanceOf(RuntimeException.class);
                assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
                assertThat(journal.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
                assertThat(jdbc.queryForObject("SELECT resolution_status FROM agent_sandbox_action_correlation", String.class)).isNull();
                jdbc.execute("ALTER TABLE agent_action_receipt_event DROP CONSTRAINT ck_reject_managed");
                journal.resolveManagedSandboxOutcome(resolution); journal.resolveManagedSandboxOutcome(resolution);
                assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                assertThat(journal.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt_event"
                        + " WHERE event_source='MANAGED_SANDBOX_RECONCILE'", Integer.class)).isEqualTo(2);
                assertThatThrownBy(() -> journal.append(new ActionJournalEntry(operation, "sandbox_exec", "a".repeat(64),
                        ActionExecutionStatus.FAILED, 1, System.currentTimeMillis(), "", "", "")))
                        .isInstanceOf(IllegalStateException.class);
            } finally { WorkspaceContext.setSessionOverride(previous); }
        }
    }

    private static ActionJournalEntry unknown(ActionJournalEntry entry) {
        return new ActionJournalEntry(entry.key(), entry.toolName(), entry.argumentsHash(), ActionExecutionStatus.UNKNOWN,
                entry.attempt(), System.currentTimeMillis(), "OUTCOME_UNKNOWN", "", "");
    }
}
