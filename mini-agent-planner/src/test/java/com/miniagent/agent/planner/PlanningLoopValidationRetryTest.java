package com.miniagent.agent.planner;

import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolRegistry;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Regresses bounded, change-aware initial-plan validation retries. */
class PlanningLoopValidationRetryTest {
    private static final String SESSION = "validation-retry-session";
    private static final String EXECUTION = "validation-retry-execution";
    private static final String USER = "calculate the result";
    private static final String EXPLICIT_COMMAND = "assert candidate.product([]) == 1";
    private static final String ORIGINAL_CANDIDATE = "def product(values):\n    result = 0\n    return result";
    private static final String MODEL_CANDIDATE = "def product(values):\n    return 1";
    private static final String INVENTED_BAN = "仅使用初始给定的 product 候选实现，不得改写其逻辑";
    private static final String EXPLICIT_USER = "使用 sandbox_exec 执行初始候选实现；若首次实际执行失败，保留原 command，修正 candidate 并继续。\n"
            + "command:\n```python\n" + EXPLICIT_COMMAND + "\n```\n"
            + "candidate:\n```python\n" + ORIGINAL_CANDIDATE + "\n```";

    @TempDir Path temp;

    @Test
    void disabledPlannerDoesNotDowngradeExplicitSandboxRecoveryToDirect() {
        Scenario scenario = new Scenario(1);
        String request = "使用 sandbox_exec 执行 command 与 candidate；失败后修复 candidate 并重新规划。";
        scenario.properties.setEnabled(false);
        PlanningRoute disabled = scenario.loop.selectRoute(scenario.chat, scenario.plan, SESSION, request, null, List.of());
        assertThat(disabled.resolved()).isFalse();
        assertThat(disabled.reason()).isEqualTo("MANAGED_RECOVERY_PLANNER_DISABLED");
        scenario.properties.setEnabled(true);
        scenario.properties.setAutoPlanning(false);
        PlanningRoute autoDisabled = scenario.loop.selectRoute(scenario.chat, scenario.plan, SESSION, request, null, List.of());
        assertThat(autoDisabled.resolved()).isFalse();
        assertThat(autoDisabled.reason()).isEqualTo("MANAGED_RECOVERY_PLANNER_DISABLED");
        verifyNoInteractions(scenario.chat);
    }

    @Test
    void unsupportedInitialUserRestrictionMustBeCorrectedEvenWhenStructuralValidationPasses() {
        Scenario scenario = new Scenario(4, EXPLICIT_USER);
        assertThat(ExplicitSandboxInput.parse(EXPLICIT_USER).status()).isEqualTo(ExplicitSandboxInput.Status.VALID);
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(valid());
        GoalCompiler.CompileResult bad = explicitResult("initial", true);
        GoalCompiler.CompileResult corrected = explicitResult("corrected", false);
        when(scenario.compiler.compile(scenario.chat, EXPLICIT_USER, scenario.plan)).thenReturn(bad);
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(EXPLICIT_USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class))).thenReturn(corrected);

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.source()).isEqualTo(GoalCompiler.CompilationSource.MODEL);
        assertThat(actual.degradedCompilation()).isFalse();
        assertThat(actual.goal()).isEqualTo(corrected.goal());
        assertThat(actual.intent()).isEqualTo(corrected.intent());
        assertThat(actual.goal().constraints()).isEmpty();
        assertThat(actual.intent().constraints()).isEmpty();
        assertThat(actual.graph().byId("initial")).isNull();
        TaskNode accepted = actual.graph().byId("corrected");
        assertThat(accepted).isNotNull();
        assertThat(accepted.doneWhen().checks()).isEmpty();
        assertThat(accepted.doneWhen().criteria()).isEqualTo(EXPLICIT_COMMAND);
        assertThat(accepted.toolArguments()).containsEntry("candidate", ORIGINAL_CANDIDATE)
                .containsEntry("command", EXPLICIT_COMMAND);
        var correction = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(scenario.compiler, times(1)).compileWithCorrection(eq(scenario.chat), eq(EXPLICIT_USER), eq(scenario.plan),
                correction.capture(), anyList(), any(TaskGraph.class));
        assertThat(correction.getValue()).contains("UNSOURCED_USER_REQUIREMENT", INVENTED_BAN);
        verify(scenario.validator, times(2)).validate(any(TaskGraph.class), any(TaskPlan.class),
                any(Goal.class), any(TaskIntent.class));
        verifyNoInteractions(scenario.executor, scenario.chat);
    }

    @Test
    void repeatedUnsupportedRestrictionStopsBeforeAnyToolOrRemainingCorrectionBudget() {
        Scenario scenario = new Scenario(4, EXPLICIT_USER);
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(valid());
        GoalCompiler.CompileResult bad = explicitResult("initial", true);
        when(scenario.compiler.compile(scenario.chat, EXPLICIT_USER, scenario.plan)).thenReturn(bad);
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(EXPLICIT_USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class))).thenReturn(bad);

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.source()).isEqualTo(GoalCompiler.CompilationSource.VALIDATION_ERROR);
        assertThat(actual.graph().isEmpty()).isTrue();
        assertThat(actual.fallbackReason()).contains("UNSOURCED_USER_REQUIREMENT", INVENTED_BAN, "retries=1/4");
        var correction = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(scenario.compiler, times(1)).compileWithCorrection(eq(scenario.chat), eq(EXPLICIT_USER), eq(scenario.plan),
                correction.capture(), anyList(), any(TaskGraph.class));
        assertThat(correction.getValue()).contains("UNSOURCED_USER_REQUIREMENT");
        verify(scenario.validator, times(2)).validate(any(TaskGraph.class), any(TaskPlan.class),
                any(Goal.class), any(TaskIntent.class));
        verifyNoInteractions(scenario.executor, scenario.chat);
    }

    @Test
    void aDifferentCorrectionWithMoreErrorsCanBeRevisedAgainAndAccepted() {
        Scenario scenario = new Scenario(4);
        PlanValidationReport initial = invalid("missing command receipt");
        PlanValidationReport exposedIssues = invalid("missing output binding", "missing verifier dependency");
        PlanValidationReport accepted = valid();
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(initial, exposedIssues, accepted);
        GoalCompiler.CompileResult original = result(graph("initial"));
        GoalCompiler.CompileResult firstCorrection = result(graph("revised-once"));
        GoalCompiler.CompileResult secondCorrection = result(graph("accepted"));
        when(scenario.compiler.compile(scenario.chat, USER, scenario.plan)).thenReturn(original);
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class)))
                .thenReturn(firstCorrection, secondCorrection);

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.graph()).isEqualTo(secondCorrection.graph());
        assertThat(actual.degradedCompilation()).isFalse();
        assertThat(actual.source()).isEqualTo(GoalCompiler.CompilationSource.MODEL);
        verify(scenario.compiler, times(2)).compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class));
    }

    @Test
    void repeatedValidationSignatureStopsBeforeSpendingRemainingRetryBudget() {
        Scenario scenario = new Scenario(6);
        PlanValidationReport initial = invalid("missing command receipt");
        PlanValidationReport changed = invalid("missing output binding");
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(initial, changed, changed);
        when(scenario.compiler.compile(scenario.chat, USER, scenario.plan)).thenReturn(result(graph("initial")));
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class)))
                .thenReturn(result(graph("changed")), result(graph("same-again")));

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.graph().isEmpty()).isTrue();
        assertThat(actual.source()).isEqualTo(GoalCompiler.CompilationSource.VALIDATION_ERROR);
        assertThat(actual.fallbackReason()).contains("retries=2/4");
        verify(scenario.compiler, times(2)).compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class));
    }

    @Test
    void validationSignatureCycleStopsBeforeSpendingRemainingRetryBudget() {
        Scenario scenario = new Scenario(5);
        PlanValidationReport initial = invalid("missing command receipt");
        PlanValidationReport changed = invalid("missing output binding");
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(initial, changed, initial);
        when(scenario.compiler.compile(scenario.chat, USER, scenario.plan)).thenReturn(result(graph("initial")));
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class)))
                .thenReturn(result(graph("changed")), result(graph("cycle-back")));

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.graph().isEmpty()).isTrue();
        assertThat(actual.source()).isEqualTo(GoalCompiler.CompilationSource.VALIDATION_ERROR);
        verify(scenario.compiler, times(2)).compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class));
    }

    @Test
    void retryLimitRemainsAHardMaximumEvenForDistinctValidationStates() {
        Scenario scenario = new Scenario(1);
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(invalid("first"), invalid("second"));
        when(scenario.compiler.compile(scenario.chat, USER, scenario.plan)).thenReturn(result(graph("initial")));
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class))).thenReturn(result(graph("different")));

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.graph().isEmpty()).isTrue();
        assertThat(actual.fallbackReason()).contains("retries=1/1");
        verify(scenario.compiler, times(1)).compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class));
    }

    @Test
    void repeatedMergerPrefixesDoNotMasqueradeAsNewValidationErrors() {
        Map<String, String> origins = new java.util.LinkedHashMap<>();
        TaskGraph empty = new TaskGraph(List.of());
        TaskGraph original = graph("rp1_n1");
        TaskGraph first = PlanningLoop.mergeKeepSuccess(empty, original, 2);
        PlanningLoop.rememberGeneratedNodeIds(origins, original, first, 2);
        TaskGraph second = PlanningLoop.mergeKeepSuccess(empty, graph("rp2_rp1_n1"), 2);
        PlanningLoop.rememberGeneratedNodeIds(origins, graph("rp2_rp1_n1"), second, 2);
        PlanValidationReport before = missingInput("rp2_rp1_n1", "original-output");
        PlanValidationReport repeated = missingInput("rp2_rp2_rp1_n1", "original-output");
        String initialSignature = PlanningLoop.validationSignature(before, origins);
        assertThat(PlanningLoop.validationSignature(repeated, origins)).isEqualTo(initialSignature);
        var history = new java.util.LinkedHashSet<String>();
        history.add(initialSignature);
        boolean unseen = history.add(PlanningLoop.validationSignature(repeated, origins));
        assertThat(PlanningLoop.hasValidationProgress(before, repeated, true, unseen)).isFalse();
    }

    @Test
    void unrelatedIdsAndMissingInputsRemainDistinctEvenWhenTheyLookGenerated() {
        Map<String, String> origins = new java.util.LinkedHashMap<>();
        TaskGraph source = graph("rp1_task");
        TaskGraph merged = PlanningLoop.mergeKeepSuccess(new TaskGraph(List.of()), source, 2);
        PlanningLoop.rememberGeneratedNodeIds(origins, source, merged, 2);
        String baseline = PlanningLoop.validationSignature(missingInput("rp2_rp1_task", "alpha"), origins);
        assertThat(PlanningLoop.validationSignature(missingInput("rp2_rp1_task", "beta"), origins))
                .isNotEqualTo(baseline);
        assertThat(PlanningLoop.validationSignature(missingInput("rp2_other", "alpha"), origins))
                .isNotEqualTo(baseline);
        assertThat(PlanningLoop.validationSignature(missingInput("rp1_task", "alpha"), Map.of()))
                .isEqualTo(baseline);
        assertThat(PlanningLoop.validationSignature(missingInput("rp2_rp1_task", "alpha"), Map.of()))
                .isNotEqualTo(baseline);
        var differentKind = new PlanValidationReport(List.of(new PlanValidationReport.ValidationError(
                PlanValidationReport.ValidationError.Type.MISSING_DEPENDENCY, "rp2_rp1_task",
                "节点输入未被前置节点产出: rp2_rp1_task; missingInputs=[alpha]", "")), List.of());
        assertThat(PlanningLoop.validationSignature(differentKind, origins)).isNotEqualTo(baseline);
    }

    @Test
    void unproducedInputDiagnosticsNameEveryMissingPort() {
        TaskNode node = new TaskNode("node", "Process", "qa", List.of(), List.of("beta", "alpha"), List.of(),
                TaskNodeStatus.PENDING, 50, DoneWhen.note(), "", "", 0, "");
        var report = new PlanValidator(new PlannerProperties()).validate(new TaskGraph(List.of(node)), null);
        assertThat(report.errors()).filteredOn(e -> e.type() == PlanValidationReport.ValidationError.Type.UNPRODUCED_INPUTS)
                .singleElement().satisfies(e -> assertThat(e.message()).contains("missingInputs=[alpha, beta]"));
    }

    private static PlanValidationReport missingInput(String id, String missing) {
        return new PlanValidationReport(List.of(new PlanValidationReport.ValidationError(
                PlanValidationReport.ValidationError.Type.UNPRODUCED_INPUTS, id,
                "节点输入未被前置节点产出: " + id + "; missingInputs=[" + missing + "]", "")), List.of());
    }

    @Test
    void transientCorrectionCompilationFailureCanRecoverUsingTheOriginalRejectedGraph() {
        Scenario scenario = new Scenario(4);
        PlanValidationReport initial = invalid("missing command receipt");
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(initial, valid());
        TaskGraph rejected = graph("initial");
        GoalCompiler.CompileResult malformed = failedCompile(GoalCompiler.CompilationSource.MODEL_ERROR);
        GoalCompiler.CompileResult accepted = result(graph("accepted"));
        when(scenario.compiler.compile(scenario.chat, USER, scenario.plan)).thenReturn(result(rejected));
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class))).thenReturn(malformed, accepted);

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.graph()).isEqualTo(accepted.graph());
        assertThat(actual.degradedCompilation()).isFalse();
        org.mockito.ArgumentCaptor<String> correction = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<TaskGraph> rejectedGraph = org.mockito.ArgumentCaptor.forClass(TaskGraph.class);
        verify(scenario.compiler, times(2)).compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                correction.capture(), anyList(), rejectedGraph.capture());
        assertThat(correction.getAllValues().get(1)).contains("MODEL_ERROR_RECOVERY");
        assertThat(correction.getAllValues().get(1)).contains("missing command receipt");
        assertThat(rejectedGraph.getAllValues()).allSatisfy(graph ->
                assertThat(graph.byId("initial")).isNotNull());
        verify(scenario.validator, times(2)).validate(any(TaskGraph.class), any(TaskPlan.class),
                any(Goal.class), any(TaskIntent.class));
    }

    @Test
    void repeatedTransientCompilationFailuresExhaustOnlyTheConfiguredRetryBudget() {
        Scenario scenario = new Scenario(2);
        PlanValidationReport initial = invalid("missing command receipt");
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(initial);
        when(scenario.compiler.compile(scenario.chat, USER, scenario.plan)).thenReturn(result(graph("initial")));
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class)))
                .thenReturn(failedCompile(GoalCompiler.CompilationSource.MODEL_ERROR),
                        failedCompile(GoalCompiler.CompilationSource.MODEL_ERROR));

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.graph().isEmpty()).isTrue();
        assertThat(actual.source()).isEqualTo(GoalCompiler.CompilationSource.VALIDATION_ERROR);
        assertThat(actual.fallbackReason()).contains("retries=2/2", "missing command receipt",
                "transientCompilationFailures=2");
        verify(scenario.compiler, times(2)).compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class));
        verify(scenario.validator, times(1)).validate(any(TaskGraph.class), any(TaskPlan.class),
                any(Goal.class), any(TaskIntent.class));
    }

    @Test
    void modelEmptyIsNotTreatedAsTransientSyntaxFailureOrAccepted() {
        Scenario scenario = new Scenario(4);
        PlanValidationReport initial = invalid("missing command receipt");
        when(scenario.validator.validate(any(TaskGraph.class), any(TaskPlan.class), any(Goal.class), any(TaskIntent.class)))
                .thenReturn(initial, invalid("empty candidate"));
        when(scenario.compiler.compile(scenario.chat, USER, scenario.plan)).thenReturn(result(graph("initial")));
        when(scenario.compiler.compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class)))
                .thenReturn(failedCompile(GoalCompiler.CompilationSource.MODEL_EMPTY));

        GoalCompiler.CompileResult actual = scenario.compile();

        assertThat(actual.graph().isEmpty()).isTrue();
        assertThat(actual.source()).isEqualTo(GoalCompiler.CompilationSource.VALIDATION_ERROR);
        assertThat(actual.fallbackReason()).contains("missing command receipt");
        verify(scenario.compiler, times(1)).compileWithCorrection(eq(scenario.chat), eq(USER), eq(scenario.plan),
                anyString(), anyList(), any(TaskGraph.class));
    }

    private final class Scenario {
        final PlannerProperties properties = new PlannerProperties();
        final GoalCompiler compiler = mock(GoalCompiler.class);
        final PlanValidator validator = mock(PlanValidator.class);
        final ChatModel chat = mock(ChatModel.class);
        final NodeExecutor executor = mock(NodeExecutor.class);
        final String userMessage;
        final TaskPlan plan;
        final PlanningLoop loop;

        Scenario(int retries) { this(retries, USER); }

        Scenario(int retries, String userMessage) {
            this.userMessage = userMessage;
            this.plan = TaskPlan.of(userMessage);
            properties.setMaxReplanRetries(retries);
            PlannerStateStore states = new PlannerStateStore();
            PlannerMetrics metrics = new PlannerMetrics();
            loop = new PlanningLoop(properties, compiler, validator, states,
                    mock(GraphScheduler.class), mock(ToolRouter.class),
                    new StepEvaluator(properties, metrics, null),
                    new RecoveryEngine(states, new CapabilityRegistry(new ToolRegistry()), properties),
                    new TodoStateProjector(new TaskTodoStore(temp.resolve("todos-" + retries).toString())),
                    executor, metrics, (session, fence) -> true, mock(ToolSuccessStats.class));
        }

        GoalCompiler.CompileResult compile() {
            return ReflectionTestUtils.invokeMethod(loop, "compileAndValidate", chat, userMessage, plan,
                    List.of(), null, 0);
        }
    }

    private static GoalCompiler.CompileResult explicitResult(String id, boolean inventedBan) {
        List<String> constraints = inventedBan ? List.of(INVENTED_BAN) : List.of();
        Goal goal = new Goal("explicit-goal", "计算 product 结果", "", "数据分析", Map.of(),
                constraints, List.of(EXPLICIT_COMMAND));
        TaskIntent intent = new TaskIntent(goal.objective(),
                List.of(new TaskIntent.Deliverable("计算结果", "answer", "", true)), List.of(),
                constraints, List.of(), List.of(), false, "");
        TaskNode node = new TaskNode(id, "计算结果", "compute", List.of(), List.of(), List.of("计算结果"),
                TaskNodeStatus.PENDING, 50, DoneWhen.command(EXPLICIT_COMMAND).withChecks(constraints), "sandbox_exec",
                Map.of("command", EXPLICIT_COMMAND, "candidate", MODEL_CANDIDATE),
                "", List.of(), "", 0, "");
        return new GoalCompiler.CompileResult(goal, new TaskGraph(List.of(node)), false,
                GoalCompiler.CompilationSource.MODEL, "", intent);
    }

    private static PlanValidationReport invalid(String... messages) {
        return new PlanValidationReport(java.util.Arrays.stream(messages).map(message ->
                new PlanValidationReport.ValidationError(PlanValidationReport.ValidationError.Type.GENERAL,
                        null, message, "correct it")).toList(), List.of());
    }

    private static PlanValidationReport valid() { return new PlanValidationReport(List.of(), List.of()); }

    private static GoalCompiler.CompileResult result(TaskGraph graph) {
        Goal goal = new Goal("goal", USER, "", "qa", Map.of(), List.of(), List.of());
        TaskIntent intent = new TaskIntent(USER, List.of(), List.of(), List.of(), List.of(), List.of(), false, "");
        return new GoalCompiler.CompileResult(goal, graph, false, GoalCompiler.CompilationSource.MODEL, "", intent);
    }

    private static GoalCompiler.CompileResult failedCompile(GoalCompiler.CompilationSource source) {
        Goal goal = new Goal("goal", USER, "", "qa", Map.of(), List.of(), List.of());
        TaskIntent intent = new TaskIntent(USER, List.of(), List.of(), List.of(), List.of(), List.of(), false, "");
        return new GoalCompiler.CompileResult(goal, new TaskGraph(List.of()), true, source,
                "MODEL_ERROR: correction compile returned no valid graph", intent);
    }

    private static TaskGraph graph(String id) {
        return new TaskGraph(List.of(new TaskNode(id, "Verified result", "qa", List.of(), List.of(),
                List.of("result"), TaskNodeStatus.PENDING, 50, DoneWhen.note(), "", "", 0, "")));
    }

}
