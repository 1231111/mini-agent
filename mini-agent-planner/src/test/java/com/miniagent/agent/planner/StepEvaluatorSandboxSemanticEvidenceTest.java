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
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StepEvaluatorSandboxSemanticEvidenceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMAND = "print(candidate.value())";
    private static final String CHECK = "固定程序作为 command 实际执行并输出正确结果";
    private static final String OUTPUT = "42\n";
    private static final String INPUT_HASH = "a".repeat(64);
    private final LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
    private final ManagedSandboxValidationVerifier verifier = mock(ManagedSandboxValidationVerifier.class);
    private final StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);
    private SandboxValidationContext.Scope scope;

    @BeforeEach void setup() {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-1");
        WorkspaceContext.setSessionOverride("session-1");
        scope = SandboxValidationContext.bind(proof().identity().executionId());
        ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", verifier);
        when(verifier.verify(any(ManagedSandboxProofRef.class), eq(COMMAND))).thenReturn(true);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString()))
                .thenReturn(AcceptanceFeedback.pass(CHECK, "verified", AcceptanceFeedback.Protocol.SYSTEM));
    }

    @AfterEach void cleanup() {
        if (scope != null) scope.close();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void verifiedMatchedCommandAndOutputReachJudgeWithoutTrustingModelClaim() throws Exception {
        String args = JSON.writeValueAsString(Map.of("command", COMMAND, "candidate", "def value(): return 42"));
        var receipt = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());
        var result = evaluator.evaluate(node(), ToolResult.success("{}"), "FORGED MODEL CLAIM", List.of(receipt));

        assertThat(result.ok()).isTrue();
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        var evidence = JSON.readTree(captured.getValue());
        assertThat(evidence.path("kind").asText()).isEqualTo("EXECUTION_EVIDENCE");
        assertThat(evidence.path("claims").asText()).isEmpty();
        assertCommandContract(evidence);
        var observation = evidence.path("observations").get(0);
        assertThat(JSON.readTree(observation.path("arguments").asText()).path("command").asText()).isEqualTo(COMMAND);
        assertThat(JSON.readTree(observation.path("arguments").asText()).has("candidate")).isFalse();
        assertThat(JSON.readTree(observation.path("receipt").asText()).path("output").asText()).isEqualTo(OUTPUT);
        assertThat(captured.getValue()).doesNotContain("FORGED MODEL CLAIM");
        verify(verifier).verify(proof(), COMMAND);
        var single = org.mockito.ArgumentCaptor.forClass(TaskTodoStore.TodoItem.class);
        verify(judge).validateFeedback(single.capture(), anyString());
        assertThat(single.getValue().doneWhen()).isEqualTo(DoneWhen.JUDGE + ":" + CHECK);
    }

    @Test void multipleCommandChecksUseOneOrderedConjunctionAfterProofVerification() throws Exception {
        List<String> checks = List.of("保留固定 command 原文", "标签为 \"quoted\"\n且结果完整", "输出为 42", "输出为 42");
        TaskNode multiple = node().withDoneWhen(new DoneWhen(DoneWhen.COMMAND, COMMAND, "", checks));
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());

        assertThat(evaluator.evaluate(multiple, ToolResult.success("{}"), "", List.of(actual)).ok()).isTrue();

        var submitted = org.mockito.ArgumentCaptor.forClass(TaskTodoStore.TodoItem.class);
        var order = inOrder(verifier, judge);
        order.verify(verifier).verify(proof(), COMMAND);
        order.verify(judge).validateFeedback(submitted.capture(), anyString());
        verify(judge, times(1)).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
        assertConjunctiveChecks(submitted.getValue(), checks);
        assertThat(multiple.doneWhen().checks()).containsExactlyElementsOf(checks);
    }

    @Test void oneUnsatisfiedConjunctRejectsTheWholeCommand() throws Exception {
        List<String> checks = List.of("输出为 42", "还必须证明所有输入都被检查");
        TaskNode multiple = node().withDoneWhen(new DoneWhen(DoneWhen.COMMAND, COMMAND, "", checks));
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString())).thenAnswer(call -> {
            TaskTodoStore.TodoItem submitted = call.getArgument(0);
            assertConjunctiveChecks(submitted, checks);
            String criterion = submitted.doneWhen().substring((DoneWhen.JUDGE + ":").length());
            return AcceptanceFeedback.missing(criterion, "第二项未被证据证明", List.of(checks.get(1)));
        });
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());

        var rejected = evaluator.evaluate(multiple, ToolResult.success("{}"), "", List.of(actual));

        assertThat(rejected.ok()).isFalse();
        assertThat(rejected.feedback().kind()).isEqualTo(AcceptanceFeedback.FailureKind.MISSING_EVIDENCE);
        assertThat(rejected.feedback().missingEvidence()).containsExactly(checks.get(1));
        verify(judge, times(1)).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
    }

    @Test void graphFinalIndependentlyReviewsTheSameCompleteConjunctionOnce() throws Exception {
        List<String> checks = List.of("固定程序原样执行", "每个条件均有真实证据", "结果为 42");
        TaskNode multiple = node().withDoneWhen(new DoneWhen(DoneWhen.COMMAND, COMMAND, "", checks));
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());
        assertThat(evaluator.evaluate(multiple, ToolResult.success("{}"), "", List.of(actual)).ok()).isTrue();
        String saved = JSON.writeValueAsString(Map.of("tool", "sandbox_exec", "command", COMMAND));
        TaskNode completed = multiple.withStatus(TaskNodeStatus.SUCCESS)
                .withToolStatus(com.miniagent.agent.tool.ToolStatus.SUCCESS)
                .withOutput(receipt(OUTPUT), Map.of("__command_receipt", saved, "__sandbox_proof", proof().toJson()));

        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(completed))).ok()).isTrue();

        var submitted = org.mockito.ArgumentCaptor.forClass(TaskTodoStore.TodoItem.class);
        verify(judge, times(2)).validateFeedback(submitted.capture(), anyString());
        assertThat(submitted.getAllValues()).allSatisfy(item -> assertConjunctiveChecks(item, checks));
        assertThat(submitted.getAllValues().get(0).doneWhen()).isEqualTo(submitted.getAllValues().get(1).doneWhen());
        verify(verifier, times(2)).verify(proof(), COMMAND);
    }

    @Test void rejectedProofPreventsAnyBatchedSemanticReview() throws Exception {
        TaskNode multiple = node().withDoneWhen(new DoneWhen(DoneWhen.COMMAND, COMMAND, "", List.of("first", "second")));
        when(verifier.verify(any(ManagedSandboxProofRef.class), eq(COMMAND))).thenReturn(false);
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());

        assertThat(evaluator.evaluate(multiple, ToolResult.success("{}"), "", List.of(actual)).ok()).isFalse();
        verifyNoInteractions(judge);
    }

    @Test void graphFinalReviewReceivesTheSamePlanBaselineAndVerifiedOutput() throws Exception {
        String saved = JSON.writeValueAsString(Map.of("tool", "sandbox_exec", "command", COMMAND));
        TaskNode completed = node().withStatus(TaskNodeStatus.SUCCESS)
                .withToolStatus(com.miniagent.agent.tool.ToolStatus.SUCCESS)
                .withOutput(receipt(OUTPUT), Map.of("__command_receipt", saved, "__sandbox_proof", proof().toJson()));

        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(completed))).ok()).isTrue();

        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        var evidence = JSON.readTree(captured.getValue());
        assertCommandContract(evidence);
        assertThat(JSON.readTree(evidence.path("observations").get(0).path("receipt").asText())
                .path("output").asText()).isEqualTo(OUTPUT);
        verify(verifier).verify(proof(), COMMAND);
    }

    @Test void receiptArgumentCannotMisrepresentThePlanCommandEvenIfNormalizedComparisonWouldMatch() throws Exception {
        String args = JSON.writeValueAsString(Map.of("command", COMMAND + "\n"));
        var mismatched = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());

        assertThat(evaluator.evaluate(node(), ToolResult.success("{}"), "pass", List.of(mismatched)).ok()).isFalse();
        verifyNoInteractions(judge);
    }

    @Test void userCommandProvenanceRequiresSameInitialNodeAndExecution() throws Exception {
        TaskNode initial = node().withToolArguments(Map.of("command", COMMAND, "candidate", "original"));
        StateSnapshot snapshot = snapshot(initial, Map.of(ExplicitSandboxInput.STATE_KEY, explicitInput()));
        assertThat(provenance(initial, snapshot)).isEqualTo("USER_MESSAGE_CODE_BLOCK");
        reset(judge);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString()))
                .thenReturn(AcceptanceFeedback.pass(CHECK, "verified", AcceptanceFeedback.Protocol.SYSTEM));
        StateSnapshot wrongExecution = new StateSnapshot(1, "session-1", "other-execution", null,
                snapshot.graph(), snapshot.execution(), Map.of(), List.of(), 0);
        assertThat(provenance(initial, wrongExecution)).isEqualTo("NOT_ESTABLISHED_BY_THIS_EVIDENCE");
    }

    @Test void recoveryUserCommandProvenanceRequiresUniqueMatchingGuardLineage() throws Exception {
        TaskNode initial = node().withToolArguments(Map.of("command", COMMAND, "candidate", "original"));
        StateSnapshot original = snapshot(initial, Map.of(ExplicitSandboxInput.STATE_KEY, explicitInput()));
        TaskNode recovered = new TaskNode("recovered", "verify", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.PENDING, 50, initial.doneWhen(), "", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", "repaired"));
        var guard = Map.of("executionId", "execution-1", "sourcePlanVersion", 1,
                "targetPlanVersion", 2, "sourceNodeIds", List.of("compute"),
                "sourceEffects", List.of(Map.of("nodeId", "compute", "tool", "sandbox_exec",
                        "status", "FAILED", "resultSha256", "a".repeat(64))));
        StateSnapshot revised = original.revisePlan(new TaskGraph(List.of(recovered)), null, "repair")
                .withExecution(Map.of(ExplicitSandboxInput.STATE_KEY, explicitInput(),
                        RecoveryExecutionGuard.STATE_KEY, Map.of("2:recovered", guard)));
        assertThat(provenance(recovered, revised)).isEqualTo("USER_MESSAGE_CODE_BLOCK");
        reset(judge);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString()))
                .thenReturn(AcceptanceFeedback.pass(CHECK, "verified", AcceptanceFeedback.Protocol.SYSTEM));
        StateSnapshot unguarded = revised.withExecution(Map.of(ExplicitSandboxInput.STATE_KEY, explicitInput()));
        assertThat(provenance(recovered, unguarded)).isEqualTo("NOT_ESTABLISHED_BY_THIS_EVIDENCE");
    }

    @Test void userCommandAndLiteralLabelSurviveMultiNodeSandboxRecoveryLineage() throws Exception {
        TaskNode initial = node().withToolArguments(Map.of("command", COMMAND, "candidate", "original"));
        Map<String, Object> tagged = new java.util.LinkedHashMap<>(explicitInput());
        tagged.put("requestLabel", Map.of("schemaVersion", 1, "source", "USER_MESSAGE_DECLARATION",
                "value", "wasi.acceptance", "declaration", "本轮验收输入标签为 wasi.acceptance"));
        StateSnapshot base = snapshot(initial, Map.of(ExplicitSandboxInput.STATE_KEY, tagged));
        TaskNode intermediate = new TaskNode("intermediate", "reconcile", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.FAILED, 50, initial.doneWhen(), "sandbox_exec", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", "intermediate-code"));
        TaskNode recovered = new TaskNode("recovered", "verify", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.PENDING, 50, initial.doneWhen(), "sandbox_exec", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", "repaired"));
        StateSnapshot plan2 = base.revisePlan(new TaskGraph(List.of(intermediate)), null, "recovery-1");
        StateSnapshot plan3 = plan2.revisePlan(new TaskGraph(List.of(recovered)), null, "recovery-2");
        var guard = Map.of("executionId", "execution-1", "sourcePlanVersion", 2,
                "targetPlanVersion", 3, "sourceNodeIds", List.of("compute", "intermediate"),
                "sourceEffects", List.of(Map.of("nodeId", "compute", "tool", "sandbox_exec", "status", "FAILED"),
                        Map.of("nodeId", "intermediate", "tool", "sandbox_exec", "status", "FAILED")));
        StateSnapshot lineage = plan3.withExecution(Map.of(ExplicitSandboxInput.STATE_KEY, tagged,
                RecoveryExecutionGuard.STATE_KEY, Map.of("3:recovered", guard)));

        reset(judge);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString()))
                .thenReturn(AcceptanceFeedback.pass(CHECK, "verified", AcceptanceFeedback.Protocol.SYSTEM));
        assertThat(provenance(recovered, lineage)).isEqualTo("USER_MESSAGE_CODE_BLOCK");
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        var evidence = JSON.readTree(captured.getValue());
        assertThat(evidence.path("userRequestMetadata").path("value").asText()).isEqualTo("wasi.acceptance");
        assertThat(evidence.path("userRequestMetadata").path("declaration").asText())
                .isEqualTo("本轮验收输入标签为 wasi.acceptance");
    }

    @Test void expandedProvenanceLineageRejectsWrongOriginsToolsExecutionVersionsAndIds() throws Exception {
        TaskNode initial = node().withToolArguments(Map.of("command", COMMAND, "candidate", "original"));
        StateSnapshot base = snapshot(initial, Map.of(ExplicitSandboxInput.STATE_KEY, explicitInput()));
        TaskNode intermediate = new TaskNode("intermediate", "reconcile", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.FAILED, 50, initial.doneWhen(), "sandbox_exec", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", "intermediate-code"));
        TaskNode recovered = new TaskNode("recovered", "verify", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.PENDING, 50, initial.doneWhen(), "sandbox_exec", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", "repaired"));
        StateSnapshot plan2 = base.revisePlan(new TaskGraph(List.of(intermediate)), null, "recovery-1");
        StateSnapshot plan3 = plan2.revisePlan(new TaskGraph(List.of(recovered)), null, "recovery-2");
        var validEffects = List.of(Map.of("nodeId", "compute", "tool", "sandbox_exec",
                        "status", "FAILED", "resultSha256", "a".repeat(64)),
                Map.of("nodeId", "intermediate", "tool", "sandbox_exec",
                        "status", "FAILED", "resultSha256", "b".repeat(64)));
        var validIds = List.of("compute", "intermediate");
        List<StateSnapshot> invalid = List.of(
                lineage(plan3, recovered, "execution-other", 2, 3, validIds, validEffects),
                lineage(plan3, recovered, "execution-1", 1, 3, validIds, validEffects),
                lineage(plan3, recovered, "execution-1", 2, 2, validIds, validEffects),
                lineage(plan3, recovered, "execution-1", 2, 3, List.of("intermediate"), validEffects),
                lineage(plan3, recovered, "execution-1", 2, 3, List.of(), validEffects),
                lineage(plan3, recovered, "execution-1", 2, 3, List.of("compute", "compute"), validEffects),
                lineage(plan3, recovered, "execution-1", 2, 3, validIds,
                        List.of(Map.of("nodeId", "compute", "tool", "file_write"), validEffects.get(1))));
        for (StateSnapshot snapshot : invalid) {
            reset(judge);
            when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString()))
                    .thenReturn(AcceptanceFeedback.pass(CHECK, "verified", AcceptanceFeedback.Protocol.SYSTEM));
            assertThat(provenance(recovered, snapshot)).isEqualTo("NOT_ESTABLISHED_BY_THIS_EVIDENCE");
            var captured = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
            var evidence = JSON.readTree(captured.getValue());
            assertThat(evidence.has("userRequestMetadata")).isFalse();
        }
    }

    private static StateSnapshot lineage(StateSnapshot snapshot, TaskNode node, String executionId,
                                         int sourceVersion, int targetVersion, List<String> sourceIds,
                                         List<? extends Map<String, String>> effects) {
        var guard = Map.of("executionId", executionId, "sourcePlanVersion", sourceVersion,
                "targetPlanVersion", targetVersion, "sourceNodeIds", sourceIds, "sourceEffects", effects);
        return snapshot.withExecution(Map.of(ExplicitSandboxInput.STATE_KEY, explicitInput(),
                RecoveryExecutionGuard.STATE_KEY, Map.of(targetVersion + ":" + node.id(), guard)));
    }

    @Test void requestLabelEvidenceRequiresSameVerifiedUserProvenanceAndDoesNotClaimApplication() throws Exception {
        TaskNode initial = node().withToolArguments(Map.of("command", COMMAND, "candidate", "original"));
        Map<String, Object> tagged = new java.util.LinkedHashMap<>(explicitInput());
        tagged.put("requestLabel", Map.of("schemaVersion", 1, "source", "USER_MESSAGE_DECLARATION",
                "value", "wasi.acceptance", "declaration", "本轮验收输入标签为 wasi.acceptance"));
        StateSnapshot saved = snapshot(initial, Map.of(ExplicitSandboxInput.STATE_KEY, tagged));
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());

        assertThat(evaluator.evaluate(initial, ToolResult.success("{}"), "", List.of(actual), saved).ok()).isTrue();
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        var label = JSON.readTree(captured.getValue()).path("userRequestMetadata");
        assertThat(label.path("value").asText()).isEqualTo("wasi.acceptance");
        assertThat(label.path("source").asText()).isEqualTo("USER_MESSAGE_DECLARATION");
        assertThat(label.path("meaning").asText()).isEqualTo("DECLARATION_ONLY_NO_LABEL_APPLICATION_PROVEN");

        reset(judge);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString()))
                .thenReturn(AcceptanceFeedback.pass(CHECK, "verified", AcceptanceFeedback.Protocol.SYSTEM));
        StateSnapshot wrongExecution = new StateSnapshot(1, "session-1", "other-execution", null,
                saved.graph(), saved.execution(), Map.of(), List.of(), 0);
        assertThat(evaluator.evaluate(initial, ToolResult.success("{}"), "", List.of(actual), wrongExecution).ok()).isTrue();
        var other = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), other.capture());
        assertThat(JSON.readTree(other.getValue()).has("userRequestMetadata")).isFalse();
    }

    @Test void malformedOrForgedLabelMetadataIsNeverPromoted() throws Exception {
        TaskNode initial = node().withToolArguments(Map.of("command", COMMAND, "candidate", "original"));
        Map<String, Object> bad = new java.util.LinkedHashMap<>(explicitInput());
        bad.put("requestLabel", Map.of("schemaVersion", 1, "source", "MODEL",
                "value", "wasi.acceptance", "declaration", "本轮验收输入标签为 wasi.acceptance"));
        StateSnapshot saved = snapshot(initial, Map.of(ExplicitSandboxInput.STATE_KEY, bad));
        assertThat(ExplicitSandboxInput.requestLabel(saved)).isEmpty();
        assertThat(provenance(initial, saved)).isEqualTo("USER_MESSAGE_CODE_BLOCK");
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(judge, times(1)).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        assertThat(JSON.readTree(captured.getValue()).has("userRequestMetadata")).isFalse();
    }

    @Test void staleOrForgedOutputIsNeverPresentedAsVerifiedEvidence() throws Exception {
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var altered = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt("43\n")), proof());
        var result = evaluator.evaluate(node(), ToolResult.success("{}"), "model says pass", List.of(altered));
        assertThat(result.ok()).isFalse();
        verifyNoInteractions(judge);
    }

    @Test void absentOrRejectedManagedProofNeverReachesSemanticJudge() throws Exception {
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var forged = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)));
        assertThat(evaluator.evaluate(node(), ToolResult.success("{}"), "pass", List.of(forged)).ok()).isFalse();
        verifyNoInteractions(judge);
        when(verifier.verify(any(ManagedSandboxProofRef.class), eq(COMMAND))).thenReturn(false);
        var rejected = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());
        assertThat(evaluator.evaluate(node(), ToolResult.success("{}"), "pass", List.of(rejected)).ok()).isFalse();
        verifyNoInteractions(judge);
    }

    @Test void truncatedOutputIsNotPresentedAsCompleteEvidence() throws Exception {
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(receipt(OUTPUT));
        data.put("output_truncated", true);
        var truncated = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(data.toString()), proof());
        assertThat(evaluator.evaluate(node(), ToolResult.success("{}"), "pass", List.of(truncated)).ok()).isFalse();
        verifyNoInteractions(judge);
    }

    private static TaskNode node() {
        return new TaskNode("compute", "verified calculation", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.PENDING, 50, new DoneWhen(DoneWhen.COMMAND, COMMAND, "", List.of(CHECK)), "", "", 0, "");
    }

    private static void assertCommandContract(com.fasterxml.jackson.databind.JsonNode evidence) {
        var contract = evidence.path("commandContract");
        assertThat(contract.path("baselineSource").asText()).isEqualTo("ACCEPTED_PLAN_COMMAND_SUCCESS");
        assertThat(contract.path("baselineCommand").asText()).isEqualTo(COMMAND);
        assertThat(contract.path("verifiedCommand").asText()).isEqualTo(COMMAND);
        assertThat(contract.path("comparison").asText()).isEqualTo("EXACT_BYTES");
        assertThat(contract.path("verification").asText()).isEqualTo("MANAGED_SANDBOX_PROOF");
        assertThat(contract.path("userInputProvenance").asText()).isEqualTo("NOT_ESTABLISHED_BY_THIS_EVIDENCE");
    }

    private static void assertConjunctiveChecks(TaskTodoStore.TodoItem item, List<String> checks) {
        String prefix = DoneWhen.JUDGE + ":";
        assertThat(item.doneWhen()).startsWith(prefix);
        String criterion = item.doneWhen().substring(prefix.length());
        assertThat(criterion).contains("按原顺序逐项核验", "每一项", "任一项未满足", "均不得 PASS", "不得删减");
        try {
            assertThat(JSON.readTree(criterion.substring(criterion.indexOf('\n') + 1)))
                    .isEqualTo(JSON.valueToTree(checks));
        } catch (Exception invalid) { throw new AssertionError("conjunctive criteria must preserve all JSON string values", invalid); }
    }

    private String provenance(TaskNode node, StateSnapshot snapshot) throws Exception {
        String args = JSON.writeValueAsString(Map.of("command", COMMAND));
        var actual = new StepEvaluator.CommandReceipt("sandbox_exec", args, ToolResult.success(receipt(OUTPUT)), proof());
        assertThat(evaluator.evaluate(node, ToolResult.success("{}"), "", List.of(actual), snapshot).ok()).isTrue();
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        return JSON.readTree(captured.getValue()).path("commandContract").path("userInputProvenance").asText();
    }

    private static Map<String, Object> explicitInput() {
        return Map.of("schemaVersion", 1, "planVersion", 1, "nodeId", "compute",
                "command", COMMAND, "candidate", "original");
    }

    private static StateSnapshot snapshot(TaskNode node, Map<String, Object> execution) {
        return new StateSnapshot(1, "session-1", "execution-1", null,
                new TaskGraph(List.of(node)), execution, Map.of(), List.of(), 0);
    }

    private static String receipt(String output) throws Exception {
        return JSON.writeValueAsString(Map.of("success", true, "exit_code", 0, "output", output,
                "output_bytes", output.getBytes(StandardCharsets.UTF_8).length, "output_truncated", false,
                "cleanup", "CONFIRMED", "source_snapshot_sha256", INPUT_HASH, "output_sha256", hash(OUTPUT)));
    }

    private static ManagedSandboxProofRef proof() {
        return new ManagedSandboxProofRef(1, ManagedSandboxProofRef.Outcome.SUCCESS,
                new SandboxExecutionIdentity("tenant-1", "7", "session-1",
                        SandboxValidationContext.executionId("tenant-1", 7L, "session-1", "execution-1"),
                        UUID.fromString("2ecb2243-d05b-4db4-b366-52002b14852e")),
                "b".repeat(64), INPUT_HASH, hash(OUTPUT), "provider-1", "c".repeat(64),
                "d".repeat(64), 4, Map.of());
    }

    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
