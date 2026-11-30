package com.miniagent.agent.execution;

import com.miniagent.agent.core.*;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.*;
import com.miniagent.agent.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ToolPipelineRiskPolicyTest {
    @AfterEach void clear() { PermissionContext.clear(); }

    @Test void fullAutoAndOldBroadGrantsCannotBypassFreshHumanApproval() {
        for (String tool : List.of("http_post", "browser_click", "song_generate", "mcp__server__send")) {
            SessionPermissionStore store = spy(new SessionPermissionStore());
            doReturn(true).when(store).isAskGranted(anyString(), anyString(), anyString());
            ExecutionControl controls = mock(ExecutionControl.class);
            when(controls.beforeTool(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
            ToolRegistry registry = mock(ToolRegistry.class);
            ToolRegistry.Registration registration = mock(ToolRegistry.Registration.class);
            when(registration.identity()).thenReturn(new com.miniagent.agent.tool.RegistrationIdentity(
                    java.util.UUID.randomUUID().toString(), java.util.UUID.randomUUID().toString()));
            when(registry.capture(tool)).thenReturn(registration);
            ToolPipeline pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), store,
                    mock(ActionJournal.class), mock(ToolExecutionGuards.class), registry,
                    new ExecPolicyService("allow", "", store));
            PermissionContext.force("session", PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
            var invocation = pipeline.invoke(ToolRequest.of(RunScope.capture().withSession("session"),
                    tool, "{\"operation\":\"send\"}", 1, "run"));
            assertThat(invocation.outcome()).as(tool).isEqualTo(ToolInvocation.Outcome.PERMISSION_ASK);
            verify(registry).capture(tool);
            verifyNoMoreInteractions(registry);
        }
    }

    @Test void hardBlockRemainsHardBlockEvenWhenUserWouldApprove() {
        SessionPermissionStore store = new SessionPermissionStore();
        ExecutionControl controls = mock(ExecutionControl.class);
        when(controls.beforeTool(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
        ToolRegistry registry = mock(ToolRegistry.class);
        ToolPipeline pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), store,
                mock(ActionJournal.class), mock(ToolExecutionGuards.class), registry,
                new ExecPolicyService("block", "", store));
        PermissionContext.force("session", PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        var invocation = pipeline.invoke(ToolRequest.of(RunScope.capture().withSession("session"),
                "exec_command", "{\"command\":\"echo test\"}", 1, "run"));
        assertThat(invocation.outcome()).isEqualTo(ToolInvocation.Outcome.POLICY_DENIED);
        verify(registry).capture("exec_command");
        verifyNoMoreInteractions(registry);
    }
}
