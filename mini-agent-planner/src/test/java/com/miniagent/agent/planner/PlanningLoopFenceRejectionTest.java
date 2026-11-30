package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.execution.ToolInvocation;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlanningLoopFenceRejectionTest {
    @TempDir Path workspace;

    @Test void boundAndAgentLoopFenceRejectionsStopWithoutRecovery() {
        assertStopped(false, false);
        assertStopped(true, false);
    }

    @Test void priorUnknownOutcomeStillQuarantinesNodeDespiteFenceRejection() {
        assertStopped(false, true);
    }

    private void assertStopped(boolean bound, boolean priorUnknown) {
        String suffix = bound + "-" + priorUnknown;
        String session = "fence-session-" + suffix;
        String execution = "fence-execution-" + suffix;
        PlannerProperties properties = new PlannerProperties();
        PlannerStateStore store = new PlannerStateStore();
        Goal goal = new Goal("fence-goal", "读取当前资料", "", "qa", Map.of(), List.of(), List.of());
        TaskNode node = new TaskNode("inspect", "当前资料", "file_read", List.of(), List.of(), List.of("facts"),
                TaskNodeStatus.PENDING, 50, DoneWhen.note(), "", "", 0, "");
        if (bound) node = node.withToolArguments(Map.of("path", "source.txt"));
        store.init(session, execution, goal, new TaskGraph(List.of(node)), TaskIntent.fromGoal(goal));

        ToolResult rejected = ToolResult.failure(ToolErrorCode.CONFLICT, "执行授权已撤销，本次动作未派发", false);
        NodeExecutor executor = mock(NodeExecutor.class);
        if (bound) {
            when(executor.executeBoundInvocation(anyString(), anyString()))
                    .thenReturn(ToolInvocation.fenceRejected("read_file", rejected));
        } else {
            when(executor.execute(any(ChatModel.class), anyString(), anyString(), any(), anyList(), anyInt(),
                    any(TaskPlan.class), any())).thenReturn(new AgentLoop.LoopOutcome(rejected.message(),
                    AgentLoop.FENCE_REJECTED, List.of(), List.of("read_file"), ToolErrorCode.CONFLICT, rejected,
                    ExecutionControl.StopReason.NONE, priorUnknown));
        }
        GoalCompiler compiler = mock(GoalCompiler.class);
        ChatModel chat = mock(ChatModel.class);
        ToolRouter router = mock(ToolRouter.class);
        when(router.allowedFor(any(ActionProposal.class), any(TaskGraph.class), anyBoolean()))
                .thenReturn(List.of("read_file"));
        CapabilityRegistry capabilities = new CapabilityRegistry(new ToolRegistry());
        PlannerMetrics metrics = new PlannerMetrics();
        PlanningLoop planner = new PlanningLoop(properties, compiler, new PlanValidator(properties), store,
                new GraphScheduler(properties), router, new StepEvaluator(properties, metrics, null),
                new RecoveryEngine(store, capabilities, properties),
                new TodoStateProjector(new TaskTodoStore(workspace.resolve(suffix).toString())), executor,
                metrics, (sid, fence) -> true, new ToolSuccessStats());

        PlanningLoop.RunOutcome outcome = planner.runWithOutcome(chat, "", goal.objective(), null, List.of(),
                TaskPlan.of(goal.objective()), session, "fence", execution, null,
                PlanningRoute.resume("test", "RESUME_EXISTING"));

        assertThat(outcome.outcome()).isEqualTo(PlanningLoop.Outcome.FAILED);
        assertThat(outcome.reason()).isEqualTo(AgentLoop.FENCE_REJECTED);
        StateSnapshot stopped = store.get(session).orElseThrow();
        assertThat(stopped.graph().byId("inspect").status()).isEqualTo(priorUnknown
                ? TaskNodeStatus.OUTCOME_UNKNOWN : TaskNodeStatus.PENDING);
        assertThat(stopped.execution()).doesNotContainKey(RecoveryRequirement.KEY);
        assertThat(store.events(session)).noneMatch(event -> event.type() == DomainEventType.RECOVERY_APPLIED);
        verifyNoInteractions(chat, compiler);
        if (bound) {
            verify(executor).executeBoundInvocation(eq("read_file"), anyString());
            verify(executor, never()).execute(any(), anyString(), anyString(), any(), anyList(), anyInt(), any(), any());
        } else {
            verify(executor).execute(eq(chat), anyString(), anyString(), any(), anyList(), anyInt(), any(), any());
            verify(executor, never()).executeBoundInvocation(anyString(), anyString());
        }
    }
}
