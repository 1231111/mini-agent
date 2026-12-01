package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StepEvaluatorManagedCommandVerdictReuseTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMAND = "print(candidate.value())";
    private static final String CANDIDATE = "def value(): return 42";
    private static final String OUTPUT = "42\n";
    private static final String INPUT = "a".repeat(64);
    private static final String REQUEST = "b".repeat(64);
    private final LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
    private final ManagedSandboxValidationVerifier verifier = mock(ManagedSandboxValidationVerifier.class);
    private final StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);
    private SandboxValidationContext.Scope scope;

    @BeforeEach void setup() {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-1");
        WorkspaceContext.setSessionOverride("session-1");
        scope = SandboxValidationContext.bind(reference(REQUEST, INPUT, OUTPUT).identity().executionId());
        ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", verifier);
        when(verifier.verify(any(ManagedSandboxProofRef.class), eq(COMMAND))).thenReturn(true);
        when(judge.acceptanceIdentity()).thenReturn("judge-1");
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString())).thenAnswer(call -> {
            TaskTodoStore.TodoItem item = call.getArgument(0);
            return AcceptanceFeedback.pass(item.doneWhen().substring((DoneWhen.JUDGE + ":").length()),
                    "verified", AcceptanceFeedback.Protocol.STRUCTURED);
        });
    }

    @AfterEach void cleanup() {
        scope.close();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void unchangedSettledVerdictSurvivesSerializationAndRevalidatesWithoutAnotherModelCall() throws Exception {
        StateSnapshot accepted = accepted();
        StateSnapshot restored = PlannerStateJson.snapshotFromJson(PlannerStateJson.snapshotToJson(accepted));

        assertThat(evaluator.evaluateGraph(null, restored.graph(), restored).ok()).isTrue();
        assertThat(evaluator.revalidateCommandEvidence(restored.graph()).ok()).isTrue();

        verify(judge, never()).validateFeedback(any(), anyString());
        verify(verifier, atLeast(2)).verify(any(ManagedSandboxProofRef.class), eq(COMMAND));
    }

    @Test void successStatusWithoutSettledSemanticProofStillRequiresJudgment() throws Exception {
        StateSnapshot accepted = accepted().withExecution(Map.of());

        assertThat(evaluator.evaluateGraph(null, accepted.graph(), accepted).ok()).isFalse();

        verify(judge).validateFeedback(any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"code", "name", "capability", "contract", "request", "input", "output", "judge", "plan", "execution", "session"})
    void anyChangedVerdictBindingCannotReuseEarlierPass(String change) throws Exception {
        StateSnapshot accepted = accepted();
        TaskNode previous = accepted.graph().nodes().getFirst();
        TaskNode changed = previous;
        switch (change) {
            case "code" -> changed = previous.withToolArguments(Map.of("command", COMMAND, "candidate", CANDIDATE + "\n"));
            case "name" -> changed = new TaskNode(previous.id(), "different calculation", previous.capability(),
                    previous.dependsOn(), previous.inputs(), previous.outputs(), previous.status(), previous.priority(),
                    previous.doneWhen(), previous.toolHint(), previous.toolArguments(), "", List.of(), "", 0,
                    previous.output(), previous.outputBindings()).withToolStatus(ToolStatus.SUCCESS);
            case "capability" -> changed = previous.withCapability("shell");
            case "contract" -> changed = previous.withDoneWhen(previous.doneWhen().withChecks(List.of("an additional frozen check")));
            case "request" -> changed = completed(previous, reference("c".repeat(64), INPUT, OUTPUT), OUTPUT);
            case "input" -> changed = completed(previous, reference(REQUEST, "d".repeat(64), OUTPUT), OUTPUT);
            case "output" -> changed = completed(previous, reference(REQUEST, INPUT, "43\n"), "43\n");
            case "judge" -> when(judge.acceptanceIdentity()).thenReturn("judge-2");
            case "plan" -> accepted = accepted.revisePlan(accepted.graph(), null, "changed plan");
            case "execution" -> accepted = new StateSnapshot(accepted.version(), accepted.sessionId(), "execution-2",
                    null, accepted.graph(), accepted.execution(), Map.of(), List.of(), 0);
            case "session" -> accepted = new StateSnapshot(accepted.version(), "session-2#task", accepted.executionId(),
                    null, accepted.graph(), accepted.execution(), Map.of(), List.of(), 0);
            default -> throw new AssertionError(change);
        }
        accepted = accepted.withGraph(new TaskGraph(List.of(changed)));

        assertThat(evaluator.evaluateGraph(null, accepted.graph(), accepted).ok()).as(change).isFalse();
        verify(judge, times(1)).validateFeedback(any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner", "tenant", "workspace-session", "proof-revoked", "tampered-output", "unknown"})
    void authorityOrOutcomeFailureRejectsBeforeSemanticReuse(String change) throws Exception {
        StateSnapshot accepted = accepted();
        TaskNode node = accepted.graph().nodes().getFirst();
        switch (change) {
            case "owner" -> OwnerContext.setCurrentUser(8L);
            case "tenant" -> OwnerContext.setCurrentTenant("tenant-2");
            case "workspace-session" -> WorkspaceContext.setSessionOverride("session-2");
            case "proof-revoked" -> when(verifier.verify(any(ManagedSandboxProofRef.class), eq(COMMAND))).thenReturn(false);
            case "tampered-output" -> node = node.withOutput(raw("43\n", INPUT), node.outputBindings());
            case "unknown" -> node = node.withStatus(TaskNodeStatus.OUTCOME_UNKNOWN).withToolStatus(ToolStatus.UNKNOWN);
            default -> throw new AssertionError(change);
        }
        accepted = accepted.withGraph(new TaskGraph(List.of(node)));

        assertThat(evaluator.evaluateGraph(null, accepted.graph(), accepted).ok()).as(change).isFalse();
        verify(judge, never()).validateFeedback(any(), anyString());
    }

    @Test void proofRevocationWhileInitialJudgeRunsCannotCreateAnAcceptedVerdict() throws Exception {
        TaskNode node = node();
        StateSnapshot before = snapshot(node);
        doAnswer(call -> {
            when(verifier.verify(any(ManagedSandboxProofRef.class), eq(COMMAND))).thenReturn(false);
            return AcceptanceFeedback.pass("frozen check", "pass", AcceptanceFeedback.Protocol.STRUCTURED);
        }).when(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args(), ToolResult.success(raw(OUTPUT, INPUT)),
                reference(REQUEST, INPUT, OUTPUT));

        var result = evaluator.evaluate(node, actual.result(), "", List.of(actual), before);

        assertThat(result.ok()).isFalse();
        assertThat(result.acceptanceProof()).isNull();
    }

    @Test void fileDomainProofCannotAuthorizeTheSameCommandEvidence() throws Exception {
        StateSnapshot accepted = accepted();
        TaskNode node = accepted.graph().nodes().getFirst();
        @SuppressWarnings("unchecked")
        Map<String, Map<String, String>> receipts = (Map<String, Map<String, String>>) accepted.execution()
                .get(SemanticAcceptanceReceipts.EXECUTION_KEY);
        Map<String, String> old = receipts.get(node.id());
        var wrongDomain = new java.util.LinkedHashMap<>(old);
        wrongDomain.put("artifactPathSha256", hash("/some/ordinary/file.txt"));
        accepted = accepted.withExecution(Map.of(SemanticAcceptanceReceipts.EXECUTION_KEY,
                Map.of(node.id(), wrongDomain)));

        assertThat(evaluator.evaluateGraph(null, accepted.graph(), accepted).ok()).isFalse();
        verify(judge).validateFeedback(any(), anyString());
    }

    @Test void explicitUserProvenanceSurvivesAValidatedMultiNodeSandboxRecoveryLineage() throws Exception {
        TaskNode initial = node();
        StateSnapshot source = snapshot(initial).withExecution(Map.of(ExplicitSandboxInput.STATE_KEY,
                Map.of("schemaVersion", 1, "planVersion", 1, "nodeId", initial.id(),
                        "command", COMMAND, "candidate", CANDIDATE,
                        "requestLabel", Map.of("schemaVersion", 1, "source", "USER_MESSAGE_DECLARATION",
                                "value", "wasi.acceptance", "declaration", "本轮验收输入标签为 wasi.acceptance"))));
        String repairedCandidate = "def value(): return 43";
        TaskNode repaired = initial.withIdentityAndDependencies("rp1_compute", List.of())
                .withToolArguments(Map.of("command", COMMAND, "candidate", repairedCandidate));
        StateSnapshot target = source.revisePlan(new TaskGraph(List.of(repaired)), null, "verified recovery");
        List<String> sourceIds = List.of(initial.id(), "rp1_compute");
        List<Map<String, Object>> effects = List.of(
                Map.of("nodeId", initial.id(), "tool", "sandbox_exec", "status", "FAILED"),
                Map.of("nodeId", "rp1_compute", "tool", "sandbox_exec", "status", "SUCCESS"));
        var guard = Map.<String, Object>of("executionId", target.executionId(),
                "sourcePlanVersion", 1, "targetPlanVersion", target.planVersion(),
                "sourceNodeIds", sourceIds, "sourceEffects", effects);
        target = target.withExecution(Map.of(ExplicitSandboxInput.STATE_KEY,
                        source.execution().get(ExplicitSandboxInput.STATE_KEY),
                RecoveryExecutionGuard.STATE_KEY, Map.of(target.planVersion() + ":" + repaired.id(), guard)));

        assertThat(target.planVersion()).isEqualTo(2);
        assertThat(ExplicitSandboxInput.requestLabel(target)).containsEntry("value", "wasi.acceptance");
        assertThat(StepEvaluator.matchesExplicitUserCommand(target, repaired, reference(REQUEST, INPUT, OUTPUT))).isTrue();

        var missingOrigin = new java.util.LinkedHashMap<>(guard);
        missingOrigin.put("sourceNodeIds", List.of("rp1_compute"));
        var wrongToolEffects = List.of(effects.getFirst(), Map.of("nodeId", "rp1_compute", "tool", "write_file", "status", "SUCCESS"));
        missingOrigin.put("sourceEffects", wrongToolEffects);
        var invalid = target.withExecution(Map.of(ExplicitSandboxInput.STATE_KEY,
                        source.execution().get(ExplicitSandboxInput.STATE_KEY),
                RecoveryExecutionGuard.STATE_KEY, Map.of(target.planVersion() + ":" + repaired.id(), missingOrigin)));
        assertThat(StepEvaluator.matchesExplicitUserCommand(invalid, repaired, reference(REQUEST, INPUT, OUTPUT))).isFalse();
    }

    private StateSnapshot accepted() throws Exception {
        TaskNode running = node();
        StateSnapshot before = snapshot(running);
        var reference = reference(REQUEST, INPUT, OUTPUT);
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args(), ToolResult.success(raw(OUTPUT, INPUT)), reference);
        var evaluation = evaluator.evaluate(running, actual.result(), "", List.of(actual), before);
        assertThat(evaluation.ok()).as(evaluation.reason()).isTrue();
        assertThat(evaluation.acceptanceProof()).isNotNull();
        TaskNode completed = completed(running, reference, OUTPUT);
        StateSnapshot settled = SemanticAcceptanceReceipts.withSettledProofs(before,
                before.withGraph(new TaskGraph(List.of(completed))), Set.of(running.id()),
                Map.of(running.id(), evaluation.acceptanceProof()));
        assertThat(settled.execution()).containsKey(SemanticAcceptanceReceipts.EXECUTION_KEY);
        clearInvocations(judge, verifier);
        doReturn(AcceptanceFeedback.missing("frozen check", "must judge changed evidence", List.of("new evidence")))
                .when(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
        return settled;
    }

    private static TaskNode node() {
        return new TaskNode("compute", "verified calculation", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.RUNNING, 50, new DoneWhen(DoneWhen.COMMAND, COMMAND, "", List.of("frozen check")),
                "", "", 0, "").withToolArguments(Map.of("command", COMMAND, "candidate", CANDIDATE))
                .withToolStatus(ToolStatus.UNKNOWN);
    }

    private static TaskNode completed(TaskNode node, ManagedSandboxProofRef reference, String output) throws Exception {
        return node.withStatus(TaskNodeStatus.SUCCESS).withToolStatus(ToolStatus.SUCCESS)
                .withOutput(raw(output, reference.inputSha256()), Map.of("__command_receipt",
                        JSON.writeValueAsString(Map.of("tool", "sandbox_exec", "command", COMMAND)),
                        "__sandbox_proof", reference.toJson()));
    }

    private static StateSnapshot snapshot(TaskNode node) {
        return new StateSnapshot(1, "session-1#task", "execution-1", null, new TaskGraph(List.of(node)),
                Map.of(), Map.of(), List.of(), 0);
    }

    private static String args() throws Exception { return JSON.writeValueAsString(Map.of("command", COMMAND, "candidate", CANDIDATE)); }

    private static String raw(String output, String inputHash) throws Exception {
        return JSON.writeValueAsString(Map.of("success", true, "exit_code", 0, "output", output,
                "output_bytes", output.getBytes(StandardCharsets.UTF_8).length, "output_truncated", false,
                "cleanup", "CONFIRMED", "source_snapshot_sha256", inputHash, "output_sha256", hash(output)));
    }

    private static ManagedSandboxProofRef reference(String requestHash, String inputHash, String output) {
        return new ManagedSandboxProofRef(1, ManagedSandboxProofRef.Outcome.SUCCESS,
                new SandboxExecutionIdentity("tenant-1", "7", "session-1",
                        SandboxValidationContext.executionId("tenant-1", 7L, "session-1", "execution-1"),
                        UUID.fromString("2ecb2243-d05b-4db4-b366-52002b14852e")),
                requestHash, inputHash, hash(output), "provider-1", "e".repeat(64), "f".repeat(64), 4, Map.of());
    }

    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception invalid) { throw new IllegalStateException(invalid); }
    }
}
