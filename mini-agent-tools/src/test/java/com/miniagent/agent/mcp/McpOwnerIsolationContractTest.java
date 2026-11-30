package com.miniagent.agent.mcp;

import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class McpOwnerIsolationContractTest {
    @Test void onlyTheConfiguredAuthenticatedOwnerCanUseTheStatefulProcess() throws Exception {
        McpStdioClient client = mock(McpStdioClient.class);
        when(client.callTool("work", "{}")).thenReturn("{\"success\":true}");
        McpProperties.Server config = server();
        McpToolBridge bridge = bridge(config, client);
        try (var ignored = OwnerContext.bind(new OwnerContext(1L, "tenant-a"))) {
            assertThat(invoke(bridge).isSuccess()).isTrue();
        }
        for (OwnerContext other : List.of(new OwnerContext(2L, "tenant-a"),
                new OwnerContext(1L, "tenant-b"), new OwnerContext(null, null))) {
            try (var ignored = OwnerContext.bind(other)) {
                assertThat(invoke(bridge).errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
            }
        }
        verify(client, times(1)).callTool("work", "{}");
    }

    @Test void changingConfigOrRemovingOwnerCannotReassignTheExistingProcess() throws Exception {
        McpStdioClient client = mock(McpStdioClient.class);
        McpProperties.Server config = server();
        McpToolBridge bridge = bridge(config, client);
        config.setOwnerUserId(2L);
        try (var ignored = OwnerContext.bind(new OwnerContext(2L, "tenant-a"))) {
            assertThat(invoke(bridge).errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        }
        config.setOwnerUserId(null);
        try (var ignored = OwnerContext.bind(new OwnerContext(1L, "tenant-a"))) {
            assertThat(invoke(bridge).errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        }
        verifyNoInteractions(client);
    }

    private static McpProperties.Server server() {
        McpProperties.Server server = new McpProperties.Server();
        server.setId("stateful"); server.setOwnerUserId(1L); server.setOwnerTenantId("tenant-a");
        server.setAllowedTools(List.of("work"));
        return server;
    }

    @Test void oldConnectionCannotRetargetAReplacementOrBypassChangedAllowlist() {
        McpStdioClient original = mock(McpStdioClient.class);
        McpStdioClient replacement = mock(McpStdioClient.class);
        McpProperties.Server config = server();
        McpToolBridge bridge = bridge(config, original);
        @SuppressWarnings("unchecked")
        var clients = (ConcurrentHashMap<String, McpStdioClient>) ReflectionTestUtils.getField(bridge, "clients");
        clients.put("stateful", replacement);
        try (var ignored = OwnerContext.bind(new OwnerContext(1L, "tenant-a"))) {
            ToolResult stale = ReflectionTestUtils.invokeMethod(bridge, "invoke", "stateful", "work", "{}", original);
            assertThat(stale.errorCode()).isEqualTo(ToolErrorCode.DEPENDENCY_UNAVAILABLE);
            config.setAllowedTools(List.of("other"));
            ToolResult disallowed = ReflectionTestUtils.invokeMethod(bridge, "invoke", "stateful", "work", "{}", replacement);
            assertThat(disallowed.errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        }
        verifyNoInteractions(original, replacement);
    }

    @Test void registeredHandlerRemainsBoundToItsOriginalClient() throws Exception {
        McpStdioClient original = mock(McpStdioClient.class);
        McpStdioClient replacement = mock(McpStdioClient.class);
        when(original.listTools()).thenReturn(List.of(new McpStdioClient.McpToolDef("work", "work", java.util.Map.of())));
        McpProperties.Server config = server();
        McpToolBridge bridge = bridge(config, original);
        ToolRegistry registry = new ToolRegistry();
        ReflectionTestUtils.setField(bridge, "toolRegistry", registry);
        ReflectionTestUtils.invokeMethod(bridge, "registerToolsFromClient", "stateful", original);
        @SuppressWarnings("unchecked")
        var clients = (ConcurrentHashMap<String, McpStdioClient>) ReflectionTestUtils.getField(bridge, "clients");
        clients.put("stateful", replacement);
        try (var ignored = OwnerContext.bind(new OwnerContext(1L, "tenant-a"))) {
            assertThat(registry.executeResult("mcp__stateful__work", "{}").errorCode())
                    .isEqualTo(ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        verify(original, never()).callTool(anyString(), anyString());
        verifyNoInteractions(replacement);
    }

    @Test void cleanupOfOldConnectionDoesNotUnregisterReplacementGeneration() throws Exception {
        McpStdioClient original = mock(McpStdioClient.class);
        when(original.listTools()).thenReturn(List.of(new McpStdioClient.McpToolDef("work", "work", java.util.Map.of())));
        McpToolBridge bridge = bridge(server(), original);
        ToolRegistry registry = new ToolRegistry();
        ReflectionTestUtils.setField(bridge, "toolRegistry", registry);
        ReflectionTestUtils.invokeMethod(bridge, "registerToolsFromClient", "stateful", original);
        registry.unregister("mcp__stateful__work");
        var replacement = registry.register(com.miniagent.agent.tool.Tool.builder()
                .name("mcp__stateful__work").description("replacement")
                .resultHandler(raw -> ToolResult.success("replacement")).build());
        ReflectionTestUtils.invokeMethod(bridge, "unregisterServerTools", "stateful");
        assertThat(registry.capture("mcp__stateful__work")).isSameAs(replacement);
    }
    @SuppressWarnings("unchecked")
    private static McpToolBridge bridge(McpProperties.Server config, McpStdioClient client) {
        McpToolBridge bridge = new McpToolBridge();
        McpProperties properties = new McpProperties(); properties.setServers(List.of(config));
        ReflectionTestUtils.setField(bridge, "properties", properties);
        ((ConcurrentHashMap<String, McpStdioClient>) ReflectionTestUtils.getField(bridge, "clients"))
                .put(config.getId(), client);
        ((ConcurrentHashMap<String, OwnerContext>) ReflectionTestUtils.getField(bridge, "boundOwners"))
                .put(config.getId(), new OwnerContext(1L, "tenant-a"));
        return bridge;
    }
    private static ToolResult invoke(McpToolBridge bridge) {
        return ReflectionTestUtils.invokeMethod(bridge, "invoke", "stateful", "work", "{}");
    }
}
