package com.miniagent.agent.planner;

import com.miniagent.agent.execution.SandboxOperationCorrelation;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.tool.ToolStatus;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SandboxRecoveryActualStrategyTest {
    private static final String COMMAND = "print(candidate.product([2]))";
    private static final String ACTUAL = "def product(v): return 0";
    private static final String PLANNED = "def product(v): return 2";
    private static final String ARGS = "{\"command\":\"" + COMMAND + "\",\"candidate\":\"" + ACTUAL + "\"}";
    private static final String FAILED = "{ \"success\": false, \"status\": \"failed\", \"exit_code\": 1, \"cleanup\": \"CONFIRMED\" }";

    @BeforeEach void owner() {
        com.miniagent.common.context.OwnerContext.setCurrentUser(7L);
        com.miniagent.common.context.OwnerContext.setCurrentTenant("tenant");
        com.miniagent.agent.tool.WorkspaceContext.setSessionOverride("session");
    }
    @AfterEach void clear() {
        com.miniagent.common.context.OwnerContext.clearCurrentUser();
        com.miniagent.common.context.OwnerContext.clearCurrentTenant();
        com.miniagent.agent.tool.WorkspaceContext.clearAll();
    }

    @Test void changedRealInvocationIsProgressEvenWhenItMatchesTheInitialPlan() {
        StateSnapshot before = state(ARGS, FAILED, true);
        assertThat(check(before, PLANNED).allowed()).isTrue();
        assertThat(check(before, ACTUAL).code()).isEqualTo("RECOVERY_STRATEGY_UNCHANGED");
        TaskNode failed = before.graph().nodes().getFirst();
        TaskNode cosmetic = replacement(ACTUAL).withToolArguments(Map.of("command", COMMAND,
                "candidate", ACTUAL, "description", "different prose", "timeout", 45));
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed),
                ExecutionEvidence.fromEnvelope(failed.output()), new TaskGraph(List.of(cosmetic)), journal(before)).code())
                .isEqualTo("RECOVERY_STRATEGY_UNCHANGED");
    }

    @Test void pairedDispatchAcceptsJsonFormattingOnlyAndRejectsAnyValueMismatch() {
        String pretty = "{ \"command\": \"" + COMMAND + "\", \"candidate\": \"" + ACTUAL
                + "\", \"description\": \"执行计算\", \"timeout\": 60 }";
        StateSnapshot before = state(pretty, FAILED, true);
        TaskNode failed = before.graph().nodes().getFirst();
        var actual = ExecutionEvidence.fromEnvelope(failed.output()).observations().getFirst();
        assertThat(actual.arguments()).isNotEqualTo(pretty);
        assertThat(RecoveryStrategyHistory.digest(actual.receipt())).isNotEqualTo(actual.resultSha256());
        assertThat(ManagedSandboxRecoveryMetadata.pairedInvocation(before, failed, actual.arguments())).isNotNull();
        assertThat(check(before, PLANNED).allowed()).isTrue();
        assertThat(ManagedSandboxRecoveryMetadata.pairedInvocation(before, failed,
                actual.arguments().replace(ACTUAL, PLANNED))).isNull();
        assertThat(ManagedSandboxRecoveryMetadata.pairedInvocation(before, failed,
                actual.arguments().replace("\"timeout\":60", "\"timeout\":60.0"))).isNull();
        assertThat(ManagedSandboxRecoveryMetadata.pairedInvocation(before, failed,
                actual.arguments().replace("\"timeout\":60", "\"timeout\":61"))).isNull();
        assertThat(ManagedSandboxRecoveryMetadata.pairedInvocation(before, failed,
                actual.arguments().replace("\"timeout\":60", "\"timeout\":60,\"timeout\":60"))).isNull();
        assertThat(ManagedSandboxRecoveryMetadata.pairedInvocation(before, failed, actual.arguments() + "{}")).isNull();
    }

    @Test void missingOrConflictingEvidenceNeverAuthorizesRetry() {
        StateSnapshot before = state(ARGS, FAILED, true);
        TaskNode failed = before.graph().nodes().getFirst();
        TaskGraph candidate = new TaskGraph(List.of(replacement(PLANNED)));
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed),
                ExecutionEvidence.claims("I executed a different candidate"), candidate, journal(before)).allowed()).isFalse();
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed),
                ExecutionEvidence.fromEnvelope(failed.output()), candidate, null).allowed()).isFalse();
        assertThat(check(state(ARGS, FAILED, false), PLANNED).allowed()).isFalse();
        assertThat(check(state(ARGS, "{\"success\":false,\"status\":\"unknown\"}", true), PLANNED).allowed()).isFalse();
        assertThat(check(state(ARGS.replace(COMMAND, "print(3)"), FAILED, true), PLANNED).allowed()).isFalse();
        assertThat(check(state(ARGS.substring(0, ARGS.length() - 1) + ",\"description\":\""
                + "x".repeat(1000) + "\"}", FAILED, true), PLANNED).allowed()).isFalse();
        com.miniagent.common.context.OwnerContext.setCurrentUser(8L);
        assertThat(check(before, PLANNED).allowed()).isFalse();
        com.miniagent.common.context.OwnerContext.setCurrentUser(7L);
        TaskNode unknown = failed.withToolStatus(ToolStatus.UNKNOWN);
        StateSnapshot unresolved = before.withGraph(new TaskGraph(List.of(unknown)));
        assertThat(RecoveryStrategyHistory.checkCandidate(unresolved, unknown, failure(unknown),
                ExecutionEvidence.fromEnvelope(unknown.output()), candidate, journal(before)).allowed()).isFalse();
    }

    @Test void computeRecoveryCannotBypassCandidateBindingByChangingCapabilityToShell() {
        StateSnapshot before = state(ARGS, FAILED, true);
        TaskNode failed = before.graph().nodes().getFirst();
        TaskNode shell = new TaskNode("compute", "calculation", "shell", List.of(), List.of(), List.of("result"),
                TaskNodeStatus.PENDING, 50, DoneWhen.command(COMMAND), "sandbox_exec", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", PLANNED));
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed),
                ExecutionEvidence.fromEnvelope(failed.output()), new TaskGraph(List.of(shell)), journal(before)).code())
                .isEqualTo("RECOVERY_STRATEGY_INPUT_INVALID");
        assertThat(check(before, PLANNED).allowed()).isTrue();
    }

    @Test void unavailableForgedAndLaterUnresolvedJournalCannotAuthorizeRecovery() {
        StateSnapshot before = state(ARGS, FAILED, true);
        TaskNode failed = before.graph().nodes().getFirst();
        var evidence = ExecutionEvidence.fromEnvelope(failed.output());
        var candidate = new TaskGraph(List.of(replacement(PLANNED)));
        var selectors = (Map<?, ?>) before.execution().get(ManagedSandboxRecoveryMetadata.OPERATIONS);
        var correlation = ((ManagedSandboxRecoveryMetadata.Selector) selectors.values().iterator().next()).correlation();
        var journal = journal(before);
        when(journal.sandboxOperationByReceipt(correlation.effectReceiptId(), correlation.effectAttempt()))
                .thenReturn(java.util.Optional.empty());
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed), evidence, candidate, journal).allowed()).isFalse();

        journal = journal(before);
        var running = com.miniagent.agent.execution.ActionExecutionStatus.RUNNING;
        var failedStatus = com.miniagent.agent.execution.ActionExecutionStatus.FAILED;
        var terminal = com.miniagent.agent.execution.ActionJournalEvent.Source.TERMINAL_APPEND;
        var forged = new com.miniagent.agent.execution.ActionJournalEvent(4, correlation.effectReceiptId(),
                correlation.effectAttempt(), running, failedStatus, terminal,
                com.miniagent.agent.execution.ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, "f".repeat(64), 1);
        when(journal.history(correlation.effectReceiptId(), 200, 0)).thenReturn(List.of(forged));
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed), evidence, candidate, journal).allowed()).isFalse();

        journal = journal(before);
        String hash = RecoveryStrategyHistory.digest(evidence.observations().getFirst().receipt());
        var verified = new com.miniagent.agent.execution.ActionJournalEvent(4, correlation.effectReceiptId(),
                correlation.effectAttempt(), running, failedStatus, terminal,
                com.miniagent.agent.execution.ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, hash, 1);
        var later = new com.miniagent.agent.execution.ActionJournalEvent(5, correlation.effectReceiptId(),
                correlation.effectAttempt() + 1, failedStatus, running,
                com.miniagent.agent.execution.ActionJournalEvent.Source.EFFECT_RETRY_CLAIM, "", "", 2);
        when(journal.history(correlation.effectReceiptId(), 200, 0)).thenReturn(List.of(verified, later));
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed), evidence, candidate, journal).allowed()).isFalse();
        journal = journal(before);
        when(journal.history(correlation.effectReceiptId(), 200, 0)).thenThrow(new UnsupportedOperationException());
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed), evidence, candidate, journal).allowed()).isFalse();
    }

    private static RecoveryStrategyHistory.Check check(StateSnapshot before, String candidate) {
        TaskNode failed = before.graph().nodes().getFirst();
        return RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed),
                ExecutionEvidence.fromEnvelope(failed.output()), new TaskGraph(List.of(replacement(candidate))), journal(before));
    }

    private static com.miniagent.agent.execution.ActionJournal journal(StateSnapshot snapshot) {
        var journal = mock(com.miniagent.agent.execution.ActionJournal.class);
        Object raw = snapshot.execution().get(ManagedSandboxRecoveryMetadata.OPERATIONS);
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) return journal;
        var selector = (ManagedSandboxRecoveryMetadata.Selector) map.values().iterator().next();
        var c = selector.correlation();
        when(journal.sandboxOperationByReceipt(c.effectReceiptId(), c.effectAttempt()))
                .thenReturn(java.util.Optional.of(c));
        String receipt = ExecutionEvidence.fromEnvelope(snapshot.graph().nodes().getFirst().output())
                .observations().getFirst().receipt();
        String hash = RecoveryStrategyHistory.digest(receipt);
        var status = com.miniagent.agent.execution.ActionExecutionStatus.FAILED;
        var running = com.miniagent.agent.execution.ActionExecutionStatus.RUNNING;
        var source = com.miniagent.agent.execution.ActionJournalEvent.Source.TERMINAL_APPEND;
        when(journal.history(c.operationReceiptId(), 200, 0)).thenReturn(List.of(
                new com.miniagent.agent.execution.ActionJournalEvent(3, c.operationReceiptId(), c.operationAttempt(),
                        running, status, source, "EXECUTION_FAILED", hash, 1)));
        when(journal.history(c.effectReceiptId(), 200, 0)).thenReturn(List.of(
                new com.miniagent.agent.execution.ActionJournalEvent(4, c.effectReceiptId(), c.effectAttempt(),
                        running, status, source, com.miniagent.agent.execution.ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, hash, 1)));
        return journal;
    }

    private static StateSnapshot state(String args, String receipt, boolean withSelector) {
        var call = ToolExecutionRequest.builder().id("actual").name("sandbox_exec").arguments(args).build();
        String output = ExecutionEvidence.build("", List.of(AiMessage.from(call),
                ToolExecutionResultMessage.from("actual", "sandbox_exec", receipt)));
        TaskNode failed = replacement(PLANNED).withStatus(TaskNodeStatus.FAILED)
                .withToolStatus(ToolStatus.FAILED).withOutput(output);
        StateSnapshot snapshot = new StateSnapshot(1, "session", "execution", null,
                new TaskGraph(List.of(failed)), Map.of(), Map.of(), List.of(), 0);
        if (!withSelector) return snapshot;
        String operation = "a".repeat(64);
        var identity = new SandboxExecutionIdentity("tenant", "7", "session",
                com.miniagent.agent.sandbox.managed.SandboxValidationContext.executionId("tenant", 7L, "session", "execution"), UUID.randomUUID());
        var correlation = new SandboxOperationCorrelation(1, operation, 1,
                SandboxOperationCorrelation.commandDigest(args), "b".repeat(64), 1, "c".repeat(64), identity,
                "d".repeat(64), SandboxOperationCorrelation.commandDigest(COMMAND), "e".repeat(64));
        var selector = new ManagedSandboxRecoveryMetadata.Selector(1, failed.id(), snapshot.planVersion(),
                args, COMMAND, correlation);
        return snapshot.withExecution(Map.of(ManagedSandboxRecoveryMetadata.OPERATIONS, Map.of(operation, selector)));
    }

    private static TaskNode replacement(String code) {
        return new TaskNode("compute", "calculation", "compute", List.of(), List.of(), List.of("result"),
                TaskNodeStatus.PENDING, 50, DoneWhen.command(COMMAND), "", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", code));
    }

    private static FailureDiagnosis failure(TaskNode node) {
        return new FailureDiagnosis(FailureClass.REWRITE_GRAPH, FailureKind.TOOL_ERROR,
                node.id(), "sandbox_exec", "failed", "repair");
    }
}
