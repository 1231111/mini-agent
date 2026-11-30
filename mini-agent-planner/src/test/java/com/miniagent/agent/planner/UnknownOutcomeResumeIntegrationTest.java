package com.miniagent.agent.planner;

import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolStatus;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** Uses the actual reconciliation and resume paths with the durable-state contract. */
class UnknownOutcomeResumeIntegrationTest {
    private static final String SESSION = "outcome-review";
    private static final String EXECUTION = "execution";

    @Test void neitherHumanDecisionCanUnlockAnUnfencedUnknownAction() {
        for (UnknownOutcomeReconciler.Decision decision : UnknownOutcomeReconciler.Decision.values()) {
            PlannerStateStore store = new PlannerStateStore();
            Goal goal = goal();
            TaskNode unknown = node(TaskNodeStatus.OUTCOME_UNKNOWN).withToolStatus(ToolStatus.UNKNOWN);
            StateSnapshot before = store.init(SESSION, EXECUTION, goal, new TaskGraph(List.of(unknown)));
            StepEvaluator evaluator = mock(StepEvaluator.class);
            TodoStateProjector projector = mock(TodoStateProjector.class);
            UnknownOutcomeReconciler reconciler = new UnknownOutcomeReconciler(store, evaluator, projector);
            AtomicInteger beforeCommit = new AtomicInteger();
            var request = new UnknownOutcomeReconciler.Request(EXECUTION, before.version(), before.planVersion(),
                    unknown.id(), decision, "人工确认观察到的状态", true);
            assertThatThrownBy(() -> reconciler.reconcile(SESSION, 7L, request, beforeCommit::incrementAndGet))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("无法证明原执行已停止");
            assertThat(beforeCommit).hasValue(0);
            assertThat(store.get(SESSION).orElseThrow()).isEqualTo(before);
            verifyNoInteractions(evaluator, projector);

            NodeExecutor executor = mock(NodeExecutor.class);
            PlanningLoop loop = loop(store, executor, projector, evaluator);
            for (PlanningRoute route : List.of(PlanningRoute.resume("test", "resume"),
                    PlanningRoute.direct("test", "same-task"))) {
                var outcome = loop.runWithOutcome(mock(ChatModel.class), "", "继续", null, List.of(),
                        TaskPlan.of(goal.objective()), SESSION, "fence", EXECUTION, null, route);
                assertThat(outcome.reason()).isEqualTo("OUTCOME_UNKNOWN");
                assertThat(outcome.outcome()).isEqualTo(PlanningLoop.Outcome.FAILED);
                assertThat(store.get(SESSION).orElseThrow().graph().byId(unknown.id()).status())
                        .isEqualTo(TaskNodeStatus.OUTCOME_UNKNOWN);
            }
            verifyNoInteractions(executor);
        }
    }

    @Test void legacyReviewCannotResumeOrCertifyOldSuccess() {
        for (TaskNodeStatus status : List.of(TaskNodeStatus.PENDING, TaskNodeStatus.SUCCESS)) {
            PlannerStateStore store = new PlannerStateStore();
            Goal goal = goal();
            TaskNode old = node(status).withToolStatus(status == TaskNodeStatus.SUCCESS ? ToolStatus.SUCCESS : null);
            StateSnapshot initial = store.init(SESSION, EXECUTION, goal, new TaskGraph(List.of(old)));
            Map<String, Object> execution = new java.util.LinkedHashMap<>(initial.execution());
            execution.put("outcomeReconciliations", List.of(Map.of("nodeId", old.id(),
                    "decision", status == TaskNodeStatus.SUCCESS ? "CONFIRMED_APPLIED" : "CONFIRMED_NOT_APPLIED",
                    "mode", "HUMAN_REVIEW")));
            StateSnapshot reviewed = store.commit(SESSION, initial.version(), initial.withExecution(execution));
            NodeExecutor executor = mock(NodeExecutor.class);
            StepEvaluator evaluator = mock(StepEvaluator.class);
            TodoStateProjector projector = mock(TodoStateProjector.class);
            PlanningLoop loop = loop(store, executor, projector, evaluator);
            for (PlanningRoute route : List.of(PlanningRoute.resume("test", "resume"),
                    PlanningRoute.direct("test", "same-task"))) {
                var outcome = loop.runWithOutcome(mock(ChatModel.class), "", "继续", null, List.of(),
                        TaskPlan.of(goal.objective()), SESSION, "fence", EXECUTION, null, route);
                assertThat(outcome.reason()).isEqualTo("OUTCOME_UNKNOWN");
                assertThat(outcome.outcome()).isEqualTo(PlanningLoop.Outcome.FAILED);
                assertThat(store.get(SESSION).orElseThrow()).isEqualTo(reviewed);
            }
            verifyNoInteractions(executor, evaluator, projector);
        }
    }

    private static PlanningLoop loop(PlannerStateStore store, NodeExecutor executor,
                                     TodoStateProjector projector, StepEvaluator evaluator) {
        PlannerProperties properties = new PlannerProperties();
        return new PlanningLoop(properties, mock(GoalCompiler.class), new PlanValidator(properties), store,
                new GraphScheduler(properties), mock(ToolRouter.class), evaluator,
                new RecoveryEngine(store, new CapabilityRegistry(new ToolRegistry()), properties),
                projector, executor, new PlannerMetrics(), mock(SessionLock.class), mock(ToolSuccessStats.class));
    }

    private static Goal goal() {
        return new Goal("goal", "确认任务输出", "", "research", Map.of(), List.of(), List.of());
    }

    private static TaskNode node(TaskNodeStatus status) {
        return new TaskNode("node", "确认外部状态", "research", List.of(), List.of(), List.of(),
                status, 90, DoneWhen.note(), "", "", 0, "");
    }
}
