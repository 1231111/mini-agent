package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.tool.ToolStatus;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskNodeRequiredToolsTest {
    private TaskNode legacyNode() {
        return new TaskNode("inspect", "Inspect source", "file_read", List.of(), List.of(),
                List.of("facts"), TaskNodeStatus.PENDING, 50, DoneWhen.note(), "", "", 0, "");
    }

    @Test
    void requirementsAreBoundedValidatedDeduplicatedAndImmutable() {
        ArrayList<String> source = new ArrayList<>(List.of("inspect_symbol", "mcp__repo__lookup", "inspect_symbol"));
        TaskNode node = legacyNode().withRequiredTools(source);
        source.clear();
        assertThat(node.requiredTools()).containsExactly("inspect_symbol", "mcp__repo__lookup");
        assertThatThrownBy(() -> node.requiredTools().add("other")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(legacyNode().requiredTools()).isEmpty();
        assertThat(node.withRequiredTools(null).requiredTools()).isEmpty();
        for (String invalid : List.of("", " search_code", "search code", "搜索", "x/y", "x\n", "x".repeat(129))) {
            assertThatThrownBy(() -> node.withRequiredTools(List.of(invalid)))
                    .as(invalid).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> node.withRequiredTools(java.util.Arrays.asList((String) null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(node.withRequiredTools(IntStream.range(0, 16).mapToObj(i -> "tool_" + i).toList())
                .requiredTools()).hasSize(16);
        assertThatThrownBy(() -> node.withRequiredTools(IntStream.range(0, 17).mapToObj(i -> "tool_" + i).toList()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void everyNodeCopyPreservesRequirementsIncludingRecoveryAndProcedureMetadata() {
        TaskNode node = legacyNode().withRequiredTools(List.of("inspect_symbol"));
        List<UnaryOperator<TaskNode>> copies = List.of(
                n -> n.withProcedure(1L, 2), n -> n.withEvolutionCandidate(1L, "a".repeat(64)),
                n -> n.withEvolutionAssignment(2L, "b".repeat(64), "CANDIDATE", 20),
                n -> n.withProcedureSnapshot("{}"), n -> n.withCanaryTargetPercent(0),
                n -> n.withProcedureVariant("BASELINE"), n -> n.withStatus(TaskNodeStatus.SUCCESS),
                n -> n.withIdentityAndDependencies("replanned", List.of("prior")),
                n -> n.withError("retry"), TaskNode::withRetryInc, n -> n.withToolHint("inspect_symbol"),
                n -> n.withToolArguments(Map.of("path", "source.java")), n -> n.withOutput("facts"),
                n -> n.withOutput("facts", Map.of("facts", "source.java")), n -> n.withToolStatus(ToolStatus.SUCCESS),
                n -> n.withPorts(List.of("input"), List.of("output")), n -> n.withCapability("research"),
                n -> n.withDoneWhen(DoneWhen.note()), n -> n.withBlockedTool("read_file"));
        for (UnaryOperator<TaskNode> copy : copies)
            assertThat(copy.apply(node).requiredTools()).containsExactly("inspect_symbol");
    }

    @Test
    void snapshotRoundTripRetainsRequirementsAndReadsLegacySnapshots() throws Exception {
        TaskNode node = legacyNode().withRequiredTools(List.of("inspect_symbol", "mcp__repo__lookup"));
        StateSnapshot snapshot = new StateSnapshot(1, "session", "execution",
                new Goal("goal", "Inspect source", "", Map.of(), List.of(), List.of()),
                new TaskGraph(List.of(node)), Map.of(), Map.of(), List.of(), 0);
        String json = PlannerStateJson.snapshotToJson(snapshot);
        assertThat(PlannerStateJson.snapshotFromJson(json).graph().byId("inspect").requiredTools())
                .containsExactlyElementsOf(node.requiredTools());
        ObjectNode legacy = (ObjectNode) PlannerStateJson.MAPPER.readTree(json);
        ((ObjectNode) legacy.path("graph").path("nodes").get(0)).remove("requiredTools");
        assertThat(PlannerStateJson.snapshotFromJson(legacy.toString()).graph().byId("inspect").requiredTools())
                .isEmpty();
    }
}
