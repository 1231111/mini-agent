package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ContextCompressor;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionProperties;
import com.miniagent.agent.core.LoopTurnContext;
import com.miniagent.agent.execution.ToolExecutionGuards;
import com.miniagent.agent.execution.ToolInvocation;
import com.miniagent.agent.execution.ToolPipeline;
import com.miniagent.agent.execution.ToolRequest;
import com.miniagent.agent.hook.StopHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.surface.ToolSurface;
import com.miniagent.agent.tool.Tool;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolSideEffect;
import com.miniagent.agent.todo.TaskTodoStore;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real ChatRequest schemas must distinguish completed budget closures from capability loss. */
class RequiredToolBudgetClosureIntegrationTest {
    @AfterEach
    void clearContexts() {
        AgentLoop.clearCurrentSession();
        LoopTurnContext.clear();
        PermissionContext.clear();
    }

    @Test
    void threeSuccessfulExtractionsCloseTheirSchemaButPermitAFinalSynthesisRequest() {
        Fixture fixture = new Fixture("web_extract", 3);
        AgentLoop.LoopOutcome outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("SUCCESS");
        assertThat(fixture.executions).hasValue(3);
        assertThat(fixture.successfulReceipts).hasValue(3);
        assertThat(fixture.requests).hasSize(4);
        assertThat(names(fixture.requests.get(0))).contains("web_extract");
        assertThat(names(fixture.requests.get(3))).contains("todo").doesNotContain("web_extract");
        assertThat(outcome.text()).doesNotContain("TOOL_REQUIREMENTS_UNSATISFIED");
    }

    @Test
    void successfulRetrievalBudgetClosureAlsoAllowsFinalSynthesis() {
        Fixture fixture = new Fixture("http_get", 8);
        AgentLoop.LoopOutcome outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("SUCCESS");
        assertThat(fixture.executions).hasValue(8);
        assertThat(fixture.successfulReceipts).hasValue(8);
        assertThat(fixture.requests).hasSize(9);
        assertThat(names(fixture.requests.get(8))).doesNotContain("http_get");
    }

    @Test
    void successfulBrowserProbeClosureAllowsFinalSynthesisWithoutReopeningProbes() {
        Fixture fixture = new Fixture("browser_evaluate", 4);
        AgentLoop.LoopOutcome outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("SUCCESS");
        assertThat(fixture.executions).hasValue(4);
        assertThat(fixture.successfulReceipts).hasValue(4);
        assertThat(fixture.requests).hasSize(5);
        assertThat(names(fixture.requests.get(4))).doesNotContain("browser_evaluate");
    }

    @Test
    void budgetClosureWithoutAnySuccessfulReceiptStillFailsBeforeAnotherModelRequest() {
        Fixture fixture = new Fixture("web_extract", 1);
        fixture.webExtractCap = 1;
        fixture.expectSuccessfulResults = false;
        fixture.results = ignored -> ToolResult.failure(ToolErrorCode.EXECUTION_FAILED, "source failed", false);
        AgentLoop.LoopOutcome outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("FAILURE");
        assertThat(outcome.text()).contains("TOOL_REQUIREMENTS_UNSATISFIED", "web_extract");
        assertThat(fixture.requests).hasSize(1);
        assertThat(fixture.executions).hasValue(1);
        assertThat(fixture.successfulReceipts).hasValue(0);
    }

    @Test
    void registryRevocationStillFailsEvenAfterSuccessfulBudgetedReceipts() {
        Fixture fixture = new Fixture("web_extract", 3);
        fixture.revokeRegistrationAfterBudget = true;
        AgentLoop.LoopOutcome outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("FAILURE");
        assertThat(outcome.text()).contains("TOOL_REQUIREMENTS_UNSATISFIED", "web_extract");
        assertThat(fixture.requests).hasSize(3);
        assertThat(fixture.executions).hasValue(3);
        assertThat(fixture.successfulReceipts).hasValue(3);
    }

    @Test
    void permissionFilteredRequirementFailsEvenWhenTheLoopContainsAHistoricalSuccessfulReceipt() {
        Fixture fixture = new Fixture("http_post", 8);
        fixture.revokePermissionAfterBudget = true;
        AgentLoop.LoopOutcome outcome = fixture.run();
        assertThat(outcome.endReason()).isEqualTo("FAILURE");
        assertThat(outcome.text()).contains("TOOL_REQUIREMENTS_UNSATISFIED", "http_post");
        assertThat(fixture.requests).hasSize(8);
        assertThat(fixture.executions).hasValue(8);
        assertThat(fixture.successfulReceipts).hasValue(8);
    }

    private static List<String> names(ChatRequest request) {
        return request.toolSpecifications().stream().map(spec -> spec.name()).toList();
    }

    private static final class Fixture {
        final ToolRegistry registry = new ToolRegistry();
        final List<ChatRequest> requests = new ArrayList<>();
        final AtomicInteger executions = new AtomicInteger();
        final AtomicInteger successfulReceipts = new AtomicInteger();
        final String required;
        final int toolCalls;
        int webExtractCap = 3;
        boolean revokePermissionAfterBudget;
        boolean revokeRegistrationAfterBudget;
        boolean expectSuccessfulResults = true;
        PermissionMode initialPermission = PermissionMode.ACCEPT_EDITS;
        IntFunction<ToolResult> results = call -> ToolResult.success("source observation " + call);

        Fixture(String required, int toolCalls) {
            this.required = required;
            this.toolCalls = toolCalls;
            registry.register(Tool.builder().name(required).description("budget closure fixture")
                    .parameters(Map.of("url", Map.of("type", "string")))
                    .sideEffect(ToolSideEffect.READ_ONLY).idempotent(true)
                    .resultHandler(ignored -> results.apply(executions.incrementAndGet())).build());
            registry.register(Tool.builder().name("todo").description("bookkeeping")
                    .resultHandler(ignored -> ToolResult.success("not submitted")).build());
        }

        AgentLoop.LoopOutcome run() {
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                ChatRequest request = invocation.getArgument(0);
                int turn = requests.size();
                requests.add(request);
                ChatResponse response = mock(ChatResponse.class);
                AiMessage message = turn >= toolCalls ? AiMessage.from("已按取得的来源完成整理。")
                        : AiMessage.builder().text("").toolExecutionRequests(List.of(
                                ToolExecutionRequest.builder().id("call-" + turn).name(required)
                                        .arguments("{\"url\":\"https://source.test/" + turn + "\"}").build())).build();
                when(response.aiMessage()).thenReturn(message);
                return response;
            });
            ExecutionControl control = mock(ExecutionControl.class);
            when(control.afterModelTokens(anyString(), anyLong())).thenAnswer(ignored -> {
                if (revokeRegistrationAfterBudget && executions.get() >= toolCalls)
                    registry.unregister(required);
                if (revokePermissionAfterBudget && executions.get() >= toolCalls)
                    PermissionContext.force("s_required_budget_closure", PermissionMode.READ_ONLY,
                            ConfirmPolicy.DANGEROUS, true);
                return ExecutionControl.StopReason.NONE;
            });
            when(control.afterModelTokens(anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                    .thenReturn(ExecutionControl.StopReason.NONE);
            when(control.checkpoint(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
            when(control.stopReason(anyString())).thenReturn(ExecutionControl.StopReason.NONE);
            ToolSurface surface = new ToolSurface();
            ReflectionTestUtils.setField(surface, "toolRegistry", registry);
            ToolExecutionGuards guards = mock(ToolExecutionGuards.class);
            when(guards.descriptor(anyString())).thenAnswer(invocation ->
                    registry.getDescriptor(invocation.getArgument(0)).orElseThrow());
            when(guards.descriptor(anyString(), anyString())).thenAnswer(invocation ->
                    registry.getDescriptor(invocation.getArgument(0)).orElseThrow());
            ProposalTurnPolicy policy = new ProposalTurnPolicy(List.of(required, "todo"), true,
                    "Collect sources", Set.of()).withToolRequirements(List.of(required), Set.of(),
                    name -> registry.getDescriptor(name).map(d -> d.sideEffect() == ToolSideEffect.READ_ONLY)
                            .orElse(false), Set.of());
            ToolPipeline pipeline = mock(ToolPipeline.class);
            when(pipeline.invoke(any(ToolRequest.class))).thenAnswer(invocation -> {
                ToolRequest request = invocation.getArgument(0);
                assertThat(request.allowedTools()).contains(request.name());
                assertThat(request.scope().turnPolicy().denyToolInvocation(request.name(), request.arguments())).isNull();
                ToolResult result = registry.executeResult(request.name(), request.arguments());
                assertThat(result.isSuccess()).as("Fixture must reach its registered handler: %s", result.legacyText())
                        .isEqualTo(expectSuccessfulResults);
                if (result.isSuccess()) successfulReceipts.incrementAndGet();
                return ToolInvocation.executed(request.name(), result);
            });
            ContextCompressor compressor = mock(ContextCompressor.class);
            when(compressor.maybeCompress(anyList(), anyInt(), anyString(), anyInt()))
                    .thenAnswer(invocation -> ContextCompressor.CompressResult.untouched(
                            invocation.getArgument(0), invocation.getArgument(3)));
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
            ReflectionTestUtils.setField(loop, "maxWebExtractCalls", webExtractCap);
            LoopTurnContext.set(policy);
            AgentLoop.setCurrentSession("s_required_budget_closure");
            PermissionContext.force("s_required_budget_closure", initialPermission, ConfirmPolicy.DANGEROUS, true);
            return loop.runOutcome(model, "Collect sources then synthesize the observations.",
                    "整理来源", List.of(), 12, null, null);
        }
    }
}
