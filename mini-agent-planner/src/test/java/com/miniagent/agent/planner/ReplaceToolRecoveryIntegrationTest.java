package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ContextCompressor;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionProperties;
import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.execution.AgentToolsProperties;
import com.miniagent.agent.execution.FileActionJournal;
import com.miniagent.agent.execution.ToolExecutionGuards;
import com.miniagent.agent.execution.ToolPipeline;
import com.miniagent.agent.hook.StopHookChain;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.ExecPolicyService;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.surface.ToolSurface;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.tool.ToolParams;
import com.miniagent.agent.tool.impl.ReadFileParams;
import com.miniagent.common.io.AgentDataPaths;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Scripted model; planner, agent loop, permission pipeline, journal and tool handlers are real. */
class ReplaceToolRecoveryIntegrationTest {
    @TempDir Path workspace;

    @AfterEach void cleanup() {
        AgentLoop.clearCurrentSession();
        PermissionContext.clear();
        com.miniagent.agent.core.LoopTurnContext.clear();
        com.miniagent.agent.core.ExecutionTurnContext.clear();
        WorkspaceContext.clearAll();
    }

    @Test void failedBoundToolIsReplacedAndRealAlternativePassesFrozenAcceptance() throws Exception {
        runRecovery(true, false);
    }

    @Test void hardProposalRejectsModelRepeatingBlockedTool() throws Exception {
        runRecovery(true, true);
    }

    @Test void softProposalStillRejectsModelRepeatingBlockedTool() throws Exception {
        runRecovery(false, true);
    }

    private void runRecovery(boolean hardProposal, boolean attemptBlockedTool) throws Exception {
        String session = "replace-tool";
        String execution = "execution";
        Files.writeString(workspace.resolve("input.txt"), "verified source facts");
        WorkspaceContext.setRootOverride(workspace);
        WorkspaceContext.setSessionOverride(session);
        AgentLoop.setCurrentSession(session);
        PermissionContext.force(session, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger alternativeCalls = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry();
        registry.registerStructured("read_file", "unavailable first source", ToolParams.generateSchema(ReadFileParams.class), raw -> {
            firstCalls.incrementAndGet();
            return ToolResult.failure(ToolErrorCode.UNKNOWN_TOOL, "source adapter unavailable", false);
        });
        registry.registerStructured("search_code", "read source via alternative adapter", Map.of(), raw -> {
            alternativeCalls.incrementAndGet();
            try { return ToolResult.success(Files.readString(workspace.resolve("input.txt"))); }
            catch (Exception failure) { throw new IllegalStateException(failure); }
        });
        ExecutionControl controls = new ExecutionControl(60_000L, 100, 100_000L);
        controls.start(session);
        SessionPermissionStore permissions = new SessionPermissionStore();
        permissions.setMode(session, PermissionMode.ACCEPT_EDITS);
        permissions.setConfirmPolicy(session, ConfirmPolicy.AUTO);
        ToolExecutionGuards guards = new ToolExecutionGuards(registry, new AgentToolsProperties());
        FileActionJournal journal = new FileActionJournal(new AgentDataPaths(workspace.resolve("state").toString()));
        ReflectionTestUtils.invokeMethod(journal, "initialize");
        try {
            ToolPipeline pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), permissions, journal,
                    guards, registry, new ExecPolicyService("allow", "", permissions));
            ToolSurface surface = new ToolSurface();
            ReflectionTestUtils.setField(surface, "toolRegistry", registry);
            ContextCompressor compressor = mock(ContextCompressor.class);
            when(compressor.maybeCompress(anyList(), anyInt(), anyString(), anyInt()))
                    .thenAnswer(invocation -> ContextCompressor.CompressResult.untouched(
                            invocation.getArgument(0), invocation.getArgument(3)));
            AgentLoop agent = new AgentLoop();
            ReflectionTestUtils.setField(agent, "toolRegistry", registry);
            ReflectionTestUtils.setField(agent, "toolSurface", surface);
            ReflectionTestUtils.setField(agent, "toolExecutionGuards", guards);
            ReflectionTestUtils.setField(agent, "toolPipeline", pipeline);
            ReflectionTestUtils.setField(agent, "executionControl", controls);
            ReflectionTestUtils.setField(agent, "executionProperties", new ExecutionProperties());
            ReflectionTestUtils.setField(agent, "contextCompressor", compressor);
            ReflectionTestUtils.setField(agent, "streamingChatModel", mock(StreamingChatModel.class));
            ReflectionTestUtils.setField(agent, "taskTodoStore", mock(TaskTodoStore.class));
            ReflectionTestUtils.setField(agent, "stopHookChain", new StopHookChain(List.of()));
            NodeExecutor executor = new NodeExecutor(agent, pipeline);
            ChatModel model = mock(ChatModel.class);
            AtomicInteger modelCalls = new AtomicInteger();
            when(model.chat(any(ChatRequest.class))).thenAnswer(call -> {
                int number = modelCalls.incrementAndGet();
                AiMessage response = attemptBlockedTool && number == 1
                        ? AiMessage.builder().text("").toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                            .id("blocked").name("read_file").arguments("{\"path\":\"input.txt\"}").build())).build()
                        : number == (attemptBlockedTool ? 2 : 1)
                        ? AiMessage.builder().text("").toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                            .id("alternative").name("search_code").arguments("{}").build())).build()
                        : AiMessage.from("verified source facts");
                return ChatResponse.builder().aiMessage(response).build();
            });
            PlannerProperties properties = new PlannerProperties();
            properties.setMaxOuterRounds(8);
            properties.setHardProposal(hardProposal);
            PlannerStateStore store = new PlannerStateStore();
            Goal goal = new Goal("goal", "inspect the source", "", "research", Map.of(), List.of(), List.of());
            DoneWhen frozen = DoneWhen.note();
            TaskNode inspect = new TaskNode("inspect", "inspect source", "file_read", List.of(), List.of(),
                    List.of(), TaskNodeStatus.PENDING, 90, frozen, "", Map.of("path", "input.txt"),
                    "", List.of(), "", 0, "");
            StateSnapshot initial = store.init(session, execution, goal, new TaskGraph(List.of(inspect)),
                    TaskIntent.fromGoal(goal));
            CapabilityRegistry capabilities = new CapabilityRegistry(registry);
            SessionLock sessionLock = mock(SessionLock.class);
            when(sessionLock.renewSessionLock(anyString(), anyString())).thenReturn(true);
            PlannerMetrics metrics = new PlannerMetrics();
            var diagnoses = new java.util.ArrayList<FailureDiagnosis>();
            RecoveryEngine recovery = spy(new RecoveryEngine(store, capabilities, properties));
            doAnswer(invocation -> {
                FailureDiagnosis diagnosis = (FailureDiagnosis) invocation.callRealMethod();
                diagnoses.add(diagnosis);
                return diagnosis;
            }).when(recovery).diagnose(any(TaskNode.class), anyString(), anyString(), any(ToolErrorCode.class));
            PlanningLoop planner = new PlanningLoop(properties, mock(GoalCompiler.class), new PlanValidator(properties),
                    store, new GraphScheduler(properties), new ToolRouter(capabilities),
                    new StepEvaluator(properties, metrics, null), recovery,
                    mock(TodoStateProjector.class), executor, metrics, sessionLock, mock(ToolSuccessStats.class));

            PlanningLoop.RunOutcome outcome;
            try (RecoveryBudget.Scope ignored = RecoveryBudget.bindRound("user-round", true)) {
                outcome = planner.runWithOutcome(model, "", "inspect the source", null, List.of(),
                        TaskPlan.of(goal.objective()), session, "fence", execution, null,
                        PlanningRoute.resume("test", "resume"));
            }
            StateSnapshot completed = store.get(session).orElseThrow();
            assertThat(outcome.outcome()).as("%s: %s; diagnoses=%s; state=%s; events=%s",
                            outcome.reason(), outcome.answer(), diagnoses, completed, store.events(session))
                    .isEqualTo(PlanningLoop.Outcome.COMPLETED);
            assertThat(firstCalls).hasValue(1);
            assertThat(alternativeCalls).hasValue(1);
            assertThat(modelCalls).hasValue(attemptBlockedTool ? 3 : 2);
            assertThat(completed.planVersion()).isGreaterThan(initial.planVersion());
            assertThat(completed.graph().byId("inspect").blockedTools()).contains("read_file");
            assertThat(completed.graph().byId("inspect").doneWhen()).isEqualTo(frozen);
            assertThat(completed.graph().byId("inspect").status()).isEqualTo(TaskNodeStatus.SUCCESS);
            assertThat(completed.graph().byId("inspect").toolStatus()).isEqualTo(ToolStatus.SUCCESS);
            assertThat(store.events(session)).anySatisfy(event -> {
                assertThat(event.type()).isEqualTo(DomainEventType.RECOVERY_APPLIED);
                assertThat(event.payload()).containsEntry("class", "REPLACE_TOOL");
            });
        } finally { journal.close(); }
    }
}
