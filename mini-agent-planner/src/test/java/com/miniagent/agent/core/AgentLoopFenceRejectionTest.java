package com.miniagent.agent.core;

import com.miniagent.agent.execution.ToolExecutionGuards;
import com.miniagent.agent.execution.ToolInvocation;
import com.miniagent.agent.execution.ToolPipeline;
import com.miniagent.agent.execution.ToolRequest;
import com.miniagent.agent.hook.StopHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.planner.ProposalTurnPolicy;
import com.miniagent.agent.surface.ToolSurface;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.ToolDescriptor;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolExecutionProfile;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolSideEffect;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentLoopFenceRejectionTest {
    @AfterEach void cleanup() {
        AgentLoop.clearCurrentSession();
        LoopTurnContext.clear();
        PermissionContext.clear();
    }

    @Test void fenceRejectionStopsBeforeAnotherToolOrModelRequest() {
        String session = "fence-rejection";
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger pipelineCalls = new AtomicInteger();
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenAnswer(call -> {
            modelCalls.incrementAndGet();
            return ChatResponse.builder().aiMessage(AiMessage.builder().text("")
                    .toolExecutionRequests(List.of(request("first"), request("second"))).build()).build();
        });
        ExecutionControl control = mock(ExecutionControl.class);
        when(control.checkpoint(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
        when(control.stopReason(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
        when(control.afterModelTokens(anyString(), anyLong())).thenReturn(ExecutionControl.StopReason.NONE);
        when(control.afterModelTokens(anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                .thenReturn(ExecutionControl.StopReason.NONE);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getToolNames()).thenReturn(Set.of("read_file"));
        when(registry.getSpecifications(any())).thenReturn(List.of());
        ToolSurface surface = mock(ToolSurface.class);
        when(surface.resolveTurn(any(), any(), anyBoolean())).thenReturn(ToolSurface.Resolved.of(Set.of("read_file")));
        ToolExecutionGuards guards = mock(ToolExecutionGuards.class);
        ToolDescriptor descriptor = new ToolDescriptor("read_file", "", Map.of(), ToolSideEffect.READ_ONLY,
                true, true, false, ToolExecutionProfile.DEFAULT);
        when(guards.descriptor(anyString())).thenReturn(descriptor);
        when(guards.descriptor(anyString(), any())).thenReturn(descriptor);
        // Keep this batch serial so the second action has not yet been admitted.
        when(guards.canRunBatchInParallel(anyList(), any(), any())).thenReturn(false);
        ToolPipeline pipeline = mock(ToolPipeline.class);
        when(pipeline.invoke(any(ToolRequest.class))).thenAnswer(call -> {
            pipelineCalls.incrementAndGet();
            return ToolInvocation.fenceRejected("read_file", ToolResult.failure(ToolErrorCode.CONFLICT,
                    "自主任务租约已撤销，本次动作未派发", false));
        });
        ContextCompressor compressor = mock(ContextCompressor.class);
        when(compressor.maybeCompress(anyList(), anyInt(), anyString(), anyInt()))
                .thenAnswer(call -> ContextCompressor.CompressResult.untouched(call.getArgument(0), call.getArgument(3)));
        AgentLoop loop = new AgentLoop();
        ReflectionTestUtils.setField(loop, "toolRegistry", registry);
        ReflectionTestUtils.setField(loop, "toolSurface", surface);
        ReflectionTestUtils.setField(loop, "toolExecutionGuards", guards);
        ReflectionTestUtils.setField(loop, "toolPipeline", pipeline);
        ReflectionTestUtils.setField(loop, "executionControl", control);
        ReflectionTestUtils.setField(loop, "executionProperties", new ExecutionProperties());
        ReflectionTestUtils.setField(loop, "contextCompressor", compressor);
        ReflectionTestUtils.setField(loop, "streamingChatModel", mock(StreamingChatModel.class));
        ReflectionTestUtils.setField(loop, "taskTodoStore", mock(TaskTodoStore.class));
        ReflectionTestUtils.setField(loop, "stopHookChain", new StopHookChain(List.of()));
        LoopTurnContext.set(new ProposalTurnPolicy(List.of("read_file"), true, "读取资料", Set.of(), 0,
                Set.of(), "", new ProposalTurnPolicy.ProgressGuard()));
        AgentLoop.setCurrentSession(session);
        PermissionContext.force(session, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.DANGEROUS, true);

        AgentLoop.LoopOutcome outcome = loop.runOutcome(model, "system", "读取资料", List.of(), 10, null, null);

        assertThat(outcome.endReason()).isEqualTo(AgentLoop.FENCE_REJECTED);
        assertThat(outcome.unknownOutcome()).isFalse();
        assertThat(outcome.lastToolResult().errorCode()).isEqualTo(ToolErrorCode.CONFLICT);
        assertThat(modelCalls).hasValue(1);
        assertThat(pipelineCalls).hasValue(1);
    }

    private static ToolExecutionRequest request(String id) {
        return ToolExecutionRequest.builder().id(id).name("read_file")
                .arguments("{\"path\":\"" + id + ".txt\"}").build();
    }
}
