package com.miniagent.agent.planner;

import com.miniagent.agent.task.TaskPlan;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ComputePlanContractTest {
    private static final String COMMAND = "assert candidate.add(2, 3) == 5";

    @Test
    void inlineComputationHasExactCommandAcceptanceWithoutWorkspaceArtifacts() {
        var report = validate(DoneWhen.command(COMMAND), "sandbox_exec", Map.of(
                "command", COMMAND, "candidate", "def add(a,b): return a+b"));
        assertThat(report.valid()).as(report.summary()).isTrue();
    }

    @Test
    void proseSuccessHostHintPathsAndMismatchedCommandsCannotPassComputeContract() {
        for (var test : List.of(
                new Case(DoneWhen.note(), "", Map.of()),
                new Case(DoneWhen.command(COMMAND), "exec_command", Map.of()),
                new Case(DoneWhen.command(COMMAND), "sandbox_exec", Map.of("path", "source.py")),
                new Case(DoneWhen.command(COMMAND), "sandbox_exec", Map.of("command", "print('passed')")))) {
            var report = validate(test.done(), test.hint(), test.arguments());
            assertThat(report.errors()).anySatisfy(error ->
                    assertThat(error.message()).contains("compute 需要固定"));
        }
    }

    private PlanValidationReport validate(DoneWhen done, String hint, Map<String, Object> arguments) {
        var node = new TaskNode("calculate", "加法计算结果", "compute", List.of(), List.of(),
                List.of("计算结果"), TaskNodeStatus.PENDING, 50, done, hint, arguments,
                "", List.of(), "", 0, "");
        return new PlanValidator().validate(new TaskGraph(List.of(node)),
                TaskPlan.of("计算并返回加法结果").withArtifactDeliveryRequested(false), null, null);
    }

    private record Case(DoneWhen done, String hint, Map<String, Object> arguments) { }
}
