package com.miniagent.agent.planner;

import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ModelCallControl;
import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class StepEvaluatorArtifactFenceTest {
    @TempDir Path workspace;

    @Test
    void plannerDoesNotCompleteWhenLeaseExpiresAfterArtifactScan() throws Exception {
        assertStoppedAfterArtifactScan(false);
    }

    @Test
    void plannerDoesNotCompleteWhenCancelledDuringFinalLeaseRenewal() throws Exception {
        assertStoppedAfterArtifactScan(true);
    }

    private void assertStoppedAfterArtifactScan(boolean cancelDuringRenewal) throws Exception {
        Files.writeString(workspace.resolve("report.txt"), "original report content\n");
        WorkspaceContext.setRootOverride(workspace);
        try {
            PlannerProperties properties = new PlannerProperties();
            PlannerStateStore store = new PlannerStateStore();
            Goal goal = new Goal("lease-fence", "Check the requested report", "", "qa", Map.of(), List.of(), List.of());
            TaskNode pending = graph().byId("observation").withStatus(TaskNodeStatus.PENDING)
                    .withToolStatus(null).withOutput("", Map.of());
            String session = "lease-fence-session", execution = "lease-fence-execution";
            ExecutionControl control = new ExecutionControl(60_000L, 100, 100_000L);
            control.start(session);
            store.init(session, execution, goal, new TaskGraph(List.of(report(), pending)), TaskIntent.fromGoal(goal));
            NodeExecutor executor = mock(NodeExecutor.class);
            ToolResult observed = ToolResult.success("independent observation is complete");
            var request = ToolExecutionRequest.builder().id("observation-call").name("read_file")
                    .arguments("{\"path\":\"report.txt\"}").build();
            when(executor.execute(any(ChatModel.class), anyString(), anyString(), any(), anyList(), anyInt(),
                    any(TaskPlan.class), any())).thenReturn(new AgentLoop.LoopOutcome("observation complete", "SUCCESS",
                    List.of(AiMessage.from(request), ToolExecutionResultMessage.from(request.id(), request.name(),
                            observed.legacyText())), List.of("read_file"), ToolErrorCode.NONE, observed));
            LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
            when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString())).thenReturn(
                    AcceptanceFeedback.pass("independent evidence is complete", "validated",
                            AcceptanceFeedback.Protocol.STRUCTURED));
            PlannerMetrics metrics = new PlannerMetrics();
            StepEvaluator evaluator = spy(new StepEvaluator(properties, metrics, judge));
            AtomicBoolean scanned = new AtomicBoolean();
            doAnswer(call -> {
                Object result = call.callRealMethod();
                scanned.set(true);
                return result;
            }).when(evaluator).revalidateArtifacts(any(TaskGraph.class), any(StepEvaluator.GraphEval.class));
            CapabilityRegistry capabilities = new CapabilityRegistry(new ToolRegistry());
            PlanningLoop loop = new PlanningLoop(properties, new GoalCompiler(properties), new PlanValidator(properties),
                    store, new GraphScheduler(properties), new ToolRouter(capabilities), evaluator,
                    new RecoveryEngine(store, capabilities, properties),
                    new TodoStateProjector(new TaskTodoStore(workspace.resolve("todos").toString())), executor,
                    metrics, (sid, fence) -> {
                        if (!scanned.get()) return true;
                        if (!cancelDuringRenewal) return false;
                        control.cancel(session);
                        return true;
                    }, new ToolSuccessStats());
            ReflectionTestUtils.setField(loop, "modelCallControl", new ModelCallControl(control));
            PlanningLoop.RunOutcome outcome = loop.runWithOutcome(mock(ChatModel.class), "", goal.objective(), null,
                    List.of(), TaskPlan.of(goal.objective()), session, "fence", execution, null,
                    PlanningRoute.resume("test", "RESUME_EXISTING"));
            assertThat(scanned).isTrue();
            assertThat(outcome.reason()).isEqualTo(cancelDuringRenewal ? "CANCELLED" : "SESSION_LOCK_LOST");
            assertThat(outcome.outcome()).isNotEqualTo(PlanningLoop.Outcome.COMPLETED);
            assertThat(store.get(session).orElseThrow().execution()).doesNotContainKey("graphAcceptedPlanVersion");
        } finally {
            WorkspaceContext.clearAll();
        }
    }

    @Test
    void cancelledExecutionControlStopsArtifactScan() throws Exception {
        Files.writeString(workspace.resolve("report.txt"), "original report content\n");
        String session = "artifact-scan-cancelled";
        ExecutionControl control = new ExecutionControl(60_000L, 100, 100_000L);
        control.start(session);
        control.cancel(session);
        WorkspaceContext.setRootOverride(workspace);
        AgentLoop.setCurrentSession(session);
        try {
            StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
            ReflectionTestUtils.setField(evaluator, "modelCallControl", new ModelCallControl(control));
            assertThatThrownBy(() -> evaluator.evaluateGraph(null, new TaskGraph(List.of(report()))))
                    .isInstanceOf(ModelCallControl.StoppedException.class)
                    .extracting(failure -> ((ModelCallControl.StoppedException) failure).reason())
                    .isEqualTo(ExecutionControl.StopReason.CANCELLED);
        } finally {
            AgentLoop.clearCurrentSession();
            WorkspaceContext.clearAll();
        }
    }

    @Test
    void interruptedArtifactScanPropagatesCancellation() throws Exception {
        Files.writeString(workspace.resolve("report.txt"), "original report content\n");
        FutureTask<Void> task = new FutureTask<>(() -> {
            WorkspaceContext.setRootOverride(workspace);
            try {
                Thread.currentThread().interrupt();
                assertThatThrownBy(() -> new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null)
                        .evaluateGraph(null, new TaskGraph(List.of(report()))))
                        .isInstanceOf(ModelCallControl.StoppedException.class)
                        .extracting(failure -> ((ModelCallControl.StoppedException) failure).reason())
                        .isEqualTo(ExecutionControl.StopReason.CANCELLED);
                return null;
            } finally {
                Thread.interrupted();
                WorkspaceContext.clearAll();
            }
        });
        Thread.ofVirtual().start(task);
        task.get(5, TimeUnit.SECONDS);
    }

    @Test
    void plannerDoesNotCompleteWhenFileChangesDuringGraphAcceptance() throws Exception {
        Path artifact = workspace.resolve("report.txt");
        Files.writeString(artifact, "original report content\n");
        CountDownLatch graphJudge = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger judgments = new AtomicInteger();
        LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString())).thenAnswer(call -> {
            if (judgments.incrementAndGet() == 2) {
                graphJudge.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("judge timed out");
            }
            return AcceptanceFeedback.pass("independent evidence is complete", "validated",
                    AcceptanceFeedback.Protocol.STRUCTURED);
        });
        PlannerProperties properties = new PlannerProperties();
        PlannerStateStore store = new PlannerStateStore();
        Goal goal = new Goal("artifact-fence", "Check the requested report", "", "qa", Map.of(), List.of(), List.of());
        TaskNode pending = graph().byId("observation").withStatus(TaskNodeStatus.PENDING)
                .withToolStatus(null).withOutput("", Map.of());
        String session = "artifact-fence-session", execution = "artifact-fence-execution";
        store.init(session, execution, goal, new TaskGraph(List.of(report(), pending)), TaskIntent.fromGoal(goal));
        NodeExecutor executor = mock(NodeExecutor.class);
        ToolResult observed = ToolResult.success("independent observation is complete");
        var request = ToolExecutionRequest.builder().id("observation-call").name("read_file")
                .arguments("{\"path\":\"report.txt\"}").build();
        when(executor.execute(any(ChatModel.class), anyString(), anyString(), any(), anyList(), anyInt(),
                any(TaskPlan.class), any())).thenReturn(new AgentLoop.LoopOutcome("observation complete", "SUCCESS",
                List.of(AiMessage.from(request), ToolExecutionResultMessage.from(request.id(), request.name(),
                        observed.legacyText())), List.of("read_file"), ToolErrorCode.NONE, observed));
        ToolRegistry registry = new ToolRegistry();
        CapabilityRegistry capabilities = new CapabilityRegistry(registry);
        PlannerMetrics metrics = new PlannerMetrics();
        StepEvaluator evaluator = new StepEvaluator(properties, metrics, judge);
        PlanningLoop loop = new PlanningLoop(properties, new GoalCompiler(properties), new PlanValidator(properties),
                store, new GraphScheduler(properties), new ToolRouter(capabilities), evaluator,
                new RecoveryEngine(store, capabilities, properties),
                new TodoStateProjector(new TaskTodoStore(workspace.resolve("todos").toString())), executor,
                metrics, (sid, fence) -> true, new ToolSuccessStats());
        ChatModel model = mock(ChatModel.class);
        FutureTask<PlanningLoop.RunOutcome> task = new FutureTask<>(() -> {
            WorkspaceContext.setRootOverride(workspace);
            try {
                return loop.runWithOutcome(model, "", goal.objective(), null, List.of(), TaskPlan.of(goal.objective()),
                        session, "fence", execution, null, PlanningRoute.resume("test", "RESUME_EXISTING"));
            } finally {
                WorkspaceContext.clearAll();
            }
        });
        Thread worker = Thread.ofVirtual().start(task);
        try {
            assertThat(graphJudge.await(5, TimeUnit.SECONDS)).isTrue();
            Files.delete(artifact);
        } finally {
            release.countDown();
        }
        PlanningLoop.RunOutcome result = task.get(5, TimeUnit.SECONDS);
        assertThat(result.outcome()).isNotEqualTo(PlanningLoop.Outcome.COMPLETED);
        assertThat(store.get(session).orElseThrow().execution()).doesNotContainKey("graphAcceptedPlanVersion");
        worker.join();
    }

    @Test
    void fileRemovedWhileLaterJudgeIsBlockedCannotPassFinalFence() throws Exception {
        Path artifact = workspace.resolve("report.txt");
        Files.writeString(artifact, "original report content\n");
        CountDownLatch judging = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString())).thenAnswer(call -> {
            judging.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("judge timed out");
            return AcceptanceFeedback.pass("independent evidence is complete", "validated",
                    AcceptanceFeedback.Protocol.STRUCTURED);
        });
        StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);
        TaskGraph graph = graph();
        FutureTask<StepEvaluator.GraphEval> task = new FutureTask<>(() -> {
            WorkspaceContext.setRootOverride(workspace);
            try {
                StepEvaluator.GraphEval accepted = evaluator.evaluateGraph(null, graph);
                assertThat(accepted.ok()).as(accepted.reason()).isTrue();
                return evaluator.revalidateArtifacts(graph, accepted);
            } finally {
                WorkspaceContext.clearAll();
            }
        });
        Thread worker = Thread.ofVirtual().start(task);
        try {
            assertThat(judging.await(5, TimeUnit.SECONDS)).isTrue();
            Files.delete(artifact);
        } finally {
            release.countDown();
        }
        StepEvaluator.GraphEval result = task.get(5, TimeUnit.SECONDS);
        assertThat(result.ok()).isFalse();
        assertThat(result.nodeId()).isEqualTo("report");
        assertThat(result.reason()).contains("文件", "变化");
        worker.join();
    }

    @Test
    void replacementWithSameLengthIsRejectedAndUnchangedFilePasses() throws Exception {
        Path artifact = workspace.resolve("report.txt");
        Files.writeString(artifact, "original content\n");
        WorkspaceContext.setRootOverride(workspace);
        try {
            StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
            TaskGraph graph = new TaskGraph(List.of(report()));
            StepEvaluator.GraphEval accepted = evaluator.evaluateGraph(null, graph);
            assertThat(accepted.ok()).as(accepted.reason()).isTrue();
            assertThat(evaluator.revalidateArtifacts(graph, accepted).ok()).isTrue();
            Files.writeString(artifact, "modified content\n");
            assertThat(Files.size(artifact)).isEqualTo("original content\n".getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            StepEvaluator.GraphEval changed = evaluator.revalidateArtifacts(graph, accepted);
            assertThat(changed.ok()).isFalse();
            assertThat(changed.nodeId()).isEqualTo("report");
        } finally {
            WorkspaceContext.clearAll();
        }
    }

    private static TaskGraph graph() {
        TaskNode observation = new TaskNode("observation", "Verified independent observation", "qa",
                List.of("report"), List.of(), List.of("observation"), TaskNodeStatus.SUCCESS, 40,
                new DoneWhen(DoneWhen.NOTE, "independent evidence is complete", ""), "", "", 0, "")
                .withToolStatus(ToolStatus.SUCCESS)
                .withOutput("The independent observation is complete.", Map.of("observation", "verified"));
        return new TaskGraph(List.of(report(), observation));
    }

    private static TaskNode report() {
        return new TaskNode("report", "Requested report", "file_write", List.of(), List.of(),
                List.of("report.txt"), TaskNodeStatus.SUCCESS, 50, DoneWhen.file("report.txt"), "", "", 0, "")
                .withToolStatus(ToolStatus.SUCCESS)
                .withOutput("report.txt", Map.of("report.txt", "report.txt"));
    }
}
