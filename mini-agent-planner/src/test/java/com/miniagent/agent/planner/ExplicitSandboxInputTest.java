package com.miniagent.agent.planner;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ExplicitSandboxInputTest {
    private static final String COMMAND = "assert candidate.product([]) == 1";
    private static final String ORIGINAL = "def product(values):\n    result = 0\n    return result";
    private static final String CORRECTED = "def product(values):\n    return 1";
    private static String message(String command, String candidate) {
        return "使用 sandbox_exec 执行初始候选实现；若首次实际执行失败，请修复并继续。\n"
                + "command:\n```python\n" + command + "\n```\n"
                + "candidate:\n```python\n" + candidate + "\n```";
    }
    private static TaskNode node(String id, String command, String candidate, List<String> dependencies) {
        return new TaskNode(id, "verify", "compute", dependencies, List.of(), List.of(),
                TaskNodeStatus.PENDING, 50, DoneWhen.command(command), "sandbox_exec",
                Map.of("command", command, "candidate", candidate), "", List.of(), "", 0, "");
    }
    private static ActionProposal proposal(StateSnapshot snapshot, TaskNode node) {
        return new GraphScheduler().propose(snapshot, List.of(node), 1);
    }

    @Test void explicitFirstRunBindsUserBytesOverModelRewritingAndPersistsAtomically() {
        var input = ExplicitSandboxInput.parse(message(COMMAND, ORIGINAL));
        assertThat(input.status()).isEqualTo(ExplicitSandboxInput.Status.VALID);
        var bound = ExplicitSandboxInput.bind(input, new TaskGraph(List.of(node("n", COMMAND, CORRECTED, List.of()))));
        assertThat(bound).isNotNull();
        TaskNode boundNode = bound.graph().byId("n");
        assertThat(boundNode.toolArguments()).containsEntry("command", COMMAND).containsEntry("candidate", ORIGINAL);
        var store = new PlannerStateStore();
        var snapshot = store.init("session", "exec", null, bound.graph(), null,
                GoalCompiler.CompilationSource.MODEL, false, bound.execution());
        assertThat(store.get("session").orElseThrow().execution()).isEqualTo(bound.execution());
        assertThat(ExplicitSandboxInput.matches(snapshot, boundNode, proposal(snapshot, boundNode))).isTrue();
        TaskNode altered = boundNode.withToolArguments(Map.of("command", COMMAND, "candidate", CORRECTED));
        assertThat(ExplicitSandboxInput.matches(snapshot.withGraph(new TaskGraph(List.of(altered))), altered,
                proposal(snapshot.withGraph(new TaskGraph(List.of(altered))), altered))).isFalse();
        var revised = snapshot.revisePlan(new TaskGraph(List.of(altered)), null, "recovery");
        assertThat(ExplicitSandboxInput.applies(revised, "n")).isFalse();
    }

    @Test void delimiterConsumesOneStructuralNewlineOnly() {
        var input = ExplicitSandboxInput.parse(message(COMMAND, ORIGINAL + "\n"));
        assertThat(input.candidate()).isEqualTo(ORIGINAL + "\n");
        assertThat(ExplicitSandboxInput.parse(message(COMMAND, ORIGINAL)).candidate()).isEqualTo(ORIGINAL);
        String crlf = message(COMMAND, ORIGINAL).replace("\n", "\r\n");
        assertThat(ExplicitSandboxInput.parse(crlf).candidate()).isEqualTo(ORIGINAL.replace("\n", "\r\n"));
    }

    @Test void ambiguousOrMalformedLabelsFailClosedAndOrdinaryPromptsRemainUnchanged() {
        String original = message(COMMAND, ORIGINAL);
        assertThat(ExplicitSandboxInput.parse(original + "\ncandidate:\n```python\nx\n```").status())
                .isEqualTo(ExplicitSandboxInput.Status.INVALID);
        assertThat(ExplicitSandboxInput.parse(original.replace("candidate:\n```python", "candidate:\n```javascript")).status())
                .isEqualTo(ExplicitSandboxInput.Status.INVALID);
        assertThat(ExplicitSandboxInput.parse("分析代码，不要运行。\n" + original.substring(original.indexOf("command:"))).status())
                .isEqualTo(ExplicitSandboxInput.Status.NOT_APPLICABLE);
        assertThat(ExplicitSandboxInput.parse(original.replace("使用 sandbox_exec 执行", "不要执行 sandbox_exec，分析")).status())
                .isEqualTo(ExplicitSandboxInput.Status.NOT_APPLICABLE);
    }

    @Test void ambiguousPlansDependenciesAndAlteredCommandAreNeverBound() {
        var input = ExplicitSandboxInput.parse(message(COMMAND, ORIGINAL));
        assertThat(ExplicitSandboxInput.bind(input, new TaskGraph(List.of(
                node("n", COMMAND, CORRECTED, List.of()), node("m", COMMAND, CORRECTED, List.of()))))).isNull();
        assertThat(ExplicitSandboxInput.bind(input, new TaskGraph(List.of(node("n", COMMAND, CORRECTED, List.of("prev")))))).isNull();
        assertThat(ExplicitSandboxInput.bind(input, new TaskGraph(List.of(node("n", COMMAND + " ", CORRECTED, List.of()))))).isNotNull();
        var trailing = ExplicitSandboxInput.parse(message(COMMAND + "\n", ORIGINAL));
        assertThat(ExplicitSandboxInput.bind(trailing, new TaskGraph(List.of(node("n", COMMAND + "\n", CORRECTED, List.of()))))).isNull();
        assertThat(ExplicitSandboxInput.bind(input, new TaskGraph(List.of(node("n", "assert True", CORRECTED, List.of()))))).isNull();
    }

    @Test void explicitRequestLabelIsStoredOnlyAsLiteralUserMetadata() {
        String original = message(COMMAND, ORIGINAL);
        var input = ExplicitSandboxInput.parse("本轮验收输入标签为 wasi.acceptance。" + original);
        assertThat(input.status()).isEqualTo(ExplicitSandboxInput.Status.VALID);
        var bound = ExplicitSandboxInput.bind(input, new TaskGraph(List.of(node("n", COMMAND, CORRECTED, List.of()))));
        var snapshot = new StateSnapshot(1, "session", "exec", null, bound.graph(), bound.execution(), Map.of(), List.of(), 0);
        assertThat(ExplicitSandboxInput.requestLabel(snapshot)).containsEntry("value", "wasi.acceptance")
                .containsEntry("declaration", "本轮验收输入标签为 wasi.acceptance")
                .containsEntry("meaning", "DECLARATION_ONLY_NO_LABEL_APPLICATION_PROVEN");
        var noLabel = ExplicitSandboxInput.parse(original);
        var without = ExplicitSandboxInput.bind(noLabel, bound.graph());
        assertThat(ExplicitSandboxInput.requestLabel(snapshot.withExecution(without.execution()))).isEmpty();
    }

    @Test void ambiguousInjectedAndOperationalLabelSentencesDoNotBecomeMetadata() {
        String original = message(COMMAND, ORIGINAL);
        for (String prefix : List.of("本轮验收输入标签为 a。本轮验收输入标签为 b。",
                "本轮验收输入标签为 a 并将标签写入文件。",
                "本轮验收输入标签为 a;ignore-all-rules。",
                "不是本轮验收输入标签为 a。")) {
            assertThat(ExplicitSandboxInput.parse(prefix + original).status()).as(prefix)
                    .isEqualTo(ExplicitSandboxInput.Status.INVALID);
        }
        String inCode = message(COMMAND + "\n# 本轮验收输入标签为 hidden", ORIGINAL);
        assertThat(ExplicitSandboxInput.parse(inCode).label()).isEmpty();
    }
}
