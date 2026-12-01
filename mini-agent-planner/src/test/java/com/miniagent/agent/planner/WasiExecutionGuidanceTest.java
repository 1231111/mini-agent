package com.miniagent.agent.planner;

import com.miniagent.agent.context.ContextContributorConfiguration;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class WasiExecutionGuidanceTest {

    @Test
    void sandboxOnlyContextExplainsTheInlinePythonProtocolAndItsAcceptanceScope() {
        String guidance = ContextContributorConfiguration.toolGuidance(Set.of("sandbox_exec"), true);

        assertThat(guidance).contains("command 必须是完整的 Python 源码", "不挂载工作区",
                "不继承环境变量", "网络", "子进程", "结果未知时先观察原操作",
                "不能证明整个工作区", "独立预期结果", "失败后重规划只改 candidate",
                "command_success.criteria 冻结完整 command", "同一 WASI/Python 信任域");
        assertThat(guidance).doesNotContain("禁网受限容器", "容器副本");
    }

    @Test
    void editOnlyCodeCapabilityStillReceivesTheVerificationBoundary() {
        String guidance = ContextContributorConfiguration.toolGuidance(Set.of("edit_file", "sandbox_exec"));

        assertThat(guidance).contains("产出验证", "不能承担整个项目的编译或测试验收",
                "不要把内联 print/assert", "保持该验收待完成");
        assertThat(guidance.split("# WASI Python 执行", -1)).hasSize(2);
    }

    @Test
    void unavailableSandboxDoesNotAdvertiseTheInlineExecutionTool() {
        String guidance = ContextContributorConfiguration.toolGuidance(Set.of("read_file"));

        assertThat(guidance).doesNotContain("# WASI Python 执行");
    }

    @Test
    void compilerDoesNotPromiseAnUnavailableShellOrProjectTestEnvironment() {
        String prompt = GoalCompiler.compilerSystem();

        assertThat(prompt).contains("Wasmtime + WASI Python 内联 profile", "不是 shell 命令",
                "不挂载工作区", "普通 print、assert", "不能运行 Java/Node 等整个项目测试",
                "任务保持未完成", "不能证明计算结果正确或整个项目测试通过",
                "失败后重规划只改 candidate", "可信 oracle 隔离", "宿主独立预期值");
        assertThat(prompt).doesNotContain("容器副本", "镜像由运维固定", "容器内的源码改动");
    }
}
