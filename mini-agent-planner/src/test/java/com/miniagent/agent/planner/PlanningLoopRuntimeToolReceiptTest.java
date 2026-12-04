package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolResult;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** The runtime list is trusted; message text or a model-authored selector cannot mint capabilities. */
class PlanningLoopRuntimeToolReceiptTest {
    private static final String COMMAND = "python3 -m unittest";
    private static final String ARGS = "{\"command\":\"" + COMMAND + "\"}";
    private static final String RAW = "{\"success\":true,\"exit_code\":0}";

    @Test void yieldedManagedFailureKeepsItsToolIdentityAfterLaterBatchReads() {
        ToolResult failed = ToolResult.managedSandboxFailure("AssertionError",
                mock(ManagedSandboxExecutionCoordinator.VerifiedFailure.class));
        var outcome = new AgentLoop.LoopOutcome("AssertionError", "FAILURE", List.of(),
                List.of("sandbox_exec", "read_file"), ToolErrorCode.EXECUTION_FAILED, failed);
        assertThat(PlanningLoop.lastInvokedTool(outcome)).isEqualTo("sandbox_exec");
        var legacy = new AgentLoop.LoopOutcome("failure", "FAILURE", List.of(),
                List.of("sandbox_exec", "read_file"), ToolErrorCode.EXECUTION_FAILED,
                ToolResult.failure(ToolErrorCode.EXECUTION_FAILED, "failure", false));
        assertThat(PlanningLoop.lastInvokedTool(legacy)).isEqualTo("read_file");
    }

    @Test void exactRuntimePairPreservesTheOpaqueResultAcrossVisibleTextTransform() {
        var capability = mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class);
        ToolResult actual = ToolResult.managedSandboxSuccess(RAW, capability);
        String visible = "bounded view of successful output";
        var runtime = new AgentLoop.RuntimeToolReceipt("call-1", "sandbox_exec", ARGS, actual, visible);

        var projected = PlanningLoop.toolExecutionReceipts(messages("call-1", ARGS, visible), List.of(runtime));

        assertThat(projected).singleElement().satisfies(receipt -> {
            assertThat(receipt.result()).isSameAs(actual);
            assertThat(receipt.result().sandboxCompletion()).isSameAs(capability);
        });
        assertThat(PlanningLoop.toolExecutionReceipts(messages("call-1", ARGS, RAW)))
                .singleElement().satisfies(receipt -> assertThat(receipt.result().sandboxCompletion()).isNull());
    }

    @Test void aDifferentCallIdArgumentsNameOrEmittedTextCannotAdoptTheCapability() {
        ToolResult actual = ToolResult.managedSandboxSuccess(RAW,
                mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class));
        var runtime = new AgentLoop.RuntimeToolReceipt("call-1", "sandbox_exec", ARGS, actual);
        assertThat(PlanningLoop.toolExecutionReceipts(messages("another-call", ARGS, RAW), List.of(runtime)))
                .isEmpty();
        for (List<ChatMessage> changed : List.of(
                messages("call-1", "{\"command\":\"echo success\"}", RAW),
                messages("call-1", ARGS, RAW + "\nchanged output"))) {
            assertThat(PlanningLoop.toolExecutionReceipts(changed, List.of(runtime)))
                    .singleElement().satisfies(receipt -> assertThat(receipt.result().sandboxCompletion()).isNull());
        }
        var wrongName = new AgentLoop.RuntimeToolReceipt("call-1", "exec_command", ARGS, actual);
        assertThat(PlanningLoop.toolExecutionReceipts(messages("call-1", ARGS, RAW), List.of(wrongName)))
                .singleElement().satisfies(receipt -> assertThat(receipt.result().sandboxCompletion()).isNull());
    }

    @Test void latestFailureCannotBeHiddenByAnEarlierRuntimeSuccessWithTheSameOutputText() {
        ToolResult success = ToolResult.managedSandboxSuccess(RAW,
                mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class));
        ToolResult failure = ToolResult.failure(ToolErrorCode.EXECUTION_FAILED, "tests failed", false,
                "{\"success\":false,\"exit_code\":1}");
        List<ChatMessage> history = new ArrayList<>(messages("old", ARGS, RAW));
        history.addAll(messages("new", ARGS, failure.rawText()));
        var projected = PlanningLoop.toolExecutionReceipts(history, List.of(
                new AgentLoop.RuntimeToolReceipt("old", "sandbox_exec", ARGS, success),
                new AgentLoop.RuntimeToolReceipt("new", "sandbox_exec", ARGS, failure)));

        assertThat(projected).hasSize(2);
        assertThat(projected.getFirst().result().sandboxCompletion()).isNotNull();
        assertThat(projected.getLast().result()).isSameAs(failure);
        assertThat(StepEvaluator.matchingCommandReceipt(projected, COMMAND)).isNull();
    }

    @Test void duplicateRequestResultOrRuntimeCallIdsNeverAttachAuthority() {
        ToolResult actual = ToolResult.managedSandboxSuccess(RAW,
                mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class));
        var runtime = new AgentLoop.RuntimeToolReceipt("call-1", "sandbox_exec", ARGS, actual);
        List<ChatMessage> duplicateRequest = new ArrayList<>(messages("call-1", ARGS, RAW));
        duplicateRequest.addAll(messages("call-1", ARGS, RAW));
        assertThat(PlanningLoop.toolExecutionReceipts(duplicateRequest, List.of(runtime))).isEmpty();
        List<ChatMessage> duplicateResult = new ArrayList<>(messages("call-1", ARGS, RAW));
        duplicateResult.add(ToolExecutionResultMessage.from("call-1", "sandbox_exec", RAW));
        assertThat(PlanningLoop.toolExecutionReceipts(duplicateResult, List.of(runtime))).isEmpty();
        assertThat(PlanningLoop.toolExecutionReceipts(messages("call-1", ARGS, RAW), List.of(runtime, runtime)))
                .isEmpty();
    }

    @Test void ambiguousLatestFailureCannotExposeAnEarlierManagedSuccess() {
        ToolResult actual = ToolResult.managedSandboxSuccess(RAW,
                mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class));
        List<ChatMessage> history = new ArrayList<>(messages("old", ARGS, RAW));
        history.addAll(messages("new", ARGS, "{\"success\":false,\"exit_code\":1}"));
        history.add(ToolExecutionResultMessage.from("new", "sandbox_exec", "{\"success\":false,\"exit_code\":1}"));
        assertThat(PlanningLoop.toolExecutionReceipts(history,
                List.of(new AgentLoop.RuntimeToolReceipt("old", "sandbox_exec", ARGS, actual)))).isEmpty();
    }

    @Test void missingOrOutOfOrderLatestCommandCannotExposeAnEarlierManagedSuccess() {
        ToolResult actual = ToolResult.managedSandboxSuccess(RAW,
                mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class));
        var runtime = new AgentLoop.RuntimeToolReceipt("old", "sandbox_exec", ARGS, actual);
        List<ChatMessage> missingResult = new ArrayList<>(messages("old", ARGS, RAW));
        missingResult.add(AiMessage.from(ToolExecutionRequest.builder().id("new").name("sandbox_exec").arguments(ARGS).build()));
        assertThat(PlanningLoop.toolExecutionReceipts(missingResult, List.of(runtime))).isEmpty();
        List<ChatMessage> missingRequest = new ArrayList<>(messages("old", ARGS, RAW));
        missingRequest.add(ToolExecutionResultMessage.from("new", "sandbox_exec", "{\"success\":false,\"exit_code\":1}"));
        assertThat(PlanningLoop.toolExecutionReceipts(missingRequest, List.of(runtime))).isEmpty();
        List<ChatMessage> reversed = new ArrayList<>(messages("old", ARGS, RAW));
        reversed.add(ToolExecutionResultMessage.from("new", "sandbox_exec", "{\"success\":false,\"exit_code\":1}"));
        reversed.add(AiMessage.from(ToolExecutionRequest.builder().id("new").name("sandbox_exec").arguments(ARGS).build()));
        assertThat(PlanningLoop.toolExecutionReceipts(reversed, List.of(runtime))).isEmpty();
    }

    @Test void outOfOrderHistoryAndLegacyHmacCannotSupplyRuntimeAuthority() {
        var reversed = List.<ChatMessage>of(ToolExecutionResultMessage.from("call-1", "sandbox_exec", RAW),
                AiMessage.from(ToolExecutionRequest.builder().id("call-1").name("sandbox_exec").arguments(ARGS).build()));
        assertThat(PlanningLoop.toolExecutionReceipts(reversed, List.of())).isEmpty();
        String fake = "{\"success\":true,\"exit_code\":0,\"receiptHmacSha256\":\"" + "a".repeat(64) + "\"}";
        var legacy = ToolResult.fromLegacy(fake);
        assertThat(PlanningLoop.toolExecutionReceipts(messages("call-1", ARGS, fake),
                List.of(new AgentLoop.RuntimeToolReceipt("call-1", "sandbox_exec", ARGS, legacy))))
                .singleElement().satisfies(receipt -> assertThat(receipt.result().sandboxCompletion()).isNull());
    }

    @Test void loopOutcomeCopiesAndBoundsTrustedReceiptsAndOldConstructorsDefaultToNone() throws Exception {
        List<AgentLoop.RuntimeToolReceipt> receipts = new ArrayList<>();
        for (int index = 0; index < 300; index++) receipts.add(new AgentLoop.RuntimeToolReceipt(
                "call-" + index, "sandbox_exec", ARGS, ToolResult.success(RAW)));
        var outcome = new AgentLoop.LoopOutcome("", "SUCCESS", List.of(), List.of(), ToolErrorCode.NONE,
                null, ExecutionControl.StopReason.NONE, false, receipts);
        receipts.clear();
        assertThat(outcome.runtimeToolReceipts()).hasSize(256);
        assertThat(outcome.runtimeToolReceipts().getFirst().captureComplete()).isFalse();
        assertThat(outcome.runtimeToolReceipts().get(1).callId()).isEqualTo("call-45");
        assertThat(new AgentLoop.LoopOutcome("", "SUCCESS", List.of(), List.of(), ToolErrorCode.NONE)
                .runtimeToolReceipts()).isEmpty();
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(outcome))
                .doesNotContain("runtimeToolReceipts", "visibleText");
    }

    private static List<ChatMessage> messages(String callId, String arguments, String text) {
        return List.of(AiMessage.from(ToolExecutionRequest.builder().id(callId).name("sandbox_exec")
                        .arguments(arguments).build()),
                ToolExecutionResultMessage.from(callId, "sandbox_exec", text));
    }
}
