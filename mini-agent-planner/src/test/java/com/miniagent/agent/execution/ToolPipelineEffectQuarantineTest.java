package com.miniagent.agent.execution;

import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.common.io.AgentDataPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ToolPipelineEffectQuarantineTest {
    private static final String SESSION = "effect-quarantine-session";
    private static final String COMMAND = "python -c pass";

    @Test
    void logicalShellEffectSurvivesCallIdsPlanVersionsAndControlParameterChanges() {
        String firstArgs = "{\"command\":\"" + COMMAND + "\",\"timeout\":30,\"description\":\"first approval text\"}";
        String retryArgs = "{\"description\":\"revised approval text\",\"timeout\":300,\"command\":\"" + COMMAND + "\"}";
        String firstHash = ToolPipeline.effectArgumentsHash("exec_command", firstArgs);
        assertThat(ToolPipeline.effectArgumentsHash("exec_command", retryArgs)).isEqualTo(firstHash);
        assertThat(ToolPipeline.effectArgumentsHash("exec_command", "{\"command\":\"python -c other\"}"))
                .isNotEqualTo(firstHash);

        ExecutionTurnContext.Scope firstScope = scope(1, "first-action-binding");
        ActionJournalKey first = ToolPipeline.effectKey(SESSION, firstScope, "exec_command", firstHash);
        ExecutionTurnContext.Scope revisedScope = scope(9, "replanned-action-binding");
        ActionJournalKey revised = ToolPipeline.effectKey(SESSION, revisedScope, "exec_command",
                ToolPipeline.effectArgumentsHash("exec_command", retryArgs));
        assertThat(revised).isEqualTo(first);

        ActionJournalKey acrossDirectTurns = ToolPipeline.effectKey(SESSION, null, "exec_command", firstHash);
        assertThat(ToolPipeline.effectKey(SESSION, null, "exec_command",
                ToolPipeline.effectArgumentsHash("exec_command", retryArgs))).isEqualTo(acrossDirectTurns);
        ExecutionTurnContext.clear();
    }

    @Test
    void uncertainTimeoutsAndCancellationsCannotBeReplayedButVerifiedSandboxTimeoutCan() {
        assertThat(ToolPipeline.effectTerminalStatus("exec_command", ToolStatus.TIMEOUT, true, false))
                .isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThat(ToolPipeline.effectTerminalStatus("exec_command", ToolStatus.CANCELLED, true, false))
                .isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThat(ToolPipeline.effectTerminalStatus("exec_command", ToolStatus.TIMEOUT, false, false))
                .isEqualTo(ActionExecutionStatus.FAILED);
        assertThat(ToolPipeline.effectTerminalStatus("exec_command", ToolStatus.FAILED, true, false))
                .isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThat(ToolPipeline.effectTerminalStatus("exec_command", ToolStatus.FAILED, false, false))
                .isEqualTo(ActionExecutionStatus.FAILED);
        assertThat(ToolPipeline.effectTerminalStatus("sandbox_exec", ToolStatus.TIMEOUT, true, false))
                .isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThat(ToolPipeline.effectTerminalStatus("sandbox_exec", ToolStatus.TIMEOUT, true, true))
                .isEqualTo(ActionExecutionStatus.FAILED);
        assertThat(ToolPipeline.effectTerminalStatus("sandbox_exec", ToolStatus.FAILED, true, true))
                .isEqualTo(ActionExecutionStatus.FAILED);
        assertThat(ToolPipeline.effectTerminalStatus("sandbox_exec", ToolStatus.FAILED, true, false))
                .isEqualTo(ActionExecutionStatus.UNKNOWN);
    }

    @Test
    void effectJournalAllowsOnlyConfirmedOrExplicitlySafeRetryStates(@TempDir Path data) throws Exception {
        try (FileActionJournal journal = new FileActionJournal(new AgentDataPaths(data.toString()))) {
            journal.initialize();
            assertCannotRetry(journal, "timeout", ActionExecutionStatus.TIMEOUT);
            assertCannotRetry(journal, "cancelled", ActionExecutionStatus.CANCELLED);
            assertCannotRetry(journal, "unknown", ActionExecutionStatus.UNKNOWN);
            assertCannotRetry(journal, "host-command-failed", ActionExecutionStatus.FAILED);
            assertCannotRetry(journal, "success", ActionExecutionStatus.SUCCEEDED);
            assertCanRetry(journal, "sandbox-failure-after-cleanup", ActionExecutionStatus.FAILED,
                    ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, "sandbox_exec");
            assertCanRetry(journal, "sandbox-success-after-cleanup", ActionExecutionStatus.SUCCEEDED,
                    ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, "sandbox_exec");
            assertCannotRetry(journal, "unverified-sandbox-success", ActionExecutionStatus.SUCCEEDED,
                    "", "sandbox_exec");
            assertCanRetry(journal, "not-dispatched", ActionExecutionStatus.FAILED,
                    ActionJournal.EFFECT_RETRY_NO_DISPATCH, "exec_command");
        }
    }

    private static void assertCannotRetry(FileActionJournal journal, String id, ActionExecutionStatus terminal) {
        assertCannotRetry(journal, id, terminal, "", "exec_command");
    }

    private static void assertCannotRetry(FileActionJournal journal, String id, ActionExecutionStatus terminal,
                                         String retryEvidence, String toolName) {
        ActionJournalKey key = key(id);
        String hash = "same-effect";
        ActionJournal.Claim first = journal.claimEffect(key, toolName, hash);
        assertThat(first.acquired()).isTrue();
        journal.append(terminal(key, hash, terminal, first.entry().attempt(), retryEvidence, toolName));
        assertThat(journal.claimEffect(key, toolName, hash).acquired()).isFalse();
    }

    private static void assertCanRetry(FileActionJournal journal, String id, ActionExecutionStatus terminal,
                                       String retryEvidence, String toolName) {
        ActionJournalKey key = key(id);
        String hash = "same-effect";
        ActionJournal.Claim first = journal.claimEffect(key, toolName, hash);
        assertThat(first.acquired()).isTrue();
        journal.append(terminal(key, hash, terminal, first.entry().attempt(), retryEvidence, toolName));
        assertThat(journal.claimEffect(key, toolName, hash).acquired()).isTrue();
    }

    private static ActionJournalEntry terminal(ActionJournalKey key, String hash,
                                               ActionExecutionStatus status, int attempt,
                                               String errorCode, String toolName) {
        return new ActionJournalEntry(key, toolName, hash, status, attempt, System.currentTimeMillis(), errorCode, "", "");
    }

    private static ActionJournalKey key(String id) {
        return new ActionJournalKey(SESSION, "effect-v2-test", "effect-" + id, id);
    }

    private static ExecutionTurnContext.Scope scope(long planVersion, String bindingId) {
        return ExecutionTurnContext.open(SESSION, "same-logical-execution", planVersion,
                List.of(new ExecutionTurnContext.ActionBinding(bindingId, bindingId, "exec_command", bindingId)),
                () -> true);
    }
}
