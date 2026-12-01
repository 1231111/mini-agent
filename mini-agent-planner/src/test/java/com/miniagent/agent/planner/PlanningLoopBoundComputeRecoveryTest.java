package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.core.LoopTurnContext;
import com.miniagent.agent.core.LoopTurnPolicy;
import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.execution.ToolInvocation;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.trace.TraceRecorder;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlanningLoopBoundComputeRecoveryTest {
    private static final String SESSION = "compute-session";
    private static final String EXECUTION = "compute-execution";
    private static final String COMMAND = "assert solve() == 42";
    private static final String CANDIDATE = "def solve():\n    return 42\n";
    @TempDir Path temp;

    @Test
    void acceptedRecoveryDispatchesFrozenBytesOnceAndRetainsTheGuard() throws Exception {
        Scenario s = new Scenario(true);
        AtomicReference<RecoveryReadbackPolicy> activePolicy = new AtomicReference<>();
        ToolResult success = ToolResult.success("ok");
        when(s.executor.executeBoundInvocation(eq("sandbox_exec"), anyString())).thenAnswer(call -> {
            String json = call.getArgument(1);
            assertThat(PlannerStateJson.MAPPER.readTree(json).path("candidate").asText()).isEqualTo(CANDIDATE);
            assertThat(PlannerStateJson.MAPPER.readTree(json).path("command").asText()).isEqualTo(COMMAND);
            assertThat(ExecutionTurnContext.current().isValid()).isTrue();
            assertThat(LoopTurnContext.current()).isInstanceOf(RecoveryReadbackPolicy.class);
            RecoveryReadbackPolicy policy = (RecoveryReadbackPolicy) LoopTurnContext.current();
            activePolicy.set(policy);
            assertThat(policy.denyToolInvocation("sandbox_exec", json)).isNull();
            String changed = PlannerStateJson.MAPPER.writeValueAsString(Map.of(
                    "command", COMMAND, "candidate", CANDIDATE.stripTrailing()));
            assertThat(policy.denyToolInvocation("sandbox_exec", changed)).isNotNull();
            assertThat(policy.denyRewrittenToolInvocation("sandbox_exec", changed)).isNotNull();
            return ToolInvocation.executed("sandbox_exec", success);
        });

        Object step = s.execute();

        assertThat((Object) ReflectionTestUtils.invokeMethod(step, "endReason")).isEqualTo(AgentLoop.STEP_SEGMENT_DONE);
        assertThat(activePolicy.get()).isNotNull();
        verify(s.executor, times(1)).executeBoundInvocation(eq("sandbox_exec"), anyString());
        verify(s.executor, never()).execute(any(), anyString(), anyString(), any(), anyList(), anyInt(), any(), any());
        verify(s.trace, times(1)).recordToolCall(eq(SESSION), eq(0), eq("sandbox_exec"), anyString());
        verify(s.trace, times(1)).recordToolResult(eq(SESSION), eq(0), eq("sandbox_exec"), eq(success), anyLong());
    }

    @Test
    void ordinaryComputeStillUsesModelDispatch() {
        Scenario s = new Scenario(false);
        when(s.executor.execute(any(), anyString(), anyString(), any(), anyList(), anyInt(), any(), any()))
                .thenReturn(new AgentLoop.LoopOutcome("ok", AgentLoop.STEP_SEGMENT_DONE,
                        List.of(), List.of(), null, null, ExecutionControl.StopReason.NONE, false));
        s.execute();
        verify(s.executor).execute(any(), anyString(), anyString(), any(), anyList(), anyInt(), any(), any());
        verify(s.executor, never()).executeBoundInvocation(anyString(), anyString());
    }

    @Test
    void explicitlyFrozenInitialInputDispatchesDirectlyWithoutModel() throws Exception {
        Scenario s = new Scenario(false, true, false);
        when(s.executor.executeBoundInvocation(eq("sandbox_exec"), anyString())).thenAnswer(call -> {
            assertThat(PlannerStateJson.MAPPER.readTree((String) call.getArgument(1)).path("candidate").asText())
                    .isEqualTo(CANDIDATE);
            return ToolInvocation.executed("sandbox_exec", ToolResult.success("ok"));
        });
        s.execute();
        verify(s.executor).executeBoundInvocation(eq("sandbox_exec"), anyString());
        verify(s.executor, never()).execute(any(), anyString(), anyString(), any(), anyList(), anyInt(), any(), any());
    }

    @Test
    void corruptedInitialBindingFailsClosedWithoutModelOrTool() {
        Scenario s = new Scenario(false, true, true);
        Object step = s.execute();
        assertThat((Object) ReflectionTestUtils.invokeMethod(step, "endReason")).isEqualTo("FAILURE");
        verify(s.executor, never()).executeBoundInvocation(anyString(), anyString());
        verify(s.executor, never()).execute(any(), anyString(), anyString(), any(), anyList(), anyInt(), any(), any());
    }

    @Test
    void unserializableFrozenParametersNeverFallBackToModel() {
        Scenario s = new Scenario(false, true, false, true);
        Object step = s.execute();
        assertThat((Object) ReflectionTestUtils.invokeMethod(step, "endReason")).isEqualTo("FAILURE");
        verify(s.executor, never()).executeBoundInvocation(anyString(), anyString());
        verify(s.executor, never()).execute(any(), anyString(), anyString(), any(), anyList(), anyInt(), any(), any());
    }

    @Test
    void boundInvocationObservesResultsAndPreservesStopAndUnknownSignals() {
        Scenario s = new Scenario(true);
        LoopTurnPolicy policy = mock(LoopTurnPolicy.class);
        ToolResult failed = ToolResult.failure(ToolErrorCode.CONFLICT, "stopped", false);
        ToolResult unknown = ToolResult.unknown("unknown", null);
        when(s.executor.executeBoundInvocation(anyString(), anyString())).thenReturn(
                ToolInvocation.controlStop("sandbox_exec", failed, ExecutionControl.StopReason.CANCELLED),
                ToolInvocation.fenceRejected("sandbox_exec", failed),
                ToolInvocation.executed("sandbox_exec", unknown));
        LoopTurnContext.set(policy);
        try {
            Object cancelled = ReflectionTestUtils.invokeMethod(s.loop, "executeBoundAction", s.action, SESSION);
            Object fenced = ReflectionTestUtils.invokeMethod(s.loop, "executeBoundAction", s.action, SESSION);
            Object uncertain = ReflectionTestUtils.invokeMethod(s.loop, "executeBoundAction", s.action, SESSION);
            assertThat((Object) ReflectionTestUtils.invokeMethod(cancelled, "controlStopReason"))
                    .isEqualTo(ExecutionControl.StopReason.CANCELLED);
            assertThat((Object) ReflectionTestUtils.invokeMethod(fenced, "endReason")).isEqualTo(AgentLoop.FENCE_REJECTED);
            assertThat((Object) ReflectionTestUtils.invokeMethod(uncertain, "unknownOutcome")).isEqualTo(true);
            verify(policy, times(3)).observeToolOutcome(eq("sandbox_exec"), anyString(), any(ToolResult.class), anyString());
        } finally {
            LoopTurnContext.clear();
        }
    }

    private class Scenario {
        final PlannerStateStore store = mock(PlannerStateStore.class);
        final NodeExecutor executor = mock(NodeExecutor.class);
        final TraceRecorder trace = mock(TraceRecorder.class);
        final ChatModel chat = mock(ChatModel.class);
        final TaskNode node;
        final StateSnapshot snapshot;
        final ActionSpec action;
        final ActionProposal proposal;
        final PlanningLoop loop;

        Scenario(boolean recovery) { this(recovery, false, false); }
        Scenario(boolean recovery, boolean initial, boolean corrupted) { this(recovery, initial, corrupted, false); }
        Scenario(boolean recovery, boolean initial, boolean corrupted, boolean invalidSerialization) {
            Goal goal = new Goal("goal", "calculate", "", "code", Map.of(), List.of(), List.of());
            node = new TaskNode("compute", "verify", "compute", List.of(), List.of(), List.of(),
                    TaskNodeStatus.RUNNING, 60, DoneWhen.command(COMMAND), "", "", 0, "")
                    .withToolArguments(invalidSerialization
                            ? Map.of("command", COMMAND, "candidate", CANDIDATE, "timeout", new Object())
                            : Map.of("command", COMMAND, "candidate", CANDIDATE));
            TaskNode failed = new TaskNode("write", "write", "file_write", List.of(), List.of(), List.of(),
                    TaskNodeStatus.FAILED, 60, DoneWhen.file("source.txt"), "", "", 0, "")
                    .withOutput("write attempted").withToolStatus(ToolStatus.SUCCESS);
            StateSnapshot source = new StateSnapshot(1, SESSION, EXECUTION, goal,
                    new TaskGraph(List.of(failed)), Map.of(), Map.of(), List.of(), 0);
            TaskGraph graph = new TaskGraph(List.of(node));
            StateSnapshot revised = source.revisePlan(graph, goal, "recovery");
            snapshot = initial ? source.withGraph(graph).withExecution(Map.of(ExplicitSandboxInput.STATE_KEY,
                    Map.of("schemaVersion", 1, "planVersion", 1, "nodeId", node.id(), "command", COMMAND,
                            "candidate", corrupted ? "different" : CANDIDATE)))
                    : recovery ? RecoveryExecutionGuard.register(revised, source, graph) : revised;
            action = new ActionSpec("a", node.id(), "sandbox_exec", "compute", node.toolArguments(),
                    node.doneWhen(), "", "key", 60, ActionRetryPolicy.none(), "");
            proposal = new ActionProposal("p", snapshot.version(), snapshot.planVersion(), EXECUTION, List.of(action));
            when(store.get(SESSION)).thenReturn(java.util.Optional.of(snapshot));
            when(store.dispatchFenceValid(eq(SESSION), any())).thenReturn(true);
            when(store.reserveNodeToolCall(eq(SESSION), eq(EXECUTION), eq(snapshot.planVersion()),
                    eq(node.id()), anyInt()))
                    .thenReturn(new PlannerStateStore.NodeToolCallReservation(true, 1, ""));
            PlannerProperties properties = new PlannerProperties();
            PlannerMetrics metrics = new PlannerMetrics();
            ToolRouter router = mock(ToolRouter.class);
            when(router.allowedFor(any(), any(), anyBoolean())).thenReturn(List.of("sandbox_exec"));
            CapabilityRegistry capabilities = new CapabilityRegistry(new ToolRegistry());
            loop = new PlanningLoop(properties, mock(GoalCompiler.class), new PlanValidator(properties), store,
                    new GraphScheduler(properties), router, new StepEvaluator(properties, metrics, null),
                    new RecoveryEngine(store, capabilities, properties),
                    new TodoStateProjector(new TaskTodoStore(temp.resolve("todos").toString())), executor,
                    metrics, (sid, fence) -> true, new ToolSuccessStats());
            loop.setTraceRecorder(trace);
        }

        Object execute() {
            return ReflectionTestUtils.invokeMethod(loop, "executeProposal", chat, "", "calculate", null,
                    List.of(), TaskPlan.of("calculate"), proposal, snapshot.graph(), snapshot.version(),
                    SESSION, null, new HashMap<>());
        }
    }
}
