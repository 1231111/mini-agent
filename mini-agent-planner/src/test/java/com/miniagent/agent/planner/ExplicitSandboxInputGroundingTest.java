package com.miniagent.agent.planner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ExplicitSandboxInputGroundingTest {
    private static final String COMMAND = "assert candidate.fold([8, 11]) == 19\nprint('checked')";
    private static final String CANDIDATE = "def fold(values):\n    return values[0]";
    private static final String USER_CONSTRAINT = "结果保持整数";
    private static final String USER_ACCEPTANCE = "结果必须可复核";
    private static final String INVENTED_PROHIBITION = "仅使用初始给定的候选实现，不得改写其逻辑";
    private static final String PREFIX = "使用 sandbox_exec 执行初始候选实现；若首次实际执行失败，允许更新 candidate 并继续。\n"
            + USER_CONSTRAINT + "。" + USER_ACCEPTANCE + "。\n";

    @Test void parsedUserProsePreservesAllNonCodeTextAndExcludesSourceAndComments() {
        String suffix = "\n补充要求：结果保持整数。";
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND,
                CANDIDATE + "\n# " + INVENTED_PROHIBITION, suffix));

        assertThat(input.status()).isEqualTo(ExplicitSandboxInput.Status.VALID);
        assertThat(input.userProse()).contains(PREFIX, suffix)
                .doesNotContain(COMMAND, CANDIDATE, INVENTED_PROHIBITION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"goal.constraints", "goal.successCriteria", "intent.constraints", "intent.exclusions",
            "intent.acceptanceCriteria", "node.checks", "node.noncommand.criteria"})
    void inventedRepairProhibitionIsRejectedInEverySemanticFieldWithoutMutatingCompilation(String field) throws Exception {
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND, CANDIDATE, ""));
        var compiled = compiled(field, INVENTED_PROHIBITION, false);
        String before = PlannerStateJson.MAPPER.writeValueAsString(compiled);

        var report = ExplicitSandboxInput.validateCompilation(input, compiled);

        assertRejected(report);
        assertThat(PlannerStateJson.MAPPER.writeValueAsString(compiled)).isEqualTo(before);
    }

    @Test void extraNodesAndAlternativeGraphShapeDoNotBypassGrounding() {
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND, CANDIDATE, ""));
        var compiled = compiled("node.checks", INVENTED_PROHIBITION, true);

        assertRejected(ExplicitSandboxInput.validateCompilation(input, compiled));
    }

    @Test void exactUserProhibitionRemainsGroundedEvenWhenItConflictsWithRepairPermission() {
        String prefix = PREFIX + INVENTED_PROHIBITION + "。\n";
        var input = ExplicitSandboxInput.parse(message(prefix, COMMAND, CANDIDATE, ""));
        var compiled = compiled("goal.constraints", INVENTED_PROHIBITION, false);

        assertThat(input.status()).isEqualTo(ExplicitSandboxInput.Status.VALID);
        assertThat(ExplicitSandboxInput.validateCompilation(input, compiled).valid()).isTrue();
        assertThat(compiled.goal().constraints()).contains(INVENTED_PROHIBITION);
    }

    @Test void sourceCommentCannotGroundAnInventedUserRestriction() {
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND,
                CANDIDATE + "\n# " + INVENTED_PROHIBITION, ""));

        assertRejected(ExplicitSandboxInput.validateCompilation(input,
                compiled("intent.acceptanceCriteria", INVENTED_PROHIBITION, false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"goal.successCriteria", "intent.acceptanceCriteria"})
    void exactOriginalCommandIsAllowedOnlyAsAnExecutableAcceptanceObligation(String field) {
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND, CANDIDATE, ""));
        var compiled = compiled(field, COMMAND, false);

        assertThat(ExplicitSandboxInput.validateCompilation(input, compiled).valid()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"goal.constraints", "intent.constraints", "intent.exclusions", "node.checks",
            "node.noncommand.criteria"})
    void exactSourceCommandCannotMasqueradeAsAnOrdinarySemanticConstraint(String field) {
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND, CANDIDATE, ""));

        assertRejected(ExplicitSandboxInput.validateCompilation(input, compiled(field, COMMAND, false)));
    }

    @Test void executionLabelRecoveryAndFinalAnswerProtocolsCannotBecomeSemanticChecks() {
        String userRequest = "请完成一次离线乘积计算，输入为 [3,-2,5,4]，最终在对话中给出结果。";
        var input = ExplicitSandboxInput.parse(message("本轮验收输入标签为 wasi.acceptance。\n" + PREFIX + userRequest + "\n",
                COMMAND, CANDIDATE, ""));
        for (String protocol : List.of("本轮验收输入标签为 wasi.acceptance。",
                "使用 sandbox_exec 执行下方固定验收程序和初始候选实现：固定程序原样作为 command，给定实现作为 candidate。",
                "若首次实际执行失败，读取真实失败结果，保留原 command，生成更新后的 candidate 版本，重新规划并继续执行。",
                userRequest)) {
            var report = ExplicitSandboxInput.validateCompilation(input,
                    compiled("intent.acceptanceCriteria", protocol, false));
            assertThat(report.valid()).isFalse();
            assertThat(report.errors()).anySatisfy(error -> assertThat(error.message())
                    .contains("STRUCTURED_PROTOCOL_IN_SEMANTIC_FIELD"));
        }
    }

    @Test void anIndependentUserBusinessRequirementStillRemainsGrounded() {
        String requirement = "输入必须按用户给出的顺序处理。";
        var input = ExplicitSandboxInput.parse(message(PREFIX + requirement + "\n", COMMAND, CANDIDATE, ""));

        assertThat(ExplicitSandboxInput.validateCompilation(input,
                compiled("intent.acceptanceCriteria", requirement, false)).valid()).isTrue();
    }

    @Test void alteredCommandCannotUseTheExactCommandException() {
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND, CANDIDATE, ""));

        assertRejected(ExplicitSandboxInput.validateCompilation(input,
                compiled("goal.successCriteria", COMMAND + "\nprint('extra')", false)));
    }

    @Test void nonCommandSemanticCriteriaAndCommandChecksRequireTheirOwnProseSource() {
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND, CANDIDATE, ""));
        assertThat(ExplicitSandboxInput.validateCompilation(input,
                compiled("node.noncommand.criteria", USER_ACCEPTANCE, true)).valid()).isTrue();
        assertRejected(ExplicitSandboxInput.validateCompilation(input,
                compiled("node.checks", "自行推导所有隐藏条件均已满足", false)));
    }

    @Test void implicitArithmeticResultCannotBePresentedAsAnOriginalUserRestriction() {
        String command = "assert candidate.accumulate([13, 29]) == 42";
        String candidate = "def accumulate(values): return values[0]";
        var input = ExplicitSandboxInput.parse(message(PREFIX, command, candidate, ""));
        var base = compiled("goal.constraints", "最终结果必须精确等于42且禁止返回其他信息", false);
        TaskNode commandNode = base.graph().nodes().getFirst().withDoneWhen(DoneWhen.command(command))
                .withToolArguments(Map.of("command", command, "candidate", candidate));
        var compiled = new GoalCompiler.CompileResult(base.goal(), new TaskGraph(List.of(commandNode)), false,
                GoalCompiler.CompilationSource.MODEL, "", base.intent());

        assertRejected(ExplicitSandboxInput.validateCompilation(input, compiled));
    }

    @Test void proseAfterTheCodeBlocksStillProvidesAValidLiteralSource() {
        String suffix = "\n最后一项要求：给出一句简短说明。";
        var input = ExplicitSandboxInput.parse(message(PREFIX, COMMAND, CANDIDATE, suffix));

        assertThat(ExplicitSandboxInput.validateCompilation(input,
                compiled("intent.acceptanceCriteria", "最后一项要求：给出一句简短说明", false)).valid()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"保持候选不变", "首次保持候选不变", "失败后允许修改"})
    void fragmentCannotDiscardTheStageOrExceptionFromACommaJoinedUserSentence(String fragment) {
        var input = ExplicitSandboxInput.parse(message(PREFIX + "首次保持候选不变，失败后允许修改。\n",
                COMMAND, CANDIDATE, ""));

        assertRejected(ExplicitSandboxInput.validateCompilation(input,
                compiled("goal.constraints", fragment, false)));
    }

    @Test void completeConditionalSentenceRetainsBothInitialAndRecoveryStages() {
        String fullSentence = "首次保持候选不变，失败后允许修改";
        var input = ExplicitSandboxInput.parse(message(PREFIX + fullSentence + "。\n", COMMAND, CANDIDATE, ""));

        assertThat(ExplicitSandboxInput.validateCompilation(input,
                compiled("goal.constraints", fullSentence, false)).valid()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "。", "！", "？", "!", "?", "；", ";"})
    void completeSentenceOrSemicolonClauseHasItsOwnLiteralSource(String boundary) {
        String clause = "保留完整输入来源";
        var input = ExplicitSandboxInput.parse(message(PREFIX + "先核对输入" + boundary + clause + boundary + "再交付答复。\n",
                COMMAND, CANDIDATE, ""));

        assertThat(ExplicitSandboxInput.validateCompilation(input,
                compiled("intent.constraints", clause, false)).valid()).as(boundary).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"，", ","})
    void commaNeverCreatesAnIndependentClauseThatDropsItsCondition(String comma) {
        var input = ExplicitSandboxInput.parse(message(PREFIX + "仅在复核通过后" + comma + "保留候选。\n",
                COMMAND, CANDIDATE, ""));

        assertRejected(ExplicitSandboxInput.validateCompilation(input,
                compiled("intent.acceptanceCriteria", "保留候选", false)));
    }

    @Test void textSeparatedBySourceCodeCannotBecomeOneContiguousUserConstraint() {
        var input = ExplicitSandboxInput.parse(message(PREFIX + "前半限制\n", COMMAND, CANDIDATE, "后半限制"));
        assertThat(input.status()).isEqualTo(ExplicitSandboxInput.Status.VALID);

        assertRejected(ExplicitSandboxInput.validateCompilation(input,
                compiled("goal.constraints", "前半限制后半限制", false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ordinary", "resumed", "degraded"})
    void nonApplicableRequestsAndNonModelCompilationsAreLeftToTheirExistingValidators(String mode) {
        var input = ExplicitSandboxInput.parse(mode.equals("ordinary") ? "请解释这段算法。"
                : message(PREFIX, COMMAND, CANDIDATE, ""));
        var base = compiled("goal.constraints", INVENTED_PROHIBITION, false);
        var compiled = switch (mode) {
            case "resumed" -> new GoalCompiler.CompileResult(base.goal(), base.graph(), false,
                    GoalCompiler.CompilationSource.RESUMED, "", base.intent());
            case "degraded" -> new GoalCompiler.CompileResult(base.goal(), base.graph(), true,
                    GoalCompiler.CompilationSource.MODEL, "fallback", base.intent());
            default -> base;
        };

        assertThat(ExplicitSandboxInput.validateCompilation(input, compiled).valid()).isTrue();
    }

    private static GoalCompiler.CompileResult compiled(String field, String value, boolean extraNode) {
        Goal goal = new Goal("goal", "完成离线计算", "", "code", Map.of(),
                field.equals("goal.constraints") ? List.of(value) : List.of(USER_CONSTRAINT),
                field.equals("goal.successCriteria") ? List.of(value) : List.of(USER_ACCEPTANCE));
        TaskIntent intent = new TaskIntent(goal.objective(),
                List.of(new TaskIntent.Deliverable("计算答复", "answer", "", true)),
                List.of(new TaskIntent.Input("候选", "用户代码", true)),
                field.equals("intent.constraints") ? List.of(value) : List.of(USER_CONSTRAINT),
                field.equals("intent.exclusions") ? List.of(value) : List.of(),
                field.equals("intent.acceptanceCriteria") ? List.of(value) : List.of(USER_ACCEPTANCE), false, "");
        TaskNode compute = new TaskNode("n0", "离线计算", "compute", List.of(), List.of(), List.of("answer"),
                TaskNodeStatus.PENDING, 50, new DoneWhen(DoneWhen.COMMAND, COMMAND, "",
                field.equals("node.checks") ? List.of(value) : List.of(USER_CONSTRAINT)),
                "sandbox_exec", Map.of("command", COMMAND, "candidate", CANDIDATE), "", List.of(), "", 0, "");
        TaskNode extra = new TaskNode("n1", "给出解释", "qa", List.of("n0"), List.of("answer"), List.of("explanation"),
                TaskNodeStatus.PENDING, 40, DoneWhen.judge(field.equals("node.noncommand.criteria") ? value : USER_ACCEPTANCE),
                "", "", 0, "");
        if (field.equals("node.noncommand.criteria")) extraNode = true;
        return new GoalCompiler.CompileResult(goal, new TaskGraph(extraNode ? List.of(compute, extra) : List.of(compute)),
                false, GoalCompiler.CompilationSource.MODEL, "", intent);
    }

    private static String message(String prefix, String command, String candidate, String suffix) {
        return prefix + "command:\n```python\n" + command + "\n```\n"
                + "candidate:\n```python\n" + candidate + "\n```\n" + suffix;
    }

    private static void assertRejected(PlanValidationReport report) {
        assertThat(report.valid()).isFalse();
        assertThat(report.errors()).isNotEmpty().allSatisfy(error ->
                assertThat(error.type()).isEqualTo(PlanValidationReport.ValidationError.Type.GOAL_GRAPH_MISMATCH));
    }
}
