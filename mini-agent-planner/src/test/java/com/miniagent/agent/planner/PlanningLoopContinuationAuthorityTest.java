package com.miniagent.agent.planner;

import com.miniagent.agent.core.LoopTurnContext;
import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.scope.TaskBoundary;
import com.miniagent.agent.task.TaskPlan;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** A new utterance's routing label cannot revoke an unfinished execution's frozen deliverables. */
class PlanningLoopContinuationAuthorityTest {
    private static final List<String> FILES = List.of(
            "shared/protocol.js", "server.js", "index.html", "test/lan.test.js", "README.md");
    private static final String OBJECTIVE = "完成已确认的联机改造并交付约定文件";

    @AfterEach
    void clearThreadContexts() {
        LoopTurnContext.clear();
        PermissionContext.clear();
    }

    @Test
    void shortContinueRouteFalseCannotDropFiveFrozenFileNodesDuringRecoveryCompilation() {
        assertArtifactRecovery(true, false);
    }

    @Test
    void buttonResumeRepairsPreviouslyPersistedFalseFromFrozenFileIntentAndGraph() {
        assertArtifactRecovery(false, null);
    }

    @Test
    void newAnswerOnlyTaskDoesNotInheritPreviousExecutionsArtifactAuthority() {
        Fixture fixture = new Fixture();
        fixture.store.init("session", "old-execution", artifactGoal(), artifactGraph("inspect", true),
                artifactIntent(), GoalCompiler.CompilationSource.MODEL, false,
                Map.of("artifactDeliveryRequested", true));
        String question = "比较 TCP 和 UDP，仅在对话中回答，不生成文件";
        Goal newGoal = new Goal("new-goal", "比较 TCP 和 UDP", "", "answer",
                Map.of(), List.of(), List.of());
        TaskNode answer = new TaskNode("answer", "TCP 与 UDP 的比较结论", "deliver",
                List.of(), List.of(), List.of("比较结论"), TaskNodeStatus.PENDING,
                90, DoneWhen.note(), "", "", 0, "");
        TaskNode unsolicitedFile = fileNode("unsolicited", "server.js", List.of(), List.of());
        TaskIntent draftIntent = new TaskIntent(newGoal.objective(), List.of(
                new TaskIntent.Deliverable("比较结论", "answer", "", true),
                new TaskIntent.Deliverable("额外文件", "file", "server.js", true)),
                List.of(), List.of(), List.of(), List.of(), false, "");
        AtomicReference<TaskPlan> compiling = new AtomicReference<>();
        when(fixture.compiler.compile(any(ChatModel.class), anyString(), any(TaskPlan.class)))
                .thenAnswer(invocation -> {
                    TaskPlan plan = invocation.getArgument(2);
                    compiling.set(plan);
                    return fixture.align(new GoalCompiler.ParsedCompilation(newGoal,
                            new TaskGraph(List.of(answer, unsolicitedFile)), draftIntent), plan);
                });

        PlanningLoop.RunOutcome outcome = fixture.loop.runWithOutcome(mock(ChatModel.class), "", question,
                null, List.of(), TaskPlan.of(question), "session", "fence", "new-execution", null,
                new PlanningRoute(true, "model", "NEW_ANSWER_TASK", false,
                        TaskBoundary.NEW, PlanningRoute.DagAction.PLAN));

        assertThat(compiling.get()).isNotNull();
        assertThat(compiling.get().artifactDeliveryRequested()).isFalse();
        assertThat(outcome.outcome()).as(outcome.reason()).isEqualTo(PlanningLoop.Outcome.UNFINISHED);
        StateSnapshot persisted = fixture.store.get("session").orElseThrow();
        assertThat(persisted.executionId()).isEqualTo("new-execution");
        assertThat(persisted.execution()).containsEntry("artifactDeliveryRequested", false);
        assertThat(persisted.graph().nodes()).extracting(TaskNode::id).containsExactly("answer");
        assertThat(persisted.intent().deliverables()).extracting(TaskIntent.Deliverable::type)
                .containsExactly("answer");
        verifyNoInteractions(fixture.executor);
    }

    @Test
    void newTaskDoesNotRecompilePreviousClarificationOrInheritItsStoredArtifactAuthority() {
        Fixture fixture = new Fixture();
        Goal previous = artifactGoal();
        Goal clarification = new Goal(previous.goalId(), previous.objective(), "", Goal.TASK_TYPE_CLARIFY,
                previous.entities(), previous.constraints(), previous.successCriteria());
        fixture.store.init("session", "clarification-execution", clarification,
                artifactGraph("inspect", true), artifactIntent(), GoalCompiler.CompilationSource.MODEL,
                false, Map.of("artifactDeliveryRequested", true));
        String question = "解释 TCP 和 UDP 的区别，仅在对话中回答";
        Goal newGoal = new Goal("new-answer-goal", question, "", "answer", Map.of(), List.of(), List.of());
        TaskNode answer = new TaskNode("answer", "TCP 与 UDP 的比较结论", "deliver",
                List.of(), List.of(), List.of("比较结论"), TaskNodeStatus.PENDING,
                90, DoneWhen.note(), "", "", 0, "");
        TaskIntent answerIntent = new TaskIntent(question,
                List.of(new TaskIntent.Deliverable("比较结论", "answer", "", true)),
                List.of(), List.of(), List.of(), List.of(), false, "");
        AtomicReference<TaskPlan> compiling = new AtomicReference<>();
        AtomicReference<String> compilingMessage = new AtomicReference<>();
        when(fixture.compiler.compile(any(ChatModel.class), anyString(), any(TaskPlan.class)))
                .thenAnswer(invocation -> {
                    TaskPlan plan = invocation.getArgument(2);
                    compiling.set(plan);
                    compilingMessage.set(invocation.getArgument(1));
                    return fixture.align(new GoalCompiler.ParsedCompilation(newGoal,
                            new TaskGraph(List.of(answer)), answerIntent), plan);
                });

        PlanningLoop.RunOutcome outcome = fixture.loop.runWithOutcome(mock(ChatModel.class), "", question,
                null, List.of(), TaskPlan.of(question), "session", "fence", "new-answer-execution", null,
                new PlanningRoute(true, "model", "NEW_QUESTION_AFTER_CLARIFICATION", null,
                        TaskBoundary.NEW, PlanningRoute.DagAction.PLAN));

        assertThat(compiling.get()).isNotNull();
        assertThat(compiling.get().artifactDeliveryRequested()).isNull();
        assertThat(compiling.get().taskGoal()).isEqualTo(question).doesNotContain(OBJECTIVE);
        assertThat(compilingMessage.get()).isEqualTo(question);
        assertThat(outcome.outcome()).as(outcome.reason()).isEqualTo(PlanningLoop.Outcome.UNFINISHED);
        StateSnapshot persisted = fixture.store.get("session").orElseThrow();
        assertThat(persisted.executionId()).isEqualTo("new-answer-execution");
        assertThat(persisted.goal()).isEqualTo(newGoal);
        assertThat(persisted.intent()).isEqualTo(answerIntent);
        assertThat(persisted.execution()).doesNotContainEntry("artifactDeliveryRequested", true);
        assertThat(persisted.graph().nodes()).containsExactly(answer);
        verifyNoInteractions(fixture.executor);
    }

    @Test
    void continuingAnExplicitlyAnswerOnlyTaskKeepsArtifactDeliveryFalse() {
        Fixture fixture = new Fixture();
        Goal goal = new Goal("answer-goal", "只解释已有结果，不写入文件", "", "answer",
                Map.of(), List.of(), List.of());
        TaskNode answer = new TaskNode("answer", "对话内解释结论", "deliver", List.of(),
                List.of(), List.of("解释结论"), TaskNodeStatus.PENDING,
                90, DoneWhen.note(), "", "", 0, "");
        TaskIntent intent = new TaskIntent(goal.objective(),
                List.of(new TaskIntent.Deliverable("解释结论", "answer", "", true)),
                List.of(), List.of(), List.of(), List.of(), false, "");
        fixture.store.init("session", "answer-execution", goal, new TaskGraph(List.of(answer)), intent,
                GoalCompiler.CompilationSource.MODEL, false, Map.of("artifactDeliveryRequested", false));

        PlanningLoop.RunOutcome outcome = fixture.loop.runWithOutcome(mock(ChatModel.class), "", "继续",
                null, List.of(), TaskPlan.of("继续"), "session", "fence", "answer-execution", null,
                new PlanningRoute(true, "model", "RESUME_ANSWER_TASK", false,
                        TaskBoundary.SAME, PlanningRoute.DagAction.RESUME_EXISTING));

        assertThat(outcome.outcome()).as(outcome.reason()).isEqualTo(PlanningLoop.Outcome.UNFINISHED);
        StateSnapshot persisted = fixture.store.get("session").orElseThrow();
        assertThat(persisted.executionId()).isEqualTo("answer-execution");
        assertThat(persisted.execution()).containsEntry("artifactDeliveryRequested", false);
        assertThat(persisted.graph().nodes()).containsExactly(answer);
        assertThat(persisted.intent()).isEqualTo(intent);
        verify(fixture.compiler, never()).compile(any(ChatModel.class), anyString(), any(TaskPlan.class));
        verifyNoInteractions(fixture.executor);
    }

    private static void assertArtifactRecovery(boolean storedAuthorization, Boolean routeAuthorization) {
        Fixture fixture = new Fixture();
        Goal goal = artifactGoal();
        TaskIntent intent = artifactIntent();
        TaskGraph original = artifactGraph("inspect", true);
        StateSnapshot before = fixture.store.init("session", "execution", goal, original, intent,
                GoalCompiler.CompilationSource.MODEL, false,
                Map.of("artifactDeliveryRequested", storedAuthorization));
        assertThat(fixture.store.reserveNodeToolCall("session", "execution", before.planVersion(),
                "inspect", 1).reserved()).isTrue();
        StateSnapshot spent = fixture.store.get("session").orElseThrow();
        fixture.store.commit("session", spent.version(), spent.withGraph(spent.graph().replace(
                spent.graph().byId("inspect").withStatus(TaskNodeStatus.FAILED)
                        .withError("TOOL_BUDGET_EXHAUSTED: prior observation stopped"))));

        AtomicReference<TaskPlan> compiling = new AtomicReference<>();
        AtomicReference<TaskGraph> aligned = new AtomicReference<>();
        TaskGraph replacement = artifactGraph("inspect_focused", false);
        when(fixture.compiler.compileWithCorrection(any(ChatModel.class), anyString(), any(TaskPlan.class),
                anyString(), anyList(), any(TaskGraph.class))).thenAnswer(invocation -> {
                    TaskPlan plan = invocation.getArgument(2);
                    compiling.set(plan);
                    GoalCompiler.CompileResult result = fixture.align(
                            new GoalCompiler.ParsedCompilation(goal, replacement, intent), plan);
                    aligned.set(result.graph());
                    return result;
                });

        PlanningLoop.RunOutcome outcome = fixture.loop.runWithOutcome(FailureRecoveryTestChatModel.replanning(),
                "", "继续", null, List.of(), TaskPlan.of("继续"), "session", "fence", "execution", null,
                new PlanningRoute(true, "model", "CONTINUE_CURRENT_TASK", routeAuthorization,
                        TaskBoundary.SAME, PlanningRoute.DagAction.RESUME_EXISTING));

        assertThat(compiling.get()).as("Recovery compiler must receive the execution's frozen authority").isNotNull();
        assertThat(compiling.get().artifactDeliveryRequested()).isTrue();
        assertThat(compiling.get().taskGoal()).isEqualTo(OBJECTIVE);
        assertThat(filePaths(aligned.get())).containsExactlyInAnyOrderElementsOf(FILES);
        assertThat(outcome.outcome()).as(outcome.reason()).isEqualTo(PlanningLoop.Outcome.UNFINISHED);
        StateSnapshot after = fixture.store.get("session").orElseThrow();
        assertThat(after.executionId()).isEqualTo("execution");
        assertThat(after.planVersion()).isGreaterThan(before.planVersion());
        assertThat(after.execution()).containsEntry("artifactDeliveryRequested", true);
        assertThat(filePaths(after.graph())).containsExactlyInAnyOrderElementsOf(FILES);
        assertThat(after.intent().deliverables()).containsExactlyElementsOf(intent.deliverables());
        for (String path : FILES) {
            TaskNode prior = original.nodes().stream().filter(node -> node.doneWhen().path().equals(path))
                    .findFirst().orElseThrow();
            TaskNode retained = after.graph().nodes().stream().filter(node -> node.doneWhen().path().equals(path))
                    .findFirst().orElseThrow();
            assertThat(retained.doneWhen()).isEqualTo(prior.doneWhen());
        }
        verifyNoInteractions(fixture.executor);
    }

    private static Goal artifactGoal() {
        return new Goal("artifact-goal", OBJECTIVE, "", "code", Map.of(), List.of(), FILES);
    }

    private static TaskIntent artifactIntent() {
        return new TaskIntent(OBJECTIVE, FILES.stream()
                .map(path -> new TaskIntent.Deliverable(path, "file", path, true)).toList(),
                List.of(), List.of(), List.of(), FILES, false, "");
    }

    private static TaskGraph artifactGraph(String inspectId, boolean running) {
        List<TaskNode> nodes = new ArrayList<>();
        nodes.add(new TaskNode(inspectId, running ? "核验现有游戏结构" : "精确检索现有游戏入口后核验局部结构",
                running ? "file_read" : "research", List.of(), List.of(), List.of("game-facts"),
                running ? TaskNodeStatus.RUNNING : TaskNodeStatus.PENDING, 100, DoneWhen.note(),
                running ? "" : "search_code", "", 0, ""));
        for (int i = 0; i < FILES.size(); i++) {
            nodes.add(fileNode("artifact_" + i, FILES.get(i), List.of(inspectId), List.of("game-facts")));
        }
        return new TaskGraph(nodes);
    }

    private static TaskNode fileNode(String id, String path, List<String> dependencies, List<String> inputs) {
        return new TaskNode(id, "交付约定产物 " + path, "file_write", dependencies, inputs, List.of(path),
                TaskNodeStatus.PENDING, 80, new DoneWhen("file_exists", "保留约定内容", path,
                        List.of("保持原有单人模式兼容")), "", "", 0, "");
    }

    private static List<String> filePaths(TaskGraph graph) {
        assertThat(graph).isNotNull();
        return graph.nodes().stream().filter(node -> node.doneWhen().isFile())
                .map(node -> node.doneWhen().path()).toList();
    }

    private static final class Fixture {
        final PlannerProperties properties = new PlannerProperties();
        final PlannerStateStore store = new PlannerStateStore();
        final GoalCompiler compiler = mock(GoalCompiler.class);
        final NodeExecutor executor = mock(NodeExecutor.class);
        final GoalCompiler aligner;
        final PlanningLoop loop;

        Fixture() {
            properties.setProposalMaxToolCalls(1);
            properties.setMaxOuterRounds(0);
            properties.setMaxReplanRetries(0);
            aligner = new GoalCompiler(properties);
            when(compiler.resolvePlannerChat(any(ChatModel.class))).thenAnswer(invocation -> invocation.getArgument(0));
            PlanValidator validator = mock(PlanValidator.class);
            when(validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                    .thenReturn(new PlanValidationReport(List.of(), List.of()));
            ToolRouter router = mock(ToolRouter.class);
            when(router.allowedFor(any(ActionProposal.class), any(TaskGraph.class), anyBoolean()))
                    .thenReturn(List.of("read_file", "search_code", "todo"));
            SessionLock lock = mock(SessionLock.class);
            when(lock.renewSessionLock(anyString(), anyString())).thenReturn(true);
            RecoveryEngine recovery = mock(RecoveryEngine.class);
            when(recovery.classCount(any(StateSnapshot.class), any(FailureClass.class))).thenReturn(0);
            when(recovery.classLimit(any(FailureClass.class))).thenReturn(2);
            loop = new PlanningLoop(properties, compiler, validator, store, new GraphScheduler(properties), router,
                    new StepEvaluator(properties, new PlannerMetrics(), null), recovery,
                    mock(TodoStateProjector.class), executor, new PlannerMetrics(), lock, mock(ToolSuccessStats.class));
        }

        GoalCompiler.CompileResult align(GoalCompiler.ParsedCompilation parsed, TaskPlan plan) {
            GoalCompiler.ParsedCompilation aligned = aligner.alignWithRequest(parsed, plan);
            return new GoalCompiler.CompileResult(aligned.goal(), aligned.graph(), false,
                    GoalCompiler.CompilationSource.MODEL, "", aligned.intent());
        }
    }
}
