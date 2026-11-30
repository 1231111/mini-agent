package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.core.*;
import com.miniagent.agent.execution.*;
import com.miniagent.agent.hook.StopHookChain;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.*;
import com.miniagent.agent.surface.ToolSurface;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.*;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.common.permission.ExecPolicy;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real planner, executor, ReAct loop, pipeline, journal and file observations; only models are scripted. */
class PlanningLoopRealRecoveryChainTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CRITERION = "业务数据必须包含已核验的有效值";
    private static final String GOOD = "verified-value-42";

    @TempDir Path workspace;

    @Test
    void failedBusinessAcceptanceReplansAndReadsCorrectSourceWithoutRepeatingPredecessor() throws Exception {
        Files.writeString(workspace.resolve("inventory.txt"), "inventory confirmed\n");
        Files.writeString(workspace.resolve("stale.txt"), "obsolete-value\n");
        Files.writeString(workspace.resolve("current.txt"), GOOD + "\n");
        WorkspaceContext.setRootOverride(workspace);
        String session = "real-recovery-" + UUID.randomUUID();
        String execution = "execution-" + UUID.randomUUID();

        ToolRegistry registry = new ToolRegistry(false);
        BuiltinTools builtins = new BuiltinTools();
        ReflectionTestUtils.setField(builtins, "registry", registry);
        ReflectionTestUtils.invokeMethod(builtins, "registerFileTools");
        SessionPermissionStore permissions = new SessionPermissionStore();
        permissions.setMode(session, PermissionMode.ACCEPT_EDITS);
        permissions.setConfirmPolicy(session, ConfirmPolicy.AUTO);
        permissions.setExecPolicyOverride(session, ExecPolicy.ALLOW);
        PermissionContext.force(session, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        AgentLoop.setCurrentSession(session);
        ExecutionControl control = new ExecutionControl(60_000L, 100, 100_000L);
        control.start(session);
        FileActionJournal journal = new FileActionJournal(new AgentDataPaths(workspace.resolve("data").toString()));
        ReflectionTestUtils.invokeMethod(journal, "initialize");
        try {
            ToolExecutionGuards guards = new ToolExecutionGuards(registry, new AgentToolsProperties());
            ToolPipeline pipeline = new ToolPipeline(control, new ToolHookChain(List.of()), permissions,
                    journal, guards, registry, new ExecPolicyService("allow", "", permissions));
            ToolSurface surface = new ToolSurface();
            ReflectionTestUtils.setField(surface, "toolRegistry", registry);
            TaskTodoStore todos = new TaskTodoStore(workspace.resolve("todos").toString());
            ContextCompressor compressor = new ContextCompressor();
            ReflectionTestUtils.setField(compressor, "tokenEstimator", new TokenEstimator());
            ReflectionTestUtils.setField(compressor, "preMessageThreshold", 0.5d);
            ReflectionTestUtils.setField(compressor, "emergencyThreshold", 0.9d);
            AgentLoop agent = new AgentLoop();
            ReflectionTestUtils.setField(agent, "toolRegistry", registry);
            ReflectionTestUtils.setField(agent, "toolSurface", surface);
            ReflectionTestUtils.setField(agent, "toolExecutionGuards", guards);
            ReflectionTestUtils.setField(agent, "toolPipeline", pipeline);
            ReflectionTestUtils.setField(agent, "executionControl", control);
            ReflectionTestUtils.setField(agent, "executionProperties", new ExecutionProperties());
            ReflectionTestUtils.setField(agent, "contextCompressor", compressor);
            ReflectionTestUtils.setField(agent, "taskTodoStore", todos);
            ReflectionTestUtils.setField(agent, "stopHookChain", new StopHookChain(List.of()));

            PlannerProperties properties = new PlannerProperties();
            properties.setMaxOuterRounds(8);
            properties.setMaxReplanRetries(0);
            PlannerStateStore store = new PlannerStateStore();
            Goal goal = new Goal("business-goal", "核验业务数据", "", "research", Map.of(),
                    List.of(), List.of(CRITERION));
            TaskNode inventory = node("inventory", "业务资料清单", List.of(), List.of(),
                    "inventory", DoneWhen.note());
            TaskNode inspect = node("inspect", "业务数据核验", List.of("inventory"), List.of("inventory"),
                    "facts", new DoneWhen(DoneWhen.NOTE, CRITERION, ""));
            StateSnapshot initial = store.init(session, execution, goal, new TaskGraph(List.of(inventory, inspect)),
                    TaskIntent.fromGoal(goal), GoalCompiler.CompilationSource.MODEL, false);
            AtomicInteger judgeFailures = new AtomicInteger();
            AtomicInteger judgePasses = new AtomicInteger();
            AtomicInteger calls = new AtomicInteger();
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenAnswer(call -> {
                ChatRequest request = call.getArgument(0);
                for (ChatMessage message : request.messages()) {
                    if (!(message instanceof UserMessage user)) continue;
                    String text = user.singleText();
                    if (text == null || !text.startsWith("{")) continue;
                    JsonNode data = JSON.readTree(text);
                    if ("UNTRUSTED_RECOVERY_DATA".equals(data.path("kind").asText())) {
                        JsonNode identity = data.path("identity");
                        ObjectNode decision = JSON.createObjectNode().put("schemaVersion", 1);
                        for (String field : List.of("sessionId", "executionId", "planVersion", "nodeId"))
                            decision.set(field, identity.get(field));
                        decision.put("action", "REPLAN").put("rootCause", "已读数据未满足冻结条件，需要读取现行来源");
                        decision.putArray("nextSteps").add("读取现行业务数据并重新核验");
                        decision.putArray("evidenceNeeded").add("现行数据的真实读取回执");
                        return response(decision.toString());
                    }
                    if ("UNTRUSTED_ACCEPTANCE_DATA".equals(data.path("kind").asText())) {
                        String evidence = data.path("evidence").asText();
                        boolean passed = evidence.contains(GOOD);
                        if (passed) judgePasses.incrementAndGet(); else {
                            assertThat(evidence).contains("obsolete-value");
                            judgeFailures.incrementAndGet();
                        }
                        ObjectNode verdict = JSON.createObjectNode().put("schemaVersion", 1)
                                .put("criterionId", data.path("criterionId").asText())
                                .put("verdict", passed ? "PASS" : "FAIL")
                                .put("kind", passed ? "NONE" : "ARTIFACT_DEFECT")
                                .put("reason", passed ? "读取回执含有效值" : "读取回执显示旧值")
                                .put("nextAction", passed ? "NONE" : "FIX_ARTIFACT");
                        verdict.putArray("missingEvidence");
                        return response(verdict.toString());
                    }
                }
                if (request.messages().stream().filter(UserMessage.class::isInstance)
                        .map(UserMessage.class::cast).map(UserMessage::singleText)
                        .anyMatch(text -> text != null && text.contains("**修正要求**"))) {
                    return response(JSON.writeValueAsString(Map.of(
                            "taskType", "research", "objective", goal.objective(),
                            "constraints", List.of(), "successCriteria", List.of(CRITERION),
                            "intent", Map.of("objective", goal.objective(), "deliverables", List.of(),
                                    "inputs", List.of(), "constraints", List.of(), "exclusions", List.of(),
                                    "acceptanceCriteria", List.of(CRITERION), "needsClarification", false,
                                    "clarificationQuestion", ""),
                            "nodes", List.of(Map.of("id", "current", "name", "现行业务数据核验",
                                    "capability", "file_read", "dependsOn", List.of("inventory"),
                                    "inputs", List.of("inventory"), "outputs", List.of("facts"),
                                    "priority", 50, "toolArguments", Map.of("offset", 1),
                                    "doneWhen", Map.of("type", DoneWhen.NOTE, "criteria", CRITERION))))));
                }
                TaskNode running = store.get(session).orElseThrow().graph().nodes().stream()
                        .filter(node -> node.status() == TaskNodeStatus.RUNNING).findFirst().orElseThrow();
                boolean hasReceipt = request.messages().stream().anyMatch(ToolExecutionResultMessage.class::isInstance);
                if (hasReceipt) return response("本步骤已读取实际业务数据。");
                String path = running.id().equals("inventory") ? "inventory.txt"
                        : running.id().equals("inspect") ? "stale.txt" : "current.txt";
                ToolExecutionRequest tool = ToolExecutionRequest.builder().id("read-" + calls.incrementAndGet())
                        .name("read_file").arguments(JSON.writeValueAsString(Map.of("path", path))).build();
                return ChatResponse.builder().aiMessage(AiMessage.builder().text("")
                        .toolExecutionRequests(List.of(tool)).build()).build();
            });
            LlmJudgeTodoValidator judge = new LlmJudgeTodoValidator();
            ReflectionTestUtils.setField(judge, "chatModel", model);
            PlannerMetrics metrics = new PlannerMetrics();
            CapabilityRegistry capabilities = new CapabilityRegistry(registry);
            PlanningLoop planner = new PlanningLoop(properties, new GoalCompiler(properties),
                    new PlanValidator(properties), store, new GraphScheduler(properties), new ToolRouter(capabilities),
                    new StepEvaluator(properties, metrics, judge), new RecoveryEngine(store, capabilities, properties),
                    new TodoStateProjector(todos), new NodeExecutor(agent, pipeline), metrics,
                    (sid, fence) -> session.equals(sid) && "fence".equals(fence), new ToolSuccessStats());

            PlanningLoop.RunOutcome outcome = planner.runWithOutcome(model, "", "核验业务数据", null, List.of(),
                    TaskPlan.of(goal.objective()), session, "fence", execution, null,
                    PlanningRoute.resume("test", "RESUME_EXISTING"));
            StateSnapshot completed = store.get(session).orElseThrow();
            assertThat(outcome.outcome()).as("%s: %s", outcome.reason(), outcome.answer())
                    .isEqualTo(PlanningLoop.Outcome.COMPLETED);
            assertThat(completed.graph().allTerminalSuccess()).isTrue();
            assertThat(completed.planVersion()).isGreaterThan(initial.planVersion());
            assertThat(completed.graph().byId("inventory").output()).contains("inventory confirmed");
            assertThat(completed.graph().nodes()).anySatisfy(node -> {
                assertThat(node.outputs()).contains("facts");
                assertThat(node.output()).contains(GOOD);
            });
            assertThat(judgeFailures).hasValue(1);
            assertThat(judgePasses.get()).isPositive();
            assertThat(calls).hasValue(3);
            assertThat(journal.unresolved()).isEmpty();
            List<JsonNode> records = Files.readAllLines(workspace.resolve("data/executor/action-journal.jsonl"))
                    .stream().map(line -> {
                        try { return JSON.readTree(line); }
                        catch (Exception e) { throw new IllegalStateException(e); }
                    }).toList();
            assertThat(records).filteredOn(record -> "read_file".equals(record.path("toolName").asText())
                    && "SUCCEEDED".equals(record.path("status").asText())).hasSize(3);
        } finally {
            journal.close();
            WorkspaceContext.clearAll();
            AgentLoop.clearCurrentSession();
            LoopTurnContext.clear();
            ExecutionTurnContext.clear();
            PermissionContext.clear();
        }
    }

    private static TaskNode node(String id, String name, List<String> deps, List<String> inputs,
                                 String output, DoneWhen doneWhen) {
        return new TaskNode(id, name, "file_read", deps, inputs, List.of(output), TaskNodeStatus.PENDING,
                50, doneWhen, "", "", 0, "");
    }

    private static ChatResponse response(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }
}
