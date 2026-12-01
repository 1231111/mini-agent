package com.miniagent.agent.tool;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CapabilityRegistryComputeContractTest {
    @Test
    void inlineWasiComputationIsIsolatedFromWorkspaceAndHostExecutionTools() {
        ToolRegistry tools = new ToolRegistry();
        tools.register("sandbox_exec", "WASI fixture", Map.of(), ignored -> "ok");
        CapabilityRegistry capabilities = new CapabilityRegistry(tools);

        assertThat(CapabilityRegistry.PLANNER_CAPABILITIES).contains("compute");
        assertThat(capabilities.toolsFor("compute")).containsExactly("sandbox_exec");
        assertThat(CapabilityRegistry.writesFiles("compute")).isFalse();
        assertThat(CapabilityRegistry.persistsArtifacts("compute")).isFalse();
        assertThat(CapabilityRegistry.acquires("compute")).isFalse();
        assertThat(capabilities.selfCheck()).doesNotContain("capability 无可用工具: compute");
    }

    @Test
    void absentAndRevokedSandboxNeverFallbackToGeneralOrHostTools() {
        ToolRegistry tools = new ToolRegistry();
        tools.register("write_file", "host writer fixture", Map.of(), ignored -> "ok");
        tools.register("exec_command", "host process fixture", Map.of(), ignored -> "ok");
        tools.register("todo", "bookkeeping fixture", Map.of(), ignored -> "ok");
        CapabilityRegistry capabilities = new CapabilityRegistry(tools);
        assertThat(capabilities.toolsFor("compute")).isEmpty();
        assertThat(capabilities.selfCheck()).contains("capability 无可用工具: compute");

        tools.register("sandbox_exec", "WASI fixture", Map.of(), ignored -> "ok");
        assertThat(capabilities.toolsFor("compute")).containsExactly("sandbox_exec");
        tools.unregister("sandbox_exec");
        assertThat(capabilities.toolsFor("compute")).isEmpty();
    }

    @Test
    void anEmptyRegistryDoesNotAdvertiseAnInstalledComputeBackend() {
        CapabilityRegistry capabilities = new CapabilityRegistry(new ToolRegistry());
        assertThat(capabilities.toolsFor("compute")).isEmpty();
        assertThat(capabilities.selfCheck()).contains("capability 无可用工具: compute");
    }
}
