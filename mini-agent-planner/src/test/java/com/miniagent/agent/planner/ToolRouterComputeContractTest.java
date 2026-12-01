package com.miniagent.agent.planner;

import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Compute is a closed WASI tool surface; hints and missing providers cannot broaden it. */
class ToolRouterComputeContractTest {
    @Test
    void registeredHostHintsCannotBroadenComputeEvenWithoutHardGate() {
        ToolRegistry tools = registry("sandbox_exec", "exec_command", "write_file", "read_file", "memory", "todo");
        ToolRouter router = new ToolRouter(new CapabilityRegistry(tools));
        for (boolean hardGate : List.of(true, false)) {
            for (String hint : List.of("", "sandbox_exec", "exec_command", "write_file", "read_file", "memory")) {
                TaskNode node = compute(hint);
                assertThat(router.allowedFor(proposal(), new TaskGraph(List.of(node)), hardGate))
                        .as("hardGate=%s, hint=%s", hardGate, hint)
                        .containsExactly("sandbox_exec", "todo");
            }
        }
    }

    @Test
    void revokedOrBlockedSandboxLeavesOnlyBookkeeping() {
        ToolRegistry tools = registry("exec_command", "write_file", "memory", "todo");
        ToolRouter router = new ToolRouter(new CapabilityRegistry(tools));
        TaskNode node = compute("exec_command");
        assertThat(router.allowedFor(proposal(), new TaskGraph(List.of(node)), false))
                .containsExactly("todo");

        tools.register("sandbox_exec", "WASI fixture", Map.of(), ignored -> "ok");
        assertThat(router.allowedFor(proposal(), new TaskGraph(List.of(node)), false))
                .containsExactly("sandbox_exec", "todo");
        assertThat(router.allowedFor(proposal(), new TaskGraph(List.of(node.withBlockedTool("sandbox_exec"))), false))
                .containsExactly("todo");

        tools.unregister("sandbox_exec");
        assertThat(router.allowedFor(proposal(), new TaskGraph(List.of(node)), true))
                .containsExactly("todo");
    }

    @Test
    void detachedGraphProposalStillUsesItsComputeCapability() {
        ToolRouter router = new ToolRouter(new CapabilityRegistry(registry("exec_command", "write_file", "memory", "todo")));
        assertThat(router.allowedFor(proposal(), null, false)).containsExactly("todo");
    }

    private static TaskNode compute(String hint) {
        return new TaskNode("calculate", "计算结果", "compute", List.of(), List.of(), List.of("result"),
                TaskNodeStatus.READY, 50, DoneWhen.command("print(1)"), hint, "", 0, "");
    }

    private static ActionProposal proposal() {
        return new ActionProposal("proposal", 1, 1, "execution", List.of(new ActionSpec(
                "action", "calculate", "exec_command", "compute", Map.of("command", "print(1)"),
                DoneWhen.command("print(1)"), "", "idempotency", 30, ActionRetryPolicy.none(), "compute")));
    }

    private static ToolRegistry registry(String... names) {
        ToolRegistry tools = new ToolRegistry();
        for (String name : names) tools.register(name, "contract fixture", Map.of(), ignored -> "ok");
        return tools;
    }
}
