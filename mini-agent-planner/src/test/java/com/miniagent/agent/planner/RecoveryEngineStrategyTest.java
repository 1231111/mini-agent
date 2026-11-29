package com.miniagent.agent.planner;

import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RecoveryEngineStrategyTest {
    @Test void confirmedOfflineTestFailuresRequireASourceStrategyRewriteImmediately() {
        RecoveryEngine engine = engine(new PlannerStateStore());
        TaskNode test = new TaskNode("test", "verify solution", "shell", List.of(), List.of(), List.of("test-results"),
                TaskNodeStatus.FAILED, 50, DoneWhen.command("python -m unittest"), "sandbox_exec", "", 0, "");
        for (ToolErrorCode code : List.of(ToolErrorCode.EXECUTION_FAILED, ToolErrorCode.CONFLICT)) {
            assertThat(engine.diagnose(test, "sandbox_exec", "tests failed", code).failureClass())
                    .isEqualTo(FailureClass.REWRITE_GRAPH);
        }
        assertThat(engine.diagnose(test, "sandbox_exec", "deadline exceeded", ToolErrorCode.TIMEOUT).failureClass())
                .isEqualTo(FailureClass.LOCAL_REPAIR);
        assertThat(engine.diagnose(test, "exec_command", "failed", ToolErrorCode.EXECUTION_FAILED).failureClass())
                .isEqualTo(FailureClass.LOCAL_REPAIR);
    }

    @Test void graphRewriteAndGoalRevisionRequireAnActualValidatedReplacement() {
        for (FailureClass kind : List.of(FailureClass.REWRITE_GRAPH, FailureClass.REVISE_GOAL)) {
            PlannerStateStore store = new PlannerStateStore(); StateSnapshot before = state(store, TaskNodeStatus.FAILED);
            RecoveryEngine engine = engine(store);
            assertThat(engine.recover(before.sessionId(), before, failure(kind))).isEmpty();
            assertThat(store.get(before.sessionId())).contains(before);
        }
    }

    @Test void successfulAndCancelledNodesNeverReenterRuleRecovery() {
        for (TaskNodeStatus status : List.of(TaskNodeStatus.SUCCESS, TaskNodeStatus.CANCELLED)) {
            PlannerStateStore store = new PlannerStateStore(); StateSnapshot before = state(store, status);
            assertThat(engine(store).recover(before.sessionId(), before, failure(FailureClass.LOCAL_REPAIR))).isEmpty();
            assertThat(store.get(before.sessionId())).contains(before);
        }
    }

    @Test void localRepairRecordsAnAttemptButCannotResetTheSameFailureAgainWithoutProgress() {
        PlannerStateStore store = new PlannerStateStore(); StateSnapshot before = state(store, TaskNodeStatus.FAILED);
        RecoveryEngine engine = engine(store);
        StateSnapshot first = engine.recover(before.sessionId(), before, failure(FailureClass.LOCAL_REPAIR)).orElseThrow();
        assertThat(first.execution()).containsKeys(RecoveryStrategyHistory.DIAGNOSTICS_KEY,
                RecoveryStrategyHistory.ATTEMPTS_KEY);
        assertThat(first.goal()).isEqualTo(before.goal());
        assertThat(first.graph().byId("work").doneWhen()).isEqualTo(before.graph().byId("work").doneWhen());
        assertThat(engine.recover(before.sessionId(), first, failure(FailureClass.LOCAL_REPAIR))).isEmpty();
    }

    private static StateSnapshot state(PlannerStateStore store, TaskNodeStatus status) {
        Goal goal = new Goal("goal", "produce verified report", "", "research", Map.of(), List.of("original scope"),
                List.of("original acceptance"));
        TaskNode node = new TaskNode("work", "produce report", "file_read", List.of(), List.of(), List.of("report"),
                status, 50, DoneWhen.validation("frozen validation"), "", "", 0, "");
        return store.init("engine-strategy-session", "engine-strategy-execution", goal, new TaskGraph(List.of(node)),
                TaskIntent.fromGoal(goal));
    }

    private static FailureDiagnosis failure(FailureClass kind) {
        return new FailureDiagnosis(kind, FailureKind.PARAM_ERROR, "work", "read_file", "invalid bounds", "change actual bounds");
    }

    private static RecoveryEngine engine(PlannerStateStore store) {
        PlannerProperties properties = new PlannerProperties();
        properties.setMaxRecoveries(5); properties.setMaxLocalRepair(4);
        return new RecoveryEngine(store, mock(CapabilityRegistry.class), properties);
    }
}
