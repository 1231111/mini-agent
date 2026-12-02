package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ContextCompressor;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionProperties;
import com.miniagent.agent.core.LoopTurnContext;
import com.miniagent.agent.execution.ToolExecutionGuards;
import com.miniagent.agent.execution.ToolCallContext;
import com.miniagent.agent.execution.ToolInvocation;
import com.miniagent.agent.execution.ToolPipeline;
import com.miniagent.agent.execution.ToolRequest;
import com.miniagent.agent.hook.StopHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.surface.ToolSurface;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.Tool;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolSideEffect;
import com.miniagent.agent.todo.TaskTodoStore;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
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
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercises actual request schemas and the same policy used to admit tool execution. */
class NodeToolInjectionIntegrationTest {
    private static final String LOOKUP = "symbol_lookup";
    private static final String MUTATION = "external_mutation";
    private static final String RECEIPT = "index.html:6202:setAnimationLoop trace-marker";

    @AfterEach
    void clearThreadContexts() {
        AgentLoop.clearCurrentSession();
        LoopTurnContext.clear();
        PermissionContext.clear();
    }

    @Test
    void requiredObservationOutsideCapabilityFamilyIsInFirstRequestAndCanActuallyExecute() {
        Fixture fixture = new Fixture();
        TaskNode node = node("file_read").withRequiredTools(List.of(LOOKUP));
        ProposalTurnPolicy policy = fixture.policy(node);
        assertThat(fixture.router.requirementsFailure(proposal(), new TaskGraph(List.of(node)),
                policy.allowedTools())).isEmpty();

        AgentLoop.LoopOutcome outcome = fixture.run(policy, PermissionMode.ACCEPT_EDITS, (turn, request) -> {
            assertThat(names(request)).contains(LOOKUP).doesNotContain(MUTATION);
            return turn == 0 ? call(LOOKUP, "{}") : answer();
        });

        assertThat(outcome.endReason()).isEqualTo("SUCCESS");
        assertThat(fixture.requests).hasSize(2);
        assertThat(fixture.executed).containsExactly(LOOKUP);
        assertThat(fixture.lookupExecutions).hasValue(1);
        assertThat(outcome.messages().stream().filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).map(ToolExecutionResultMessage::text))
                .anySatisfy(text -> assertThat(text).contains(RECEIPT));
    }

    @Test
    void legacyNodeCanDiscoverObservationThenReceivesSchemaAndPassesTheSameExecutionGate() {
        Fixture fixture = new Fixture();
        ProposalTurnPolicy policy = fixture.policy(node("file_read"));
        assertThat(policy.allowedTools()).doesNotContain(LOOKUP, MUTATION);

        AgentLoop.LoopOutcome outcome = fixture.run(policy, PermissionMode.ACCEPT_EDITS, (turn, request) -> {
            if (turn == 0) {
                assertThat(names(request)).contains("capability_discover").doesNotContain(LOOKUP, MUTATION);
                return call("capability_discover", "{\"tools\":[\"symbol_lookup\"]}");
            }
            assertThat(names(request)).contains(LOOKUP).doesNotContain(MUTATION, "unregistered_tool");
            return turn == 1 ? call(LOOKUP, "{}") : answer();
        });

        assertThat(outcome.endReason()).isEqualTo("SUCCESS");
        assertThat(fixture.requests).hasSize(3);
        assertThat(fixture.executed).containsExactly("capability_discover", LOOKUP);
        assertThat(fixture.lookupExecutions).hasValue(1);
        assertThat(policy.allowedTools()).contains(LOOKUP).doesNotContain(MUTATION);
        assertThat(fixture.policy(node("file_read")).allowedTools()).doesNotContain(LOOKUP);
    }

    @Test
    void revokedRequiredToolStopsBeforeAnyModelRequest() {
        Fixture fixture = new Fixture();
        ProposalTurnPolicy policy = fixture.policy(node("file_read").withRequiredTools(List.of(LOOKUP)));
        fixture.registry.unregister(LOOKUP);

        AgentLoop.LoopOutcome outcome = fixture.run(policy, PermissionMode.ACCEPT_EDITS,
                (turn, request) -> { throw new AssertionError("Must not submit an incomplete tool surface"); });

        assertThat(outcome.endReason()).isEqualTo("FAILURE");
        assertThat(outcome.text()).contains("TOOL_REQUIREMENTS_UNSATISFIED", LOOKUP);
        assertThat(fixture.requests).isEmpty();
        assertThat(fixture.executed).isEmpty();
    }

    @Test
    void permissionFilteredRequirementStopsBeforeAnyModelRequest() {
        Fixture fixture = new Fixture();
        // A registered custom observation has no PLAN_SAFE_TOOLS entry. The final
        // schema check must catch the permission filter rather than trusting Router.
        ProposalTurnPolicy policy = fixture.policy(node("file_read").withRequiredTools(List.of(LOOKUP)));

        AgentLoop.LoopOutcome outcome = fixture.run(policy, PermissionMode.READ_ONLY,
                (turn, request) -> { throw new AssertionError("Permission-filtered schema must stop dispatch"); });

        assertThat(outcome.endReason()).isEqualTo("FAILURE");
        assertThat(outcome.text()).contains("TOOL_REQUIREMENTS_UNSATISFIED", LOOKUP);
        assertThat(fixture.requests).isEmpty();
        assertThat(fixture.lookupExecutions).hasValue(0);
    }

    @Test
    void unavailableBlockedAndSideEffectRequirementsAreExplicitFailures() {
        Fixture fixture = new Fixture();
        for (TaskNode node : List.of(
                node("file_read").withRequiredTools(List.of("unregistered_tool")),
                node("file_read").withRequiredTools(List.of(LOOKUP)).withBlockedTool(LOOKUP),
                node("file_read").withRequiredTools(List.of(MUTATION)))) {
            TaskGraph graph = new TaskGraph(List.of(node));
            List<String> tools = fixture.router.allowedFor(proposal(), graph, true);
            assertThat(fixture.router.requirementsFailure(proposal(), graph, tools))
                    .contains("TOOL_REQUIREMENTS_UNSATISFIED", node.requiredTools().getFirst());
            assertThat(tools).doesNotContain(node.requiredTools().getFirst());
        }
    }

    @Test
    void computeCannotDiscoverWorkspaceObservationsOrDeclareThemIntoItsSurface() {
        Fixture fixture = new Fixture();
        TaskNode node = node("compute").withRequiredTools(List.of(LOOKUP));
        TaskGraph graph = new TaskGraph(List.of(node));

        assertThat(fixture.router.allowedFor(proposal(), graph, true))
                .doesNotContain(LOOKUP, "capability_discover");
        assertThat(fixture.router.discoverableFor(proposal(), graph)).isEmpty();
        assertThat(fixture.policy(node).supportsToolDiscovery()).isFalse();
        assertThat(fixture.router.requirementsFailure(proposal(), graph,
                fixture.router.allowedFor(proposal(), graph, true)))
                .contains("TOOL_REQUIREMENTS_UNSATISFIED", LOOKUP);
    }

    @Test
    void aDiscoveredToolCannotKeepItsGrantAfterRegistrationChangesToAWriter() {
        Fixture fixture = new Fixture();
        ProposalTurnPolicy policy = fixture.policy(node("file_read"));
        assertThat(policy.activateDiscoveredTools(Set.of(LOOKUP, MUTATION, "unregistered_tool")))
                .containsExactly(LOOKUP);
        fixture.registry.unregister(LOOKUP);
        fixture.register(LOOKUP, ToolSideEffect.EXTERNAL_WRITE, ignored -> ToolResult.success("must not execute"));

        assertThat(policy.denyToolInvocation(LOOKUP, "{}")).isNotNull();
        assertThat(fixture.lookupExecutions).hasValue(0);
    }

    @Test
    void discoveryGrantDoesNotLeakIntoAnotherNodeModelRequestInTheSameProcess() {
        Fixture fixture = new Fixture();
        ProposalTurnPolicy first = fixture.policy(node("file_read"));
        AgentLoop.LoopOutcome firstOutcome = fixture.run(first, PermissionMode.ACCEPT_EDITS, (turn, request) -> {
            if (turn == 0) return call("capability_discover", "{\"tools\":[\"symbol_lookup\"]}");
            assertThat(names(request)).contains(LOOKUP);
            return answer();
        });
        assertThat(firstOutcome.endReason()).isEqualTo("SUCCESS");
        assertThat(first.allowedTools()).contains(LOOKUP);
        fixture.requests.clear();
        fixture.executed.clear();

        ProposalTurnPolicy second = fixture.policy(node("file_read").withIdentityAndDependencies("inspect-next", List.of()));
        AgentLoop.LoopOutcome secondOutcome = fixture.run(second, PermissionMode.ACCEPT_EDITS, (turn, request) -> {
            assertThat(names(request)).doesNotContain(LOOKUP, MUTATION);
            return answer();
        });

        assertThat(secondOutcome.endReason()).isEqualTo("SUCCESS");
        assertThat(fixture.requests).hasSize(1);
        assertThat(fixture.executed).isEmpty();
        assertThat(second.allowedTools()).doesNotContain(LOOKUP);
    }

    @Test
    void discoveryCannotExceedEitherTaskPlanOrInheritedToolCallCeiling() {
        for (boolean restrictTaskPlan : List.of(true, false)) {
            Fixture fixture = new Fixture();
            ProposalTurnPolicy policy = fixture.policy(node("file_read"));
            Set<String> restricted = Set.of("read_file", "todo", "capability_discover");
            Set<String> wider = Set.of("read_file", "todo", "capability_discover", LOOKUP);
            TaskPlan plan = new TaskPlan("查找入口", List.copyOf(restrictTaskPlan ? restricted : wider),
                    List.of(), "parent tool ceiling");
            try (ToolCallContext.Binding ignored = ToolCallContext.bind(restrictTaskPlan ? wider : restricted)) {
                AgentLoop.LoopOutcome outcome = fixture.run(policy, PermissionMode.ACCEPT_EDITS, plan, (turn, request) -> {
                    assertThat(names(request)).contains("capability_discover").doesNotContain(LOOKUP, MUTATION);
                    return turn == 0 ? call("capability_discover", "{\"tools\":[\"symbol_lookup\"]}") : answer();
                });
                assertThat(outcome.endReason()).isEqualTo("SUCCESS");
            }
            assertThat(fixture.requests).hasSize(2);
            assertThat(fixture.executed).containsExactly("capability_discover");
            assertThat(fixture.lookupExecutions).hasValue(0);
        }
    }

    private static TaskNode node(String capability) {
        return new TaskNode("inspect", "检索入口并读取命中片段", capability,
                List.of(), List.of(), List.of("entry-facts"), TaskNodeStatus.READY,
                80, DoneWhen.note(), "", "", 0, "");
    }

    private static ActionProposal proposal() {
        return new ActionProposal("proposal", 1, "execution", List.of(new ActionSpec(
                "action", "inspect", "read_file", Map.of("path", "index.html"), "note_required", "")));
    }

    private static List<String> names(ChatRequest request) {
        return request.toolSpecifications().stream().map(spec -> spec.name()).toList();
    }

    private static ChatResponse call(String tool, String arguments) {
        ChatResponse response = mock(ChatResponse.class);
        when(response.aiMessage()).thenReturn(AiMessage.builder().text("")
                .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                        .id("call-" + tool).name(tool).arguments(arguments).build())).build());
        return response;
    }

    private static ChatResponse answer() {
        ChatResponse response = mock(ChatResponse.class);
        when(response.aiMessage()).thenReturn(AiMessage.from("已根据实际工具回执定位入口。"));
        return response;
    }

    private static final class Fixture {
        final ToolRegistry registry = new ToolRegistry();
        final ToolRouter router;
        final List<ChatRequest> requests = new ArrayList<>();
        final List<String> executed = new ArrayList<>();
        final AtomicInteger lookupExecutions = new AtomicInteger();

        Fixture() {
            register("read_file", ToolSideEffect.READ_ONLY, ignored -> ToolResult.success("local file"));
            register("todo", ToolSideEffect.WRITE, ignored -> ToolResult.success("bookkeeping"));
            register(LOOKUP, ToolSideEffect.READ_ONLY, ignored -> {
                lookupExecutions.incrementAndGet();
                return ToolResult.success(RECEIPT);
            });
            register(MUTATION, ToolSideEffect.EXTERNAL_WRITE,
                    ignored -> { throw new AssertionError("Discovery must not authorize mutations"); });
            // Deliberately returns extra names. The caller must independently check
            // registration and descriptor side effects rather than trust this array.
            register("capability_discover", ToolSideEffect.READ_ONLY, ignored -> ToolResult.success(
                    "{\"success\":true,\"tools\":[\"symbol_lookup\",\"external_mutation\",\"unregistered_tool\"]}"));
            router = new ToolRouter(new CapabilityRegistry(registry));
        }

        void register(String name, ToolSideEffect sideEffect,
                      java.util.function.Function<String, ToolResult> handler) {
            registry.register(Tool.builder().name(name).description("injection integration fixture")
                    .parameters("capability_discover".equals(name)
                            ? Map.of("tools", Map.of("type", "array", "items", Map.of("type", "string"))) : Map.of())
                    .sideEffect(sideEffect).idempotent(sideEffect == ToolSideEffect.READ_ONLY)
                    .resultHandler(handler).build());
        }

        ProposalTurnPolicy policy(TaskNode node) {
            TaskGraph graph = new TaskGraph(List.of(node));
            ActionProposal scopedProposal = new ActionProposal("proposal", 1, "execution", List.of(new ActionSpec(
                    "action", node.id(), "read_file", Map.of("path", "index.html"), "note_required", "")));
            return new ProposalTurnPolicy(router.allowedFor(scopedProposal, graph, true), true,
                    node.name(), Set.of()).withToolRequirements(node.requiredTools(),
                    router.discoverableFor(scopedProposal, graph), router::isRegisteredReadOnlyTool);
        }

        AgentLoop.LoopOutcome run(ProposalTurnPolicy policy, PermissionMode permission,
                                  BiFunction<Integer, ChatRequest, ChatResponse> script) {
            return run(policy, permission, null, script);
        }

        AgentLoop.LoopOutcome run(ProposalTurnPolicy policy, PermissionMode permission, TaskPlan taskPlan,
                                  BiFunction<Integer, ChatRequest, ChatResponse> script) {
            String sessionId = "s_node_tool_injection";
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                ChatRequest request = invocation.getArgument(0);
                int turn = requests.size();
                requests.add(request);
                return script.apply(turn, request);
            });
            ExecutionControl control = mock(ExecutionControl.class);
            when(control.afterModelTokens(anyString(), anyLong())).thenReturn(ExecutionControl.StopReason.NONE);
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
            ToolPipeline pipeline = mock(ToolPipeline.class);
            when(pipeline.invoke(any(ToolRequest.class))).thenAnswer(invocation -> {
                ToolRequest request = invocation.getArgument(0);
                assertThat(request.allowedTools()).contains(request.name());
                assertThat(request.scope().turnPolicy()).isSameAs(policy);
                String denied = request.scope().turnPolicy().denyToolInvocation(request.name(), request.arguments());
                assertThat(denied).as("Execution policy must agree with submitted schemas").isNull();
                ToolResult result = registry.executeResult(request.name(), request.arguments());
                assertThat(result.isSuccess()).as("Registered fixture must actually execute: %s %s",
                        request.name(), result.legacyText()).isTrue();
                executed.add(request.name());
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
            LoopTurnContext.set(policy);
            AgentLoop.setCurrentSession(sessionId);
            PermissionContext.force(sessionId, permission, ConfirmPolicy.DANGEROUS, true);
            return loop.runOutcome(model, "Observe the entry point using the declared tools.",
                    "查找入口", List.of(), 8, taskPlan, null);
        }
    }
}
