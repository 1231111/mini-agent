package com.miniagent.agent.core;

import com.miniagent.agent.execution.*;
import com.miniagent.agent.hook.StopHookChain;
import com.miniagent.agent.permission.*;
import com.miniagent.agent.planner.ProposalTurnPolicy;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.surface.ToolSurface;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.*;
import com.miniagent.common.context.OwnerContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Actual ReAct loop; mocked capability is a dispatch seam, not a cryptographic issuance test. */
class AgentLoopManagedSandboxFailureTest {
    private static final String SESSION = "sandbox-dag-failure", EXECUTION = "execution";
    private static final String RAW = "{\"success\":false,\"exit_code\":1,\"output\":\"AssertionError: expected 6, got 5\"}";

    @AfterEach void clean() {
        AgentLoop.clearCurrentSession(); LoopTurnContext.clear(); PermissionContext.clear();
        ExecutionTurnContext.clear(); WorkspaceContext.clearAll(); OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant();
    }

    @Test void verifiedDagFailureYieldsAfterTheWholeBatchAndPreservesOpaqueReceipt() {
        ToolResult failure = verifiedFailure(EXECUTION);
        Fixture fixture = fixture(failure, ToolResult.success("read completed"), false);
        openDag();
        AgentLoop.LoopOutcome outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("FAILURE");
        assertThat(outcome.lastToolResult()).isSameAs(failure);
        assertThat(outcome.lastErrorCode()).isEqualTo(ToolErrorCode.EXECUTION_FAILED);
        assertThat(outcome.text()).isEqualTo(RAW);
        assertThat(outcome.runtimeToolReceipts()).singleElement().satisfies(receipt -> {
            assertThat(receipt.result()).isSameAs(failure);
            assertThat(receipt.callId()).isEqualTo("sandbox-call");
            assertThat(receipt.visibleText()).contains("AssertionError");
        });
        assertThat(outcome.messages().stream().filter(ToolExecutionResultMessage.class::isInstance)).hasSize(2);
        assertThat(fixture.models).hasValue(1);
        assertThat(fixture.tools).hasValue(2);
    }

    @Test void directAndLegacyFailuresRemainInTheOrdinaryReactLoop() {
        Fixture direct = fixture(verifiedFailure(EXECUTION), ToolResult.success("read completed"), false);
        assertThat(direct.run().lastToolResult().isSuccess()).isTrue();
        assertThat(direct.models).hasValue(2);
        Fixture legacy = fixture(ToolResult.fromLegacy(RAW), ToolResult.success("read completed"), false);
        openDag();
        legacy.run();
        assertThat(legacy.models).hasValue(2);
    }

    @Test void wrongExecutionCapabilityCannotTriggerDagRecovery() {
        Fixture fixture = fixture(verifiedFailure("another-execution"), ToolResult.success("read completed"), false);
        openDag(); fixture.run(); assertThat(fixture.models).hasValue(2);
    }

    @Test void laterUnknownInTheSameBatchTakesPrecedenceOverVerifiedFailure() {
        Fixture fixture = fixture(verifiedFailure(EXECUTION), ToolResult.unknown("unconfirmed read", null), false);
        openDag(); var outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo(AgentLoop.OUTCOME_UNKNOWN);
        assertThat(outcome.unknownOutcome()).isTrue();
        assertThat(fixture.models).hasValue(1);
    }

    @Test void parallelBatchAlsoYieldsOnlyAfterCollectingEveryResult() {
        ToolResult failure = verifiedFailure(EXECUTION);
        Fixture fixture = fixture(failure, ToolResult.success("read completed"), true);
        openDag(); var outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("FAILURE");
        assertThat(outcome.lastToolResult()).isSameAs(failure);
        assertThat(outcome.messages().stream().filter(ToolExecutionResultMessage.class::isInstance)).hasSize(2);
        assertThat(fixture.models).hasValue(1); assertThat(fixture.tools).hasValue(2);
    }

    private static void openDag() {
        ExecutionTurnContext.open(SESSION, EXECUTION, 1,
                List.of(new ExecutionTurnContext.ActionBinding("action", "node", "shell", "idempotency")), () -> true);
    }

    private static ToolResult verifiedFailure(String execution) {
        var identity = new SandboxExecutionIdentity("tenant", "7", SESSION,
                SandboxValidationContext.executionId("tenant", 7L, SESSION, execution), UUID.randomUUID());
        var request = mock(SandboxExecutionRequest.class); when(request.identity()).thenReturn(identity);
        var receipt = mock(SandboxExecutionReceipt.class);
        when(receipt.state()).thenReturn(SandboxExecutionState.FAILED);
        when(receipt.cleanupState()).thenReturn(SandboxCleanupState.CONFIRMED); when(receipt.exitCode()).thenReturn(1);
        var failure = mock(ManagedSandboxExecutionCoordinator.VerifiedFailure.class);
        when(failure.request()).thenReturn(request); when(failure.receipt()).thenReturn(receipt);
        return ToolResult.managedSandboxFailure(RAW, failure);
    }

    private static Fixture fixture(ToolResult first, ToolResult second, boolean parallel) {
        AtomicInteger models = new AtomicInteger(), tools = new AtomicInteger();
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenAnswer(call -> {
            if (models.incrementAndGet() > 1) return ChatResponse.builder().aiMessage(AiMessage.from("inspection ended")).build();
            return ChatResponse.builder().aiMessage(AiMessage.builder().text("").toolExecutionRequests(List.of(
                    ToolExecutionRequest.builder().id("sandbox-call").name("sandbox_exec").arguments("{\"command\":\"assert False\"}").build(),
                    ToolExecutionRequest.builder().id("read-call").name("read_file").arguments("{\"path\":\"readme.txt\"}").build())).build()).build();
        });
        ExecutionControl control = mock(ExecutionControl.class);
        when(control.checkpoint(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
        when(control.stopReason(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
        when(control.afterModelTokens(anyString(), anyLong())).thenReturn(ExecutionControl.StopReason.NONE);
        when(control.afterModelTokens(anyString(), anyLong(), anyString(), anyLong(), anyLong())).thenReturn(ExecutionControl.StopReason.NONE);
        ToolRegistry registry = mock(ToolRegistry.class); when(registry.getToolNames()).thenReturn(Set.of("sandbox_exec", "read_file"));
        when(registry.getSpecifications(any())).thenReturn(List.of());
        ToolSurface surface = mock(ToolSurface.class);
        when(surface.resolveTurn(any(), any(), anyBoolean())).thenReturn(ToolSurface.Resolved.of(Set.of("sandbox_exec", "read_file")));
        ToolExecutionGuards guards = mock(ToolExecutionGuards.class);
        var descriptor = new ToolDescriptor("sandbox_exec", "", Map.of(), ToolSideEffect.READ_ONLY,
                true, true, false, ToolExecutionProfile.DEFAULT);
        when(guards.descriptor(anyString())).thenReturn(descriptor); when(guards.descriptor(anyString(), any())).thenReturn(descriptor);
        when(guards.canRunBatchInParallel(anyList(), any(), any())).thenReturn(parallel);
        ToolPipeline pipeline = mock(ToolPipeline.class);
        when(pipeline.invoke(any(ToolRequest.class))).thenAnswer(call -> {
            tools.incrementAndGet(); ToolRequest request = call.getArgument(0);
            return ToolInvocation.executed(request.name(), "sandbox_exec".equals(request.name()) ? first : second);
        });
        ContextCompressor compressor = mock(ContextCompressor.class);
        when(compressor.maybeCompress(anyList(), anyInt(), anyString(), anyInt()))
                .thenAnswer(call -> ContextCompressor.CompressResult.untouched(call.getArgument(0), call.getArgument(3)));
        AgentLoop loop = new AgentLoop();
        ReflectionTestUtils.setField(loop, "toolRegistry", registry); ReflectionTestUtils.setField(loop, "toolSurface", surface);
        ReflectionTestUtils.setField(loop, "toolExecutionGuards", guards); ReflectionTestUtils.setField(loop, "toolPipeline", pipeline);
        ReflectionTestUtils.setField(loop, "executionControl", control); ReflectionTestUtils.setField(loop, "executionProperties", new ExecutionProperties());
        ReflectionTestUtils.setField(loop, "contextCompressor", compressor); ReflectionTestUtils.setField(loop, "streamingChatModel", mock(StreamingChatModel.class));
        ReflectionTestUtils.setField(loop, "taskTodoStore", mock(TaskTodoStore.class)); ReflectionTestUtils.setField(loop, "stopHookChain", new StopHookChain(List.of()));
        LoopTurnContext.set(LoopTurnPolicy.NONE); AgentLoop.setCurrentSession(SESSION);
        WorkspaceContext.setSessionOverride(SESSION); OwnerContext.setCurrentUser(7L); OwnerContext.setCurrentTenant("tenant");
        PermissionContext.force(SESSION, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.DANGEROUS, true);
        return new Fixture(loop, model, models, tools);
    }

    private record Fixture(AgentLoop loop, ChatModel model, AtomicInteger models, AtomicInteger tools) {
        AgentLoop.LoopOutcome run() { return loop.runOutcome(model, "system", "inspect calculation", List.of(), 8, null, null); }
    }
}
