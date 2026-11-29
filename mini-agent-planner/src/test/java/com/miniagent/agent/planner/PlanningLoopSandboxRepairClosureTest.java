package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.core.LoopTurnContext;
import com.miniagent.agent.core.LoopTurnPolicy;
import com.miniagent.agent.core.NodeExecutor;
import com.miniagent.agent.core.TaskExecutionContext;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.sandbox.ContainerRuntime;
import com.miniagent.agent.sandbox.ContainerSandboxExecutor;
import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.PathGuard;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Contract integration, not a Docker or live-model acceptance test. The actual planning loop,
 * file tools, recovery validators, source snapshots, receipt signing and receipt verification run.
 * Only node/model decisions and the container control plane are scripted; no command is executed.
 */
class PlanningLoopSandboxRepairClosureTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMAND = "python3 -m unittest -v";
    private static final String BROKEN_SOURCE = "def merge_intervals(intervals):\n    return intervals\n";
    private static final String REPAIRED_SOURCE = """
            def merge_intervals(intervals):
                merged = []
                for start, end in sorted(intervals):
                    if merged and start <= merged[-1][1]:
                        merged[-1][1] = max(merged[-1][1], end)
                    else:
                        merged.append([start, end])
                return merged
            """;
    private static final String TEST_SOURCE = """
            import unittest
            from solution import merge_intervals

            class IntervalTests(unittest.TestCase):
                def test_overlaps(self):
                    self.assertEqual([[1, 6]], merge_intervals([[1, 3], [2, 6]]))
            """;
    private static final String ASSERTION = "AssertionError: [[1, 6]] != [[1, 3], [2, 6]]";

    @Test
    void failedSandboxReplansReadsRepairsOriginalSourceAndReverifiesCurrentSignedReceipt(@TempDir Path data)
            throws Exception {
        String previousData = System.getProperty("miniagent.data.dir");
        Path previousRoot = WorkspaceContext.getRootOverride();
        String previousSession = WorkspaceContext.getSessionOverride();
        boolean previousLocalAccess = PathGuard.isLocalFilesystemAccess();
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "default"));
             var task = TaskExecutionContext.bind(41L)) {
            Path realData = data.toRealPath();
            System.setProperty("miniagent.data.dir", realData.toString());
            Path workspace = Files.createDirectories(realData.resolve("workspace/7")).toRealPath();
            WorkspaceContext.setRootOverride(workspace);
            WorkspaceContext.setSessionOverride("sandbox-repair-session");
            PathGuard.setLocalFilesystemAccess(false);
            PermissionContext.force("sandbox-repair-session", PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
            Files.writeString(workspace.resolve("test_solution.py"), TEST_SOURCE);
            Scenario scenario = new Scenario(workspace);

            PlanningLoop.RunOutcome outcome;
            try (RecoveryBudget.Scope ignored = RecoveryBudget.bindRound("sandbox-repair-user", true)) {
                outcome = scenario.loop.runWithOutcome(scenario.chat, "", scenario.goal.objective(), null,
                        List.of(), scenario.plan, scenario.session, "fence", scenario.execution, null,
                        PlanningRoute.resume("contract integration", "RESUME_EXISTING"));
            }

            StateSnapshot completed = scenario.current();
            assertThat(outcome.outcome()).as("%s: %s; graph=%s", outcome.reason(), outcome.answer(), completed.graph())
                    .isEqualTo(PlanningLoop.Outcome.COMPLETED);
            assertThat(completed.graph().allTerminalSuccess()).isTrue();
            assertThat(completed.planVersion()).isEqualTo(scenario.initial.planVersion() + 1);
            assertThat(completed.recoveryCount()).isEqualTo(scenario.initial.recoveryCount() + 1);
            assertThat(completed.graph().byId("source")).isEqualTo(scenario.originalSourceReceipt.get());
            JsonNode originalWrite = JSON.readTree(completed.graph().byId("source").output());
            assertThat(originalWrite.path("success").asBoolean()).isTrue();
            assertThat(originalWrite.path("bytes_written").asInt()).isEqualTo(BROKEN_SOURCE.getBytes(StandardCharsets.UTF_8).length);
            assertThat(originalWrite.path("path").asText()).endsWith("/solution.py");
            assertThat(completed.goal()).isEqualTo(scenario.goal);
            assertThat(completed.intent()).isEqualTo(scenario.intent);
            assertThat(Files.readString(workspace.resolve("solution.py"))).isEqualTo(REPAIRED_SOURCE);
            assertThat(Files.readString(workspace.resolve("test_solution.py"))).isEqualTo(TEST_SOURCE);
            assertThat(scenario.dispatches).containsExactly("source", "verify", "source-observation",
                    "solution-revision-2", "test-results", "final-summary");
            assertThat(scenario.runtime.stagedSources).containsExactly(BROKEN_SOURCE, REPAIRED_SOURCE);
            assertThat(scenario.runtime.commands).containsExactly(COMMAND + "\n", COMMAND + "\n");
            assertThat(scenario.runtime.starts).isEqualTo(2);
            assertThat(scenario.runtime.removals).isEqualTo(2);
            assertThat(scenario.sandboxReceipts).hasSize(2);
            JsonNode failedReceipt = JSON.readTree(scenario.sandboxReceipts.get(0));
            JsonNode successfulReceipt = JSON.readTree(scenario.sandboxReceipts.get(1));
            assertThat(failedReceipt.path("success").asBoolean()).isFalse();
            assertThat(failedReceipt.path("errorCode").asText()).isEqualTo("EXECUTION_FAILED");
            assertThat(failedReceipt.path("output").asText()).contains(ASSERTION);
            assertThat(successfulReceipt.path("success").asBoolean()).isTrue();
            assertThat(successfulReceipt.path("sourceSnapshotSha256").asText())
                    .isNotEqualTo(failedReceipt.path("sourceSnapshotSha256").asText());
            assertThat(successfulReceipt.path("sourceSnapshotSha256").asText())
                    .isEqualTo(successfulReceipt.path("stagingSnapshotSha256").asText())
                    .isEqualTo(successfulReceipt.path("sourceSnapshotAfterSha256").asText());
            assertThat(successfulReceipt.path("receiptHmacSha256").asText()).matches("[a-f0-9]{64}");
            TaskNode retest = completed.graph().nodes().stream()
                    .filter(node -> node.outputs().contains("test-results")).findFirst().orElseThrow();
            TaskNode revision = completed.graph().nodes().stream()
                    .filter(node -> node.outputs().contains("solution-revision-2")).findFirst().orElseThrow();
            assertThat(retest.doneWhen()).isEqualTo(DoneWhen.command(COMMAND));
            assertThat(retest.dependsOn()).containsExactly(revision.id());
            assertThat(revision.doneWhen().path()).isEqualTo("solution.py");
            assertThat(revision.outputs()).containsExactly("solution-revision-2");
            assertThat(retest.output()).isEqualTo(scenario.sandboxReceipts.get(1));
            JsonNode commandBinding = JSON.readTree(retest.outputBindings().get("__command_receipt"));
            assertThat(commandBinding.path("tool").asText()).isEqualTo("sandbox_exec");
            assertThat(commandBinding.path("command").asText()).isEqualTo(COMMAND);
            // A live command result and final graph acceptance must both verify the genuine receipt.
            verify(scenario.sandbox, atLeast(2)).verifyCurrentReceipt(scenario.sandboxReceipts.get(1), COMMAND);
            assertThat(scenario.sandbox.verifyCurrentReceipt(retest.output(), COMMAND)).isTrue();
            assertThat(scenario.evaluator.evaluateGraph(completed.goal(), completed.graph(), completed).ok()).isTrue();
            assertThat(completed.execution()).containsKey("graphAcceptedPlanVersion")
                    .containsKey("graphAcceptedCodeReviewHash");
            assertThat(scenario.store.events(scenario.session)).filteredOn(event ->
                    event.type() == DomainEventType.RECOVERY_APPLIED).singleElement().satisfies(event ->
                    assertThat(event.payload()).containsEntry("class", "REWRITE_GRAPH")
                            .containsEntry("tool", "sandbox_exec").containsEntry("llmReplan", true));
            assertRecoveryEvidence(scenario);
            assertThat(scenario.reviewPayload.get().path("kind").asText()).isEqualTo("UNTRUSTED_CODE_DIFF");
            assertThat(scenario.reviewPayload.get().path("diff").asText()).contains("solution.py", "merged.append");
            verify(scenario.compiler).compileWithCorrection(eq(scenario.chat), anyString(), any(TaskPlan.class),
                    anyString(), anyList(), any(TaskGraph.class));
            verify(scenario.chat).chat(any(ChatRequest.class));
            verify(scenario.reviewModel).chat(any(ChatRequest.class));
            verify(scenario.executor, times(6)).execute(any(ChatModel.class), anyString(), anyString(), any(),
                    anyList(), anyInt(), any(TaskPlan.class), any());
            verify(scenario.executor, never()).executeBoundInvocation(anyString(), anyString());
            verify(scenario.executor, never()).continueNode(any(ChatModel.class), anyList(), anyString(),
                    anyInt(), any(TaskPlan.class), any());
        } finally {
            if (previousData == null) System.clearProperty("miniagent.data.dir");
            else System.setProperty("miniagent.data.dir", previousData);
            WorkspaceContext.clearAll();
            WorkspaceContext.setRootOverride(previousRoot);
            WorkspaceContext.setSessionOverride(previousSession);
            PathGuard.setLocalFilesystemAccess(previousLocalAccess);
            LoopTurnContext.clear();
            ExecutionTurnContext.clear();
            PermissionContext.clear();
        }
    }

    private static void assertRecoveryEvidence(Scenario scenario) throws Exception {
        JsonNode payload = scenario.recoveryPayload.get();
        assertThat(payload).isNotNull();
        assertThat(payload.path("kind").asText()).isEqualTo("UNTRUSTED_RECOVERY_DATA");
        assertThat(payload.path("failure").path("class").asText()).isEqualTo("REWRITE_GRAPH");
        assertThat(payload.path("failure").path("tool").asText()).isEqualTo("sandbox_exec");
        assertThat(payload.path("executionEvidence").path("observations")).hasSize(1);
        JsonNode observation = payload.path("executionEvidence").path("observations").get(0);
        assertThat(observation.path("toolName").asText()).isEqualTo("sandbox_exec");
        assertThat(observation.path("success").asBoolean()).isFalse();
        assertThat(observation.path("errorCode").asText()).isEqualTo("EXECUTION_FAILED");
        assertThat(observation.path("receipt").asText()).contains(ASSERTION);
        assertThat(JSON.readTree(observation.path("arguments").asText()).path("command").asText())
                .isEqualTo(COMMAND);
        assertThat(scenario.correction.get()).contains("solution.py", COMMAND, "AssertionError");
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "lease", "renewal-source"})
    void slowIndependentReviewCannotDeliverStaleEvidenceOrAfterLeaseLoss(String change, @TempDir Path data) throws Exception {
        String previousData = System.getProperty("miniagent.data.dir");
        Path previousRoot = WorkspaceContext.getRootOverride();
        String previousSession = WorkspaceContext.getSessionOverride();
        boolean previousLocalAccess = PathGuard.isLocalFilesystemAccess();
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "default"));
             var task = TaskExecutionContext.bind(41L)) {
            Path realData = data.toRealPath();
            System.setProperty("miniagent.data.dir", realData.toString());
            Path workspace = Files.createDirectories(realData.resolve("workspace/7")).toRealPath();
            WorkspaceContext.setRootOverride(workspace);
            WorkspaceContext.setSessionOverride("sandbox-repair-session");
            PathGuard.setLocalFilesystemAccess(false);
            PermissionContext.force("sandbox-repair-session", PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
            Files.writeString(workspace.resolve("test_solution.py"), TEST_SOURCE);
            Scenario scenario = new Scenario(workspace);
            // One real recovery is allowed. A later stale test must remain incomplete when
            // no further recovery is available, rather than becoming a successful delivery.
            scenario.properties.setMaxRecoveries(1);
            doAnswer(invocation -> {
                assertThat(scenario.sandbox.verifyCurrentReceipt(scenario.sandboxReceipts.getLast(), COMMAND)).isTrue();
                if (change.equals("source")) {
                    Files.writeString(workspace.resolve("solution.py"), REPAIRED_SOURCE + "\n# changed after testing\n");
                } else if (change.equals("lease")) {
                    when(scenario.lock.renewSessionLock(anyString(), anyString())).thenReturn(false);
                } else {
                    doAnswer(renewal -> {
                        Files.writeString(workspace.resolve("solution.py"),
                                REPAIRED_SOURCE + "\n# changed during lease renewal\n");
                        return true;
                    }).when(scenario.lock).renewSessionLock(anyString(), anyString());
                }
                return invocation.callRealMethod();
            }).when(scenario.codeReview).review(any(CodeDiffReviewService.Baseline.class), eq(scenario.chat));

            PlanningLoop.RunOutcome outcome;
            try (RecoveryBudget.Scope ignored = RecoveryBudget.bindRound("sandbox-repair-user", true)) {
                outcome = scenario.loop.runWithOutcome(scenario.chat, "", scenario.goal.objective(), null,
                        List.of(), scenario.plan, scenario.session, "fence", scenario.execution, null,
                        PlanningRoute.resume("contract integration", "RESUME_EXISTING"));
            }

            assertThat(scenario.reviewPayload.get()).isNotNull();
            if (!change.equals("lease")) {
                if (change.equals("source")) {
                    assertThat(scenario.reviewPayload.get().path("diff").asText()).contains("changed after testing");
                } else {
                    assertThat(Files.readString(workspace.resolve("solution.py")))
                            .contains("changed during lease renewal");
                }
                assertThat(scenario.sandbox.verifyCurrentReceipt(scenario.sandboxReceipts.getLast(), COMMAND)).isFalse();
            } else {
                assertThat(scenario.sandbox.verifyCurrentReceipt(scenario.sandboxReceipts.getLast(), COMMAND)).isTrue();
                assertThat(outcome.reason()).isEqualTo("SESSION_LOCK_LOST");
            }
            assertThat(outcome.outcome()).as("delivery fence must reject %s change: %s", change, outcome.reason())
                    .isNotEqualTo(PlanningLoop.Outcome.COMPLETED);
            assertThat(scenario.current().execution()).doesNotContainKeys("graphAcceptedPlanVersion",
                    "graphAcceptedCodeReviewHash");
            assertThat(scenario.runtime.starts).isEqualTo(2);
        } finally {
            if (previousData == null) System.clearProperty("miniagent.data.dir");
            else System.setProperty("miniagent.data.dir", previousData);
            WorkspaceContext.clearAll();
            WorkspaceContext.setRootOverride(previousRoot);
            WorkspaceContext.setSessionOverride(previousSession);
            PathGuard.setLocalFilesystemAccess(previousLocalAccess);
            LoopTurnContext.clear();
            ExecutionTurnContext.clear();
            PermissionContext.clear();
        }
    }

    private static final class Scenario {
        final Path workspace;
        final String session = "sandbox-repair-session";
        final String execution = "sandbox-repair-execution";
        final Goal goal = new Goal("interval-goal", "Create solution.py and pass the independent interval test suite",
                "", "code", Map.of(), List.of(), List.of("solution.py"));
        final TaskIntent intent = TaskIntent.fromGoal(goal);
        final TaskPlan plan = TaskPlan.of(goal.objective()).withArtifactDeliveryRequested(true);
        final PlannerProperties properties = new PlannerProperties();
        final PlannerStateStore store = new PlannerStateStore();
        final SessionLock lock = mock(SessionLock.class);
        final GoalCompiler compiler = mock(GoalCompiler.class);
        final ChatModel chat = mock(ChatModel.class);
        final ChatModel reviewModel = mock(ChatModel.class);
        final NodeExecutor executor = mock(NodeExecutor.class);
        final ToolRegistry tools = new ToolRegistry();
        final AtomicReference<TaskNode> originalSourceReceipt = new AtomicReference<>();
        final AtomicReference<JsonNode> recoveryPayload = new AtomicReference<>();
        final AtomicReference<JsonNode> reviewPayload = new AtomicReference<>();
        final AtomicReference<String> correction = new AtomicReference<>();
        final List<String> dispatches = new ArrayList<>();
        final List<String> sandboxReceipts = new ArrayList<>();
        final ScriptedControlPlane runtime = new ScriptedControlPlane();
        final ContainerSandboxExecutor sandbox;
        final StepEvaluator evaluator;
        final CodeDiffReviewService codeReview;
        final StateSnapshot initial;
        final PlanningLoop loop;

        Scenario(Path workspace) throws Exception {
            this.workspace = workspace;
            properties.setMaxReplanRetries(0);
            properties.setMaxOuterRounds(12);
            properties.setProposalMaxToolCalls(8);
            SandboxProperties sandboxProperties = new SandboxProperties();
            sandboxProperties.setMode("test");
            sandboxProperties.setRuntimeEndpoint("unix:///run/user/1000/docker.sock");
            sandboxProperties.setImage("contract-test@sha256:" + "a".repeat(64));
            sandboxProperties.setRuntimeExecutable(Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString());
            sandboxProperties.setReceiptSigningKey("contract-only-sandbox-repair-signing-key-at-least-32-characters");
            sandbox = spy(new ContainerSandboxExecutor(sandboxProperties, runtime));
            BuiltinTools builtins = new BuiltinTools();
            ReflectionTestUtils.setField(builtins, "registry", tools);
            ReflectionTestUtils.setField(builtins, "sandboxExecutor", sandbox);
            ReflectionTestUtils.invokeMethod(builtins, "registerFileTools");
            ReflectionTestUtils.invokeMethod(builtins, "registerSearchAndEditTools");
            ReflectionTestUtils.invokeMethod(builtins, "registerSandboxTool");
            TaskNode source = node("source", "Create the interval implementation", "code", List.of(), List.of(),
                    "solution.py", DoneWhen.file("solution.py"), 100);
            TaskNode verify = node("verify", "Verify independent interval behavior", "shell", List.of("source"),
                    List.of("solution.py"), "test-results", DoneWhen.command(COMMAND), 90);
            TaskNode deliver = node("deliver", "Provide the verified implementation", "deliver", List.of("verify"),
                    List.of("test-results"), "final-summary", DoneWhen.note(), 80);
            initial = store.init(session, execution, goal, new TaskGraph(List.of(source, verify, deliver)), intent,
                    GoalCompiler.CompilationSource.MODEL, false);
            when(compiler.resolvePlannerChat(chat)).thenReturn(chat);
            when(chat.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                JsonNode payload = userPayload(invocation.getArgument(0));
                recoveryPayload.set(payload);
                ObjectNode decision = JSON.createObjectNode().put("schemaVersion", 1);
                for (String field : List.of("sessionId", "executionId", "planVersion", "nodeId")) {
                    decision.set(field, payload.path("identity").get(field));
                }
                decision.put("action", "REPLAN").put("rootCause",
                        "The independent assertion suggests overlapping intervals remain unmerged; inspect the current source.");
                decision.putArray("nextSteps").add("Read current solution.py and compare with the failed assertion")
                        .add("Edit solution.py under a new revision output, preserving the successful source history")
                        .add("Run the unchanged independent command on the new source snapshot and deliver");
                decision.putArray("evidenceNeeded").add("Current solution.py read receipt")
                        .add("New signed sandbox receipt for the repaired snapshot");
                return response(decision.toString());
            });
            when(compiler.compileWithCorrection(eq(chat), anyString(), any(TaskPlan.class), anyString(),
                    anyList(), any(TaskGraph.class))).thenAnswer(invocation -> {
                correction.set(invocation.getArgument(3));
                TaskGraph failed = invocation.getArgument(5);
                assertThat(failed.byId("source")).isEqualTo(originalSourceReceipt.get());
                assertThat(failed.byId("verify").status()).isEqualTo(TaskNodeStatus.FAILED);
                assertThat(failed.byId("verify").toolStatus()).isEqualTo(ToolStatus.FAILED);
                TaskNode read = node("read_current", "Inspect the current interval implementation", "code",
                        List.of("source"), List.of("solution.py"), "source-observation", DoneWhen.note(), 100)
                        .withToolArguments(Map.of("path", "solution.py"));
                TaskNode revision = node("repair_source", "Correct overlapping interval behavior", "code",
                        List.of("read_current"), List.of("source-observation"), "solution-revision-2",
                        DoneWhen.file("solution.py"), 90);
                TaskNode retest = node("retest", verify.name(), "shell", List.of("repair_source"),
                        List.of("solution-revision-2"), "test-results", verify.doneWhen(), 80);
                TaskNode delivery = node("deliver", deliver.name(), "deliver", List.of("retest"),
                        deliver.inputs(), "final-summary", deliver.doneWhen(), 70);
                return new GoalCompiler.CompileResult(goal, new TaskGraph(List.of(read, revision, retest, delivery)),
                        false, GoalCompiler.CompilationSource.MODEL, "", intent);
            });
            doAnswer(invocation -> executeNode()).when(executor).execute(any(ChatModel.class), anyString(),
                    anyString(), any(), anyList(), anyInt(), any(TaskPlan.class), any());
            CapabilityRegistry capabilities = new CapabilityRegistry(tools);
            PlannerMetrics metrics = new PlannerMetrics();
            evaluator = new StepEvaluator(properties, metrics, null);
            ReflectionTestUtils.setField(evaluator, "sandboxExecutor", sandbox);
            when(lock.renewSessionLock(anyString(), anyString())).thenReturn(true);
            loop = new PlanningLoop(properties, compiler, new PlanValidator(properties), store,
                    new GraphScheduler(properties), new ToolRouter(capabilities), evaluator,
                    new RecoveryEngine(store, capabilities, properties), mock(TodoStateProjector.class), executor,
                    metrics, lock, mock(ToolSuccessStats.class));
            // The diff snapshot/hash/currentness code is real; its independent model boundary is scripted.
            LlmJudgeTodoValidator independentJudge = mock(LlmJudgeTodoValidator.class);
            when(independentJudge.requiresIndependentJudge()).thenReturn(true);
            when(independentJudge.independentJudgeModelOrNull()).thenReturn(reviewModel);
            when(independentJudge.reviewPayloadFitsContext(anyInt())).thenReturn(true);
            when(reviewModel.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                JsonNode payload = userPayload(invocation.getArgument(0));
                reviewPayload.set(payload);
                assertThat(payload.path("diff").asText()).contains("solution.py", "merged.append");
                return response("{\"decision\":\"PASS\",\"findings\":[]}");
            });
            codeReview = spy(new CodeDiffReviewService(null, independentJudge));
            ReflectionTestUtils.setField(loop, "codeDiffReviewService", codeReview);
        }

        StateSnapshot current() { return store.get(session).orElseThrow(); }

        AgentLoop.LoopOutcome executeNode() throws Exception {
            TaskNode running = current().graph().nodes().stream()
                    .filter(node -> node.status() == TaskNodeStatus.RUNNING).findFirst().orElseThrow();
            assertThat(ExecutionTurnContext.current().isValid()).isTrue();
            List<ChatMessage> messages = new ArrayList<>();
            List<String> invoked = new ArrayList<>();
            String claim;
            ToolResult lastActualResult = null;
            if (running.id().equals("source")) {
                dispatches.add("source");
                ToolResult result = call("write_file", Map.of("path", "solution.py", "content", BROKEN_SOURCE),
                        messages, invoked);
                assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
                lastActualResult = result;
                claim = "Created solution.py; independent verification is still pending.";
            } else if (running.doneWhen().isCommand()) {
                dispatches.add(running.id().equals("verify") ? "verify" : "test-results");
                if (running.id().equals("verify")) originalSourceReceipt.set(current().graph().byId("source"));
                ToolResult result = call("sandbox_exec", Map.of("command", COMMAND), messages, invoked);
                sandboxReceipts.add(result.legacyText());
                assertThat(result.isSuccess()).as(result.legacyText()).isEqualTo(!running.id().equals("verify"));
                claim = result.isSuccess() ? "The repaired snapshot passed the independent command."
                        : "The independent command failed; collect source evidence and repair before retrying.";
            } else if (running.outputs().contains("source-observation")) {
                dispatches.add("source-observation");
                assertThat(Files.readString(workspace.resolve("solution.py"))).isEqualTo(BROKEN_SOURCE);
                ToolResult result = call("read_file", Map.of("path", workspace.resolve("solution.py").toString()),
                        messages, invoked);
                assertThat(result.isSuccess()).isTrue();
                assertThat(result.legacyText()).contains("return intervals");
                lastActualResult = result;
                claim = "Read the current implementation: overlapping intervals are returned unchanged.";
            } else if (running.outputs().contains("solution-revision-2")) {
                dispatches.add("solution-revision-2");
                assertThat(current().graph().byId("source")).isEqualTo(originalSourceReceipt.get());
                // Read again in this exact mutation node; predecessor prose cannot authorize its write.
                call("read_file", Map.of("path", workspace.resolve("solution.py").toString()), messages, invoked);
                ToolResult result = call("edit_file", Map.of("path", workspace.resolve("solution.py").toString(),
                        "oldString", BROKEN_SOURCE, "newString", REPAIRED_SOURCE), messages, invoked);
                assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
                lastActualResult = result;
                assertThat(Files.readString(workspace.resolve("solution.py"))).isEqualTo(REPAIRED_SOURCE);
                claim = "Revised the original solution.py; the original source receipt remains historical evidence.";
            } else {
                dispatches.add("final-summary");
                assertThat(running.outputs()).containsExactly("final-summary");
                assertThat(sandbox.verifyCurrentReceipt(sandboxReceipts.getLast(), COMMAND)).isTrue();
                claim = "solution.py is available with a verified current-source sandbox receipt.";
            }
            if (lastActualResult != null) {
                return new AgentLoop.LoopOutcome(claim, "SUCCESS", messages, invoked,
                        lastActualResult.errorCode(), lastActualResult);
            }
            String todoArguments = JSON.writeValueAsString(Map.of("action", "submit", "id", 1, "evidence", claim));
            ToolResult todo = ToolResult.success(JSON.writeValueAsString(
                    Map.of("success", true, "action", "submit", "id", 1, "evidence", claim)));
            addReceipt(messages, "todo", todoArguments, todo);
            invoked.add("todo");
            return new AgentLoop.LoopOutcome(claim, "SUCCESS", messages, invoked, ToolErrorCode.NONE, todo);
        }

        ToolResult call(String tool, Map<String, Object> arguments, List<ChatMessage> messages,
                        List<String> invoked) throws Exception {
            String encoded = JSON.writeValueAsString(arguments);
            LoopTurnPolicy policy = LoopTurnContext.current();
            assertThat(policy.denyToolInvocation(tool, encoded)).as("pre-hook %s", tool).isNull();
            assertThat(policy.denyRewrittenToolInvocation(tool, encoded)).as("final-hook %s", tool).isNull();
            ToolResult result = tools.executeResult(tool, encoded);
            policy.observeToolOutcome(tool, encoded, result);
            addReceipt(messages, tool, encoded, result);
            invoked.add(tool);
            return result;
        }
    }

    /** Reads the executor's actual staged files; this fake never runs Python or Docker. */
    private static final class ScriptedControlPlane implements ContainerRuntime {
        final List<String> stagedSources = new ArrayList<>();
        final List<String> commands = new ArrayList<>();
        int starts;
        int removals;
        boolean repaired;

        @Override
        public Reply call(List<String> arguments, Duration timeout, int captureBytes, int hardBytes) throws IOException {
            return switch (arguments.getFirst()) {
                case "image" -> reply("null");
                case "create" -> {
                    String mount = arguments.get(arguments.indexOf("--mount") + 1);
                    Path staged = Path.of(mount.substring("type=bind,src=".length(), mount.indexOf(",dst=")));
                    String source = Files.readString(staged.resolve("solution.py"));
                    stagedSources.add(source);
                    assertThat(Files.readString(staged.resolve("test_solution.py"))).isEqualTo(TEST_SOURCE);
                    commands.add(Files.readString(staged.getParent().resolve("control/command.sh")));
                    assertThat(source).isIn(BROKEN_SOURCE, REPAIRED_SOURCE);
                    repaired = source.equals(REPAIRED_SOURCE);
                    yield reply("a".repeat(64));
                }
                case "start" -> {
                    starts++;
                    yield reply("CONTRACT_CONTROL_PLANE_STUB: " + (repaired ? "independent fixture passed" : ASSERTION));
                }
                case "inspect" -> reply("{\"Running\":false,\"ExitCode\":" + (repaired ? 0 : 1)
                        + ",\"OOMKilled\":false}");
                case "rm" -> { removals++; yield reply(""); }
                case "container" -> reply("");
                default -> throw new IOException("Unexpected fake control operation: " + arguments.getFirst());
            };
        }
    }

    private static ContainerRuntime.Reply reply(String output) {
        return new ContainerRuntime.Reply(0, output, output.getBytes(StandardCharsets.UTF_8).length,
                false, false, false, false);
    }

    private static JsonNode userPayload(ChatRequest request) throws Exception {
        return JSON.readTree(((UserMessage) request.messages().get(1)).singleText());
    }

    private static ChatResponse response(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }

    private static TaskNode node(String id, String name, String capability, List<String> dependencies,
                                 List<String> inputs, String output, DoneWhen doneWhen, int priority) {
        return new TaskNode(id, name, capability, dependencies, inputs, List.of(output), TaskNodeStatus.PENDING,
                priority, doneWhen, "", "", 0, "");
    }

    private static void addReceipt(List<ChatMessage> messages, String tool, String arguments, ToolResult result) {
        String id = "call-" + messages.size();
        messages.add(AiMessage.from(ToolExecutionRequest.builder().id(id).name(tool).arguments(arguments).build()));
        messages.add(ToolExecutionResultMessage.from(id, tool, result.legacyText()));
    }
}
