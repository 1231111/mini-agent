package com.miniagent.agent.planner;

import com.miniagent.agent.task.TaskPlan;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ExplicitSandboxCriteriaCoverageTest {
    private static final String COMMAND = "assert candidate.value() == 7";
    private static final String ORIGINAL = "def value(): return 0";
    private static final String REPAIRED = "def value(): return 7";

    @Test void normalizationCopiesAllFourObligationSourcesAndBindsOnlyInitialUserBytes() {
        Goal goal = goal(List.of("目标约束原文"), List.of("目标成功原文"));
        TaskIntent intent = intent(List.of("意图约束原文"), List.of("意图验收原文"));
        TaskNode original = node(REPAIRED).withDoneWhen(DoneWhen.command(COMMAND).withChecks(List.of("已有检查")));
        var compiled = compilation(goal, intent, new TaskGraph(List.of(original)));

        var normalized = ExplicitSandboxInput.normalizeCompilation(input(), compiled);

        assertThat(normalized.goal()).isSameAs(goal);
        assertThat(normalized.intent()).isSameAs(intent);
        assertThat(normalized.source()).isEqualTo(compiled.source());
        TaskNode actual = normalized.graph().nodes().getFirst();
        assertThat(actual.doneWhen().criteria()).isEqualTo(COMMAND);
        assertThat(actual.doneWhen().checks()).containsExactly("已有检查", "目标成功原文", "目标约束原文", "意图约束原文", "意图验收原文");
        assertThat(actual.toolArguments()).containsEntry("command", COMMAND).containsEntry("candidate", ORIGINAL)
                .containsEntry("timeout", 30).containsEntry("description", "unchanged");
        assertThat(actual.outputs()).isEqualTo(original.outputs());
        assertThat(actual.inputs()).isEqualTo(original.inputs());
        assertThat(actual.toolHint()).isEqualTo(original.toolHint());
        assertThat(new IntentGraphValidator().validate(intent, normalized.graph()).valid()).isTrue();
        assertThat(new PlanValidator().validate(normalized.graph(), TaskPlan.of("计算结果").withArtifactDeliveryRequested(false), goal, intent).valid()).isTrue();
        assertThat(ExplicitSandboxInput.normalizeCompilation(input(), normalized)).isSameAs(normalized);
    }

    @Test void recoveryCoverageRetainsRepairedCandidatePortsAndOriginalGoalIntentText() {
        Goal goal = goal(List.of("保持原 command"), List.of("用户原始成功条件"));
        TaskIntent intent = intent(List.of("成功后才交付"), List.of("用户原始成功条件"));
        TaskNode repaired = node(REPAIRED).withDoneWhen(DoneWhen.command(COMMAND).withChecks(List.of("修复模型新增条件")));
        TaskGraph graph = new TaskGraph(List.of(repaired));

        TaskGraph covered = ExplicitSandboxInput.coverCriteria(graph, goal, intent);

        assertThat(covered.nodes().getFirst().toolArguments()).isEqualTo(repaired.toolArguments());
        assertThat(covered.nodes().getFirst().outputs()).containsExactly("计算结果");
        assertThat(covered.nodes().getFirst().doneWhen().checks()).containsExactly(
                "修复模型新增条件", "用户原始成功条件", "保持原 command", "成功后才交付");
        assertThat(ExplicitSandboxInput.coverCriteria(covered, goal, intent)).isSameAs(covered);
    }

    @Test void exactCoveredConditionsAreNotDuplicatedAndInternalWhitespaceIsPreserved() {
        String requirement = "原文 A  B\n第二行";
        Goal goal = goal(List.of(requirement), List.of(COMMAND));
        TaskIntent intent = intent(List.of(requirement), List.of("already checked"));
        TaskGraph graph = new TaskGraph(List.of(node(REPAIRED).withDoneWhen(
                DoneWhen.command(COMMAND).withChecks(List.of("already checked")))));
        TaskGraph covered = ExplicitSandboxInput.coverCriteria(graph, goal, intent);
        assertThat(covered.nodes().getFirst().doneWhen().checks()).containsExactly("already checked", requirement);
        assertThat(covered.nodes().getFirst().doneWhen().criteria()).isEqualTo(COMMAND);
    }

    @Test void invalidAmbiguousNonConversationalAndClarificationPlansRemainUntouched() {
        Goal goal = goal(List.of("约束"), List.of("成功"));
        TaskIntent intent = intent(List.of(), List.of());
        TaskGraph single = new TaskGraph(List.of(node(REPAIRED)));
        var compiled = compilation(goal, intent, single);
        assertThat(ExplicitSandboxInput.normalizeCompilation(ExplicitSandboxInput.parse("普通请求"), compiled)).isSameAs(compiled);
        var mismatched = compilation(goal, intent, new TaskGraph(List.of(node(REPAIRED)
                .withToolArguments(Map.of("command", "assert True", "candidate", REPAIRED)))));
        assertThat(ExplicitSandboxInput.normalizeCompilation(input(), mismatched)).isSameAs(mismatched);
        var changedContract = compilation(goal, intent, new TaskGraph(List.of(node(REPAIRED)
                .withDoneWhen(DoneWhen.command("assert True"))
                .withToolArguments(Map.of("command", "assert True", "candidate", REPAIRED)))));
        assertThat(ExplicitSandboxInput.normalizeCompilation(input(), changedContract)).isSameAs(changedContract);
        TaskGraph multiple = new TaskGraph(List.of(node(REPAIRED), node(ORIGINAL).withIdentityAndDependencies("other", List.of())));
        assertThat(ExplicitSandboxInput.coverCriteria(multiple, goal, intent)).isSameAs(multiple);
        TaskGraph dependent = new TaskGraph(List.of(node(REPAIRED).withIdentityAndDependencies("verify", List.of("missing"))));
        assertThat(ExplicitSandboxInput.coverCriteria(dependent, goal, intent)).isSameAs(dependent);
        TaskIntent files = new TaskIntent("计算", List.of(new TaskIntent.Deliverable("文件", "file", "result.txt", true)),
                List.of(), List.of(), List.of(), List.of(), false, "");
        assertThat(ExplicitSandboxInput.coverCriteria(single, goal, files)).isSameAs(single);
        assertThat(ExplicitSandboxInput.coverCriteria(single, goal, TaskIntent.fromGoal(goal))).isSameAs(single);
        TaskIntent uncertain = new TaskIntent(intent.objective(), intent.deliverables(), intent.inputs(),
                intent.constraints(), intent.exclusions(), intent.acceptanceCriteria(), true, "哪一个输入？");
        assertThat(ExplicitSandboxInput.coverCriteria(single, goal, uncertain)).isSameAs(single);
        var degraded = new GoalCompiler.CompileResult(goal, single, true, GoalCompiler.CompilationSource.MODEL_ERROR, "error", intent);
        assertThat(ExplicitSandboxInput.normalizeCompilation(input(), degraded)).isSameAs(degraded);
    }

    @Test void structuralAndInputErrorsStillFailNormalValidationAfterCoverage() {
        Goal goal = goal(List.of("约束"), List.of("成功"));
        TaskIntent missingInput = new TaskIntent("计算", List.of(new TaskIntent.Deliverable("答案", "answer", "", true)),
                List.of(new TaskIntent.Input("缺少的业务输入", "user", true)), List.of("约束"), List.of(), List.of("成功"), false, "");
        TaskGraph graph = new TaskGraph(List.of(node(REPAIRED).withToolArguments(Map.of(
                "command", COMMAND, "candidate", REPAIRED, "path", "not-allowed.txt"))));
        TaskGraph covered = ExplicitSandboxInput.coverCriteria(graph, goal, missingInput);
        assertThat(covered.nodes().getFirst().toolArguments()).containsEntry("path", "not-allowed.txt");
        assertThat(new IntentGraphValidator().validate(missingInput, covered).valid()).isFalse();
        assertThat(new PlanValidator().validate(covered, TaskPlan.of("计算结果").withArtifactDeliveryRequested(false), goal, missingInput).valid()).isFalse();
    }

    @Test void schedulerCompletionCannotBeTurnedIntoASelfDependentNodeCriterion() {
        Goal goal = goal(List.of(), List.of("所有步骤完成后才交付"));
        TaskGraph graph = new TaskGraph(List.of(node(REPAIRED)));
        assertThat(ExplicitSandboxInput.coverCriteria(graph, goal, intent(List.of(), List.of()))).isSameAs(graph);
    }

    private static ExplicitSandboxInput.Input input() {
        return ExplicitSandboxInput.parse("使用 sandbox_exec 执行初始候选实现；若首次实际执行失败，请修复并继续。\n"
                + "command:\n```python\n" + COMMAND + "\n```\ncandidate:\n```python\n" + ORIGINAL + "\n```");
    }
    private static TaskNode node(String candidate) {
        return new TaskNode("verify", "计算结果", "compute", List.of(), List.of(), List.of("计算结果"),
                TaskNodeStatus.PENDING, 50, DoneWhen.command(COMMAND), "sandbox_exec",
                Map.of("command", COMMAND, "candidate", candidate, "timeout", 30, "description", "unchanged"),
                "", List.of(), "", 0, "");
    }
    private static Goal goal(List<String> constraints, List<String> success) {
        return new Goal("goal", "计算结果", "", "数据分析", Map.of(), constraints, success);
    }
    private static TaskIntent intent(List<String> constraints, List<String> acceptance) {
        return new TaskIntent("计算结果", List.of(new TaskIntent.Deliverable("答案", "answer", "", true)),
                List.of(), constraints, List.of(), acceptance, false, "");
    }
    private static GoalCompiler.CompileResult compilation(Goal goal, TaskIntent intent, TaskGraph graph) {
        return new GoalCompiler.CompileResult(goal, graph, false, GoalCompiler.CompilationSource.MODEL, "", intent);
    }
}
