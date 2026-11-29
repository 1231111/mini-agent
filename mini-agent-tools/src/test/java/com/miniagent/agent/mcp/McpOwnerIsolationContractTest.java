package com.miniagent.agent.mcp;

import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolResult;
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
        return server;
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
