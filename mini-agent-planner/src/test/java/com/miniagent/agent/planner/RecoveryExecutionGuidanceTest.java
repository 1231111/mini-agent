package com.miniagent.agent.planner;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryExecutionGuidanceTest {
    @Test
    void computeAndSandboxShellRecoveryDoNotRequireInventedWorkspaceReadback() {
        for (String capability : List.of("compute", "shell")) {
            TaskNode node = node(capability, DoneWhen.command("assert candidate.solve() == 6"));
            assertThat(RecoveryExecutionGuidance.promptFor(node, List.of("sandbox_exec", "todo")))
                    .contains("没有宿主目标路径需要读回", "只可更新 candidate", "完整 command", "UNKNOWN", "独立结果验收")
                    .contains("此例外仅适用于 sandbox_exec")
                    .doesNotContain("本节点首次写入前必须先读取同一目标");
        }
    }

    @Test
    void workspaceMutationsAndMissingSandboxKeepTheirReadbackRequirement() {
        for (TaskNode node : List.of(node("code", DoneWhen.file("solution.py")),
                node("compute", DoneWhen.command("print(1)")))) {
            assertThat(RecoveryExecutionGuidance.promptFor(node, List.of("read_file", "edit_file")))
                    .contains("本节点首次写入前必须先读取同一目标", "每次变更后需重新读取")
                    .doesNotContain("没有宿主目标路径需要读回");
        }
    }

    private static TaskNode node(String capability, DoneWhen done) {
        return new TaskNode("recover", "恢复结果", capability, List.of(), List.of(), List.of("result"),
                TaskNodeStatus.PENDING, 50, done, "", "", 0, "");
    }
}
