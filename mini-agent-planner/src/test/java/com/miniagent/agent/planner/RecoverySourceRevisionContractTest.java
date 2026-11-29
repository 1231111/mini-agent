package com.miniagent.agent.planner;

import com.miniagent.agent.task.TaskPlan;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Completed file creation is history; fixing its bytes is a new, separately verified revision. */
class RecoverySourceRevisionContractTest {
    private static final String COMMAND = "python -m unittest discover -s tests";

    @Test void uniqueRevisionLabelCanRepairTheSameSourcePathWithoutReopeningItsSuccessfulReceipt() {
        TaskNode written = node("source", "可验证的求解程序", "code", List.of(), List.of("solution.py"),
                TaskNodeStatus.SUCCESS, DoneWhen.file("solution.py"), "write_file", Map.of("path", "solution.py"))
                .withOutput("original source write receipt");
        TaskNode failedTest = node("test", "求解程序满足独立回归用例", "shell", List.of("source"), List.of("test-results"),
                TaskNodeStatus.FAILED, DoneWhen.command(COMMAND), "sandbox_exec", Map.of("command", COMMAND));
        TaskNode deliver = node("deliver", "交付通过验证的程序与结果", "deliver", List.of("test"), List.of("delivery"),
                TaskNodeStatus.PENDING, DoneWhen.note(), "", Map.of());
        Goal goal = new Goal("source-revision", "修复代码并保存 solution.py，通过独立测试后交付", "", "code", Map.of(),
                List.of(), List.of());
        StateSnapshot before = new PlannerStateStore().init("revision-session", "revision-execution", goal,
                new TaskGraph(List.of(written, failedTest, deliver)), TaskIntent.fromGoal(goal));

        TaskNode read = node("read-current", "当前源码内容与哈希核验", "file_read", List.of("source"), List.of("current-source"),
                TaskNodeStatus.PENDING, DoneWhen.note(), "read_file", Map.of("path", "solution.py"));
        TaskNode revision = node("repair", "修复求解程序的已定位缺陷", "code", List.of("read-current"), List.of("solution-revision-2"),
                TaskNodeStatus.PENDING, DoneWhen.file("solution.py"), "edit_file", Map.of("path", "solution.py"));
        TaskNode retest = node("retest", failedTest.name(), "shell", List.of("repair"), failedTest.outputs(),
                TaskNodeStatus.PENDING, failedTest.doneWhen(), "sandbox_exec", failedTest.toolArguments());
        TaskNode redeliver = node("redeliver", deliver.name(), "deliver", List.of("retest"), deliver.outputs(),
                TaskNodeStatus.PENDING, deliver.doneWhen(), "", Map.of());
        TaskGraph merged = PlanningLoop.mergeKeepSuccess(before.graph(),
                new TaskGraph(List.of(read, revision, retest, redeliver)), 1);
        TaskGraph wired = DataflowNormalizer.normalize(merged);

        assertThat(wired.byId("source")).isEqualTo(written);
        assertThat(wired.nodes().stream().filter(n -> n.outputs().contains("solution.py"))).containsExactly(written);
        assertThat(wired.nodes().stream().filter(n -> n.outputs().contains("solution-revision-2")))
                .singleElement().satisfies(n -> assertThat(n.doneWhen().path()).isEqualTo("solution.py"));
        PlanValidationReport contract = RecoveryPlanContract.validate(before, wired);
        assertThat(contract.valid()).as(contract.summary()).isTrue();
        PlanValidationReport validation = new PlanValidator().validate(wired,
                TaskPlan.of(goal.objective()).withArtifactDeliveryRequested(true), goal, before.intent());
        assertThat(validation.valid()).as(validation.summary()).isTrue();
        assertThat(wired.nodes().stream().filter(n -> n.outputs().contains("test-results")))
                .singleElement().satisfies(n -> assertThat(n.doneWhen()).isEqualTo(failedTest.doneWhen()));
    }

    private static TaskNode node(String id, String name, String capability, List<String> dependencies,
                                 List<String> outputs, TaskNodeStatus status, DoneWhen done,
                                 String tool, Map<String, Object> arguments) {
        return new TaskNode(id, name, capability, dependencies, List.of(), outputs, status, 50, done,
                tool, arguments, "", List.of(), "", 0, "");
    }
}
