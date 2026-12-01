package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ModelCallControl;
import com.miniagent.agent.core.TaskExecutionContext;
import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.core.LoopTurnContext;
import com.miniagent.agent.core.LoopTurnPolicy;
import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Regresses failed command evidence passing through the actual planning loop. */
class PlanningLoopCommandFailureRecoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMAND = "python3 -m unittest -v";
    private static final String ASSERTION = "AssertionError: expected merged interval [1, 6]";

    @TempDir
    Path workspace;

    @AfterEach
    void clearContexts() {
        WorkspaceContext.clearAll();
        LoopTurnContext.clear();
        ExecutionTurnContext.clear();
        PermissionContext.clear();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedFrozenCommandEntersGraphRecoveryDespiteLaterSuccessfulTodo(boolean taskScoped) throws Exception {
        WorkspaceContext.setRootOverride(workspace);
        String session = "s_command_failure_" + System.nanoTime();
        String execution = "exec_command_failure_" + System.nanoTime();
        Goal goal = new Goal("command-goal", "Verify the merged interval implementation", "", "code",
                Map.of(), List.of(), List.of());
        TaskNode inventory = new TaskNode("inventory", "Inspect source inventory", "file_read", List.of(),
                List.of(), List.of("source-inventory"), TaskNodeStatus.SUCCESS, 100,
                DoneWhen.note(), "", "", 0, "")
                .withOutput("The implementation and independent test suite were inspected.",
                        Map.of("source-inventory", "solution.py and test_solution.py"))
                .withToolStatus(ToolStatus.SUCCESS);
        TaskNode command = commandNode(List.of("inventory"), List.of("source-inventory"));
        var scopes = mock(com.miniagent.agent.scope.TaskScopeRegistry.class);
        when(scopes.scopeKey(anyString())).thenAnswer(invocation -> {
            String raw = invocation.getArgument(0);
            return raw.equals(session) ? session + "#1" : raw;
        });
        PlannerStateStore store = taskScoped ? new PlannerStateStore(scopes) : new PlannerStateStore();
        StateSnapshot initial = store.init(session, execution, goal,
                new TaskGraph(List.of(inventory, command)), TaskIntent.fromGoal(goal),
                GoalCompiler.CompilationSource.MODEL, false);
        PlannerProperties properties = new PlannerProperties();
        properties.setMaxReplanRetries(0);
        properties.setMaxOuterRounds(8);
        properties.setProposalMaxToolCalls(6);
        GoalCompiler compiler = mock(GoalCompiler.class);
        ChatModel chat = mock(ChatModel.class);
        NodeExecutor executor = mock(NodeExecutor.class);
        when(compiler.resolvePlannerChat(chat)).thenReturn(chat);
        AtomicReference<JsonNode> recoveryPayload = new AtomicReference<>();
        when(chat.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            JsonNode payload = JSON.readTree(((UserMessage) request.messages().get(1)).singleText());
            recoveryPayload.set(payload);
            ObjectNode decision = JSON.createObjectNode().put("schemaVersion", 1);
            for (String field : List.of("sessionId", "executionId", "planVersion", "nodeId")) {
                decision.set(field, payload.path("identity").get(field));
            }
            decision.put("action", "WAIT_FOR_USER")
                    .put("rootCause", "The verifier failed; the current source revision needs inspection.");
            decision.putArray("nextSteps");
            decision.putArray("evidenceNeeded").add("Read the current implementation before choosing a repair.");
            return ChatResponse.builder().aiMessage(AiMessage.from(decision.toString())).build();
        });
        List<String> dispatched = new ArrayList<>();
        ToolResult failure = failedCommand();
        ToolResult successfulTodo = ToolResult.success(JSON.writeValueAsString(
                Map.of("success", true, "action", "list", "items", List.of())));
        doAnswer(invocation -> {
            TaskNode running = store.get(session).orElseThrow().graph().nodes().stream()
                    .filter(node -> node.status() == TaskNodeStatus.RUNNING).findFirst().orElseThrow();
            dispatched.add(running.id());
            assertThat(running.id()).isEqualTo(command.id());
            assertThat(ExecutionTurnContext.current().isValid()).isTrue();
            List<ChatMessage> messages = new ArrayList<>();
            observe("sandbox_exec", arguments(COMMAND), failure, messages);
            observe("todo", JSON.writeValueAsString(Map.of("action", "list")), successfulTodo, messages);
            AgentLoop.LoopOutcome outcome = new AgentLoop.LoopOutcome(
                    "The verifier failed and the task list was refreshed.", "SUCCESS", messages,
                    List.of("sandbox_exec", "todo"), ToolErrorCode.NONE, successfulTodo);
            // Reproduce the masking precondition: the final tool and error both look successful.
            assertThat(outcome.toolsInvoked()).endsWith("todo");
            assertThat(outcome.lastErrorCode()).isEqualTo(ToolErrorCode.NONE);
            assertThat(outcome.lastToolResult().isSuccess()).isTrue();
            return outcome;
        }).when(executor).execute(any(ChatModel.class), anyString(), anyString(), any(), anyList(), anyInt(),
                any(TaskPlan.class), any());

        ToolRouter router = mock(ToolRouter.class);
        when(router.allowedFor(any(ActionProposal.class), any(TaskGraph.class), anyBoolean()))
                .thenReturn(List.of("sandbox_exec", "todo"));
        CapabilityRegistry capabilities = new CapabilityRegistry(new ToolRegistry());
        PlannerMetrics metrics = new PlannerMetrics();
        SessionLock lock = mock(SessionLock.class);
        when(lock.renewSessionLock(anyString(), anyString())).thenReturn(true);
        PlanningLoop loop = new PlanningLoop(properties, compiler, new PlanValidator(properties), store,
                new GraphScheduler(properties), router, new StepEvaluator(properties, metrics, null),
                new RecoveryEngine(store, capabilities, properties), mock(TodoStateProjector.class), executor,
                metrics, lock, mock(ToolSuccessStats.class));
        ExecutionControl control = new ExecutionControl(60_000, 8, 100_000);
        String runToken = "fence";
        control.start(session, null, runToken);
        ReflectionTestUtils.setField(loop, "executionControl", control);
        ReflectionTestUtils.setField(loop, "modelCallControl", new ModelCallControl(control));

        PlanningLoop.RunOutcome outcome;
        String previousSession = AgentLoop.getCurrentSession();
        AgentLoop.setCurrentSession(session);
        try (var run = TaskExecutionContext.bindRun(runToken);
             RecoveryBudget.Scope ignored = RecoveryBudget.bindRound("command-failure-user", true)) {
            outcome = loop.runWithOutcome(chat, "", "Continue checking the implementation", null, List.of(),
                    TaskPlan.of(goal.objective()), session, "fence", execution, null,
                    PlanningRoute.resume("test", "RESUME_EXISTING"));
        } finally {
            control.finish(session, runToken);
            if (previousSession == null) AgentLoop.clearCurrentSession();
            else AgentLoop.setCurrentSession(previousSession);
        }

        StateSnapshot retained = store.get(session).orElseThrow();
        assertThat(outcome.outcome()).as("%s: %s", outcome.reason(), outcome.answer())
                .isEqualTo(PlanningLoop.Outcome.BLOCKED_ON_HUMAN);
        assertThat(outcome.reason()).isEqualTo("RECOVERY_ANALYSIS_BLOCKED");
        assertThat(retained.planVersion()).isEqualTo(initial.planVersion());
        assertThat(retained.recoveryCount()).isEqualTo(initial.recoveryCount());
        assertThat(retained.graph().byId("inventory")).isEqualTo(inventory);
        TaskNode waiting = retained.graph().byId(command.id());
        assertThat(waiting.status()).isEqualTo(TaskNodeStatus.AWAITING_CONFIRM);
        assertThat(waiting.toolStatus()).isEqualTo(ToolStatus.FAILED);
        assertThat(waiting.doneWhen()).isEqualTo(command.doneWhen());
        assertThat(dispatched).containsExactly(command.id());
        JsonNode payload = recoveryPayload.get();
        assertThat(payload).isNotNull();
        assertThat(payload.path("kind").asText()).isEqualTo("UNTRUSTED_RECOVERY_DATA");
        assertThat(payload.path("failure").path("tool").asText()).isEqualTo("sandbox_exec");
        assertThat(payload.path("failure").path("class").asText()).isEqualTo("REWRITE_GRAPH");
        assertThat(payload.path("identity").path("nodeId").asText()).isEqualTo(command.id());
        assertThat(payload.path("identity").path("sessionId").asText()).isEqualTo(retained.sessionId());
        assertThat(payload.path("identity").path("planVersion").asLong()).isEqualTo(initial.planVersion());
        assertThat(payload.path("executionEvidence").path("completeness").path("complete").asBoolean())
                .isTrue();
        JsonNode observations = payload.path("executionEvidence").path("observations");
        assertThat(observations).hasSize(1);
        JsonNode failedObservation = observations.get(0);
        assertThat(failedObservation.path("toolName").asText()).isEqualTo("sandbox_exec");
        assertThat(failedObservation.path("errorCode").asText()).isEqualTo("EXECUTION_FAILED");
        assertThat(failedObservation.path("success").asBoolean()).isFalse();
        assertThat(failedObservation.path("receipt").asText()).contains(ASSERTION);
        assertThat(JSON.readTree(failedObservation.path("arguments").asText()).path("command").asText())
                .isEqualTo(COMMAND);
        assertThat(ExecutionEvidence.fromEnvelope(waiting.output()).observations()).hasSize(1)
                .first().satisfies(observation -> assertThat(observation.receipt()).contains(ASSERTION));
        verify(chat).chat(any(ChatRequest.class));
        verify(executor).execute(any(ChatModel.class), anyString(), anyString(), any(), anyList(), anyInt(),
                any(TaskPlan.class), any());
        verify(executor, never()).continueNode(any(ChatModel.class), anyList(), anyString(), anyInt(),
                any(TaskPlan.class), any());
        verify(executor, never()).executeBoundInvocation(anyString(), anyString());
        verify(compiler, never()).compileWithCorrection(any(ChatModel.class), anyString(), any(TaskPlan.class),
                anyString(), anyList(), any(TaskGraph.class));
        assertThat(store.events(session)).noneMatch(event -> event.type() == DomainEventType.RECOVERY_APPLIED);
    }

    @Test
    void latestSuccessfulFrozenCommandSupersedesEarlierFailure() throws Exception {
        List<ChatMessage> messages = new ArrayList<>();
        addReceipt(messages, "sandbox_exec", arguments(COMMAND), failedCommand());
        addReceipt(messages, "sandbox_exec", arguments(COMMAND),
                ToolResult.success("{\"success\":true,\"exitCode\":0,\"output\":\"OK\"}"));
        addReceipt(messages, "sandbox_exec", arguments("python3 -m other_tests"), failedCommand());

        assertThat(PlanningLoop.failedFrozenCommand(commandNode(List.of(), List.of()),
                PlanningLoop.toolExecutionReceipts(messages))).isNull();
    }

    @Test
    void unrelatedSuccessfulCommandDoesNotHideLatestFrozenCommandFailure() throws Exception {
        List<ChatMessage> messages = new ArrayList<>();
        addReceipt(messages, "sandbox_exec", arguments(COMMAND), failedCommand());
        addReceipt(messages, "sandbox_exec", arguments("python3 --version"), ToolResult.success("Python 3.12"));

        StepEvaluator.CommandReceipt failed = PlanningLoop.failedFrozenCommand(
                commandNode(List.of(), List.of()), PlanningLoop.toolExecutionReceipts(messages));

        assertThat(failed).isNotNull();
        assertThat(JSON.readTree(failed.arguments()).path("command").asText()).isEqualTo(COMMAND);
        assertThat(failed.result().errorCode()).isEqualTo(ToolErrorCode.EXECUTION_FAILED);
    }

    private static TaskNode commandNode(List<String> dependencies, List<String> inputs) {
        return new TaskNode("verify", "Run the independent test suite", "shell", dependencies, inputs,
                List.of(), TaskNodeStatus.PENDING, 90, DoneWhen.command(COMMAND), "", "", 0, "");
    }

    private static ToolResult failedCommand() {
        ObjectNode result = JSON.createObjectNode().put("success", false).put("status", "failed")
                .put("errorCode", "EXECUTION_FAILED").put("error", "sandbox command exited with 1")
                .put("retriable", false).put("kind", "SANDBOX_EXECUTION").put("exitCode", 1)
                .put("exit_code", 1).put("dispatched", true).put("cleanupConfirmed", true)
                .put("output", ASSERTION);
        return ToolResult.fromLegacy(result.toString());
    }

    private static String arguments(String command) throws Exception {
        return JSON.writeValueAsString(Map.of("command", command));
    }

    private static void observe(String tool, String arguments, ToolResult result, List<ChatMessage> messages) {
        LoopTurnPolicy policy = LoopTurnContext.current();
        assertThat(policy.denyToolInvocation(tool, arguments)).isNull();
        policy.observeToolOutcome(tool, arguments, result);
        addReceipt(messages, tool, arguments, result);
    }

    private static void addReceipt(List<ChatMessage> messages, String tool, String arguments, ToolResult result) {
        String id = "call-" + messages.size();
        messages.add(AiMessage.builder().text("").toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                .id(id).name(tool).arguments(arguments).build())).build());
        messages.add(ToolExecutionResultMessage.from(id, tool, result.legacyText()));
    }
}
