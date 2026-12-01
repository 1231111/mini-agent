package com.miniagent.agent.planner;

import com.miniagent.agent.execution.*;
import com.miniagent.agent.sandbox.managed.*;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.*;
import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ManagedSandboxRecoveryEvidenceTest {
    private static final String COMMAND = "assert candidate.value() == 1";
    private static final String OLD = "def value(): return 0";
    private static final String NEW = "def value(): return 1";
    private static final String FAILED_OUTPUT = "AssertionError\n";
    private static final String SUCCESS_OUTPUT = "1\n";
    private static final String FAIL_DIGEST = "f".repeat(64);
    private final ActionJournal journal = mock(ActionJournal.class);
    private final ManagedSandboxExecutionCoordinator coordinator = mock(ManagedSandboxExecutionCoordinator.class);
    private final ManagedSandboxRequestFactory factory = mock(ManagedSandboxRequestFactory.class);
    private final ManagedSandboxValidationVerifier verifier = mock(ManagedSandboxValidationVerifier.class);
    private final LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
    private SandboxValidationContext.Scope validationScope;
    private StateSnapshot snapshot;
    private TaskNode node;
    private StepEvaluator.CommandReceipt current;
    private SandboxOperationCorrelation first, last;
    private ManagedSandboxExecutionCoordinator.VerifiedFailure failure;
    private ManagedSandboxExecutionCoordinator.CompletedExecution success;
    private SandboxExecutionRequest firstRequest, lastRequest;

    @BeforeEach void setup() throws Exception {
        OwnerContext.setCurrentUser(7L); OwnerContext.setCurrentTenant("tenant");
        WorkspaceContext.setSessionOverride("session");
        var exec = SandboxValidationContext.executionId("tenant", 7L, "session", "execution");
        var firstId = new SandboxExecutionIdentity("tenant", "7", "session", exec, UUID.randomUUID());
        var lastId = new SandboxExecutionIdentity("tenant", "7", "session", exec, UUID.randomUUID());
        String args1 = PlannerStateJson.MAPPER.writeValueAsString(Map.of("command", COMMAND, "candidate", OLD));
        String args2 = PlannerStateJson.MAPPER.writeValueAsString(Map.of("command", COMMAND, "candidate", NEW));
        first = correlation("a", "c", args1, firstId, 1);
        last = correlation("b", "d", args2, lastId, 2);
        node = new TaskNode("repaired", "verify", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.SUCCESS, 50, DoneWhen.command(COMMAND).withChecks(List.of("verify recovery sequence")), "sandbox_exec", "", 0, "")
                .withToolArguments(Map.of("command", COMMAND, "candidate", NEW));
        var source = new StateSnapshot(1, "session#1", "execution", null, new TaskGraph(List.of(node)),
                Map.of(), Map.of(), List.of(), 0);
        var revised = source.revisePlan(source.graph(), null, "recovery");
        var initial = new ManagedSandboxRecoveryMetadata.Selector(1, "initial", 1, args1, COMMAND, first);
        var corrected = new ManagedSandboxRecoveryMetadata.Selector(1, "repaired", 2, args2, COMMAND, last);
        var input = Map.of("schemaVersion", 1, "planVersion", 1, "nodeId", "initial", "command", COMMAND, "candidate", OLD,
                "requestLabel", Map.of("schemaVersion", 1, "source", "USER_MESSAGE_DECLARATION",
                        "value", "wasi.acceptance", "declaration", "本轮验收输入标签为 wasi.acceptance"));
        var guard = Map.of("executionId", "execution", "sourcePlanVersion", 1, "targetPlanVersion", 2,
                "sourceNodeIds", List.of("initial"), "sourceEffects", List.of(Map.of("nodeId", "initial",
                        "tool", "sandbox_exec", "status", "FAILED", "resultSha256", FAIL_DIGEST)));
        var attempt = Map.of("sessionId", "session#1", "executionId", "execution", "sourcePlanVersion", 1,
                "targetPlanVersion", 2, "outcome", "APPLIED");
        snapshot = revised.withExecution(Map.of(ExplicitSandboxInput.STATE_KEY, input,
                RecoveryExecutionGuard.STATE_KEY, Map.of("2:repaired", guard),
                RecoveryStrategyHistory.ATTEMPTS_KEY, List.of(attempt),
                ManagedSandboxRecoveryMetadata.OPERATIONS, Map.of(first.operationReceiptId(), initial,
                        last.operationReceiptId(), corrected)));
        firstRequest = request(firstId, first.requestDigest(), "1");
        lastRequest = request(lastId, last.requestDigest(), "2");
        validationScope = SandboxValidationContext.bind("execution");
        failure = mock(ManagedSandboxExecutionCoordinator.VerifiedFailure.class);
        success = mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class);
        var binding = new SandboxOperationJournal.ProviderBinding("test", "3".repeat(64), "4".repeat(64));
        var failedReceipt = mock(SandboxExecutionReceipt.class);
        when(failedReceipt.state()).thenReturn(SandboxExecutionState.FAILED);
        when(failedReceipt.cleanupState()).thenReturn(SandboxCleanupState.CONFIRMED);
        when(failedReceipt.exitCode()).thenReturn(1);
        var successReceipt = mock(SandboxExecutionReceipt.class);
        when(successReceipt.state()).thenReturn(SandboxExecutionState.SUCCEEDED);
        when(successReceipt.cleanupState()).thenReturn(SandboxCleanupState.CONFIRMED);
        when(successReceipt.exitCode()).thenReturn(0);
        when(failure.request()).thenReturn(firstRequest); when(failure.provider()).thenReturn(binding);
        when(failure.receipt()).thenReturn(failedReceipt); when(failure.outputPreview()).thenReturn(FAILED_OUTPUT);
        when(failure.outputByteCount()).thenReturn((long) FAILED_OUTPUT.getBytes(StandardCharsets.UTF_8).length);
        when(failure.outputSha256()).thenReturn(hash(FAILED_OUTPUT)); when(failure.artifactSha256ById()).thenReturn(Map.of());
        when(success.request()).thenReturn(lastRequest); when(success.provider()).thenReturn(binding);
        when(success.receipt()).thenReturn(successReceipt); when(success.outputPreview()).thenReturn(SUCCESS_OUTPUT);
        when(success.outputByteCount()).thenReturn((long) SUCCESS_OUTPUT.getBytes(StandardCharsets.UTF_8).length);
        when(success.outputSha256()).thenReturn(hash(SUCCESS_OUTPUT)); when(success.artifactSha256ById()).thenReturn(Map.of());
        var firstResult = mock(ManagedSandboxExecutionCoordinator.Result.class);
        var lastResult = mock(ManagedSandboxExecutionCoordinator.Result.class);
        when(firstResult.failure()).thenReturn(Optional.of(failure)); when(lastResult.completion()).thenReturn(Optional.of(success));
        when(coordinator.resume(firstId)).thenReturn(firstResult); when(coordinator.resume(lastId)).thenReturn(lastResult);
        when(verifier.verify(any(ManagedSandboxProofRef.class), eq(COMMAND))).thenReturn(true);
        when(factory.matchesCurrentSnapshot(any(), eq(COMMAND), anyString(), any())).thenReturn(true);
        current = new StepEvaluator.CommandReceipt("sandbox_exec", "{\"command\":\"" + COMMAND + "\"}",
                ToolResult.success(rawSuccess()), ManagedSandboxProofRef.from(success));
        when(journal.sandboxOperationByReceipt(first.effectReceiptId(), 1)).thenReturn(Optional.of(first));
        when(journal.sandboxOperationByReceipt(last.effectReceiptId(), 2)).thenReturn(Optional.of(last));
        String successDigest = hash(rawSuccess());
        when(journal.history(first.operationReceiptId(), 200, 0)).thenReturn(List.of(
                event(1, first.operationReceiptId(), 1, null, ActionExecutionStatus.RUNNING, ActionJournalEvent.Source.CLAIM, "", ""),
                event(3, first.operationReceiptId(), 1, ActionExecutionStatus.RUNNING, ActionExecutionStatus.FAILED,
                        ActionJournalEvent.Source.TERMINAL_APPEND, "EXECUTION_FAILED", FAIL_DIGEST)));
        when(journal.history(last.operationReceiptId(), 200, 0)).thenReturn(List.of(
                event(5, last.operationReceiptId(), 1, null, ActionExecutionStatus.RUNNING, ActionJournalEvent.Source.CLAIM, "", ""),
                event(7, last.operationReceiptId(), 1, ActionExecutionStatus.RUNNING, ActionExecutionStatus.SUCCEEDED,
                        ActionJournalEvent.Source.TERMINAL_APPEND, "NONE", successDigest)));
        when(journal.history(first.effectReceiptId(), 200, 0)).thenReturn(List.of(
                event(2, first.effectReceiptId(), 1, null, ActionExecutionStatus.RUNNING, ActionJournalEvent.Source.EFFECT_CLAIM, "", ""),
                event(4, first.effectReceiptId(), 1, ActionExecutionStatus.RUNNING, ActionExecutionStatus.FAILED,
                        ActionJournalEvent.Source.TERMINAL_APPEND, ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, FAIL_DIGEST),
                event(6, first.effectReceiptId(), 2, ActionExecutionStatus.FAILED, ActionExecutionStatus.RUNNING,
                        ActionJournalEvent.Source.EFFECT_RETRY_CLAIM, ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, FAIL_DIGEST),
                event(8, first.effectReceiptId(), 2, ActionExecutionStatus.RUNNING, ActionExecutionStatus.SUCCEEDED,
                        ActionJournalEvent.Source.TERMINAL_APPEND, ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, successDigest)));
    }

    @AfterEach void cleanup() {
        if (validationScope != null) validationScope.close();
        OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant(); WorkspaceContext.clearAll();
    }

    @Test void onlyVerifiedOrderedFailureThenCandidateChangeBecomesEvidence() throws Exception {
        var evidence = verify();
        assertThat(evidence).containsEntry("order", "FAILURE_THEN_SUCCESS").containsEntry("command", COMMAND)
                .containsEntry("initialCandidate", OLD).containsEntry("correctedCandidate", NEW);
        assertThat(((Map<?, ?>) evidence.get("initialFailure")).get("exitCode")).isEqualTo(1);
        assertThat(((Map<?, ?>) evidence.get("initialFailure")).get("output")).isEqualTo(FAILED_OUTPUT);
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(firstRequest), eq(COMMAND), eq(OLD), any());
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(lastRequest), eq(COMMAND), eq(NEW), any());
        // A persisted receipt deliberately carries command only, not candidate.
        assertThat(PlannerStateJson.MAPPER.readTree(current.arguments()).has("candidate")).isFalse();
    }

    @Test void verifiedInvocationObservationsExposeActualCodeInputsInFailureThenSuccessOrder() throws Exception {
        var evidence = PlannerStateJson.MAPPER.valueToTree(verify());
        var observations = evidence.path("invocationObservations");
        assertThat(observations.isArray()).isTrue();
        assertThat(observations.size()).isEqualTo(2);
        var failed = observations.get(0);
        var corrected = observations.get(1);
        assertThat(failed.path("sequence").intValue()).isZero();
        assertThat(failed.path("status").textValue()).isEqualTo("FAILED");
        var failedArguments = PlannerStateJson.MAPPER.readTree(failed.path("arguments").textValue());
        assertThat(failedArguments.path("command").textValue()).isEqualTo(COMMAND);
        assertThat(failedArguments.path("candidate").textValue()).isEqualTo(OLD);
        assertThat(failed.path("success").booleanValue()).isFalse();
        assertThat(failed.path("exitCode").intValue()).isEqualTo(1);
        assertThat(failed.path("output").textValue()).isEqualTo(FAILED_OUTPUT);
        assertThat(failed.path("outputSha256").textValue()).isEqualTo(hash(FAILED_OUTPUT));
        assertThat(failed.path("requestDigest").textValue()).isEqualTo(firstRequest.requestDigest());
        assertThat(failed.path("inputSha256").textValue()).isEqualTo(firstRequest.input().sha256());
        assertThat(corrected.path("sequence").intValue()).isEqualTo(1);
        assertThat(corrected.path("status").textValue()).isEqualTo("SUCCESS");
        var correctedArguments = PlannerStateJson.MAPPER.readTree(corrected.path("arguments").textValue());
        assertThat(correctedArguments.path("command").textValue()).isEqualTo(COMMAND);
        assertThat(correctedArguments.path("candidate").textValue()).isEqualTo(NEW);
        assertThat(corrected.path("success").booleanValue()).isTrue();
        assertThat(corrected.path("exitCode").intValue()).isZero();
        assertThat(corrected.path("output").textValue()).isEqualTo(SUCCESS_OUTPUT);
        assertThat(corrected.path("outputSha256").textValue()).isEqualTo(hash(SUCCESS_OUTPUT));
        assertThat(corrected.path("requestDigest").textValue()).isEqualTo(lastRequest.requestDigest());
        assertThat(corrected.path("inputSha256").textValue()).isEqualTo(lastRequest.input().sha256());
        for (var observation : observations) {
            assertThat(observation.path("toolName").textValue()).isEqualTo("sandbox_exec");
            assertThat(observation.path("cleanup").textValue()).isEqualTo("CONFIRMED");
            assertThat(observation.path("verifiedBy").textValue())
                    .isEqualTo("MANAGED_SANDBOX_COORDINATOR_AND_INPUT_SNAPSHOT");
            var arguments = PlannerStateJson.MAPPER.readTree(observation.path("arguments").textValue());
            assertThat(arguments.size()).isEqualTo(2);
            assertThat(arguments.has("timeout")).isFalse();
            assertThat(arguments.has("description")).isFalse();
            var receipt = PlannerStateJson.MAPPER.readTree(observation.path("receipt").textValue());
            assertThat(receipt.path("exit_code").intValue()).isEqualTo(observation.path("exitCode").intValue());
            assertThat(receipt.path("output").textValue()).isEqualTo(observation.path("output").textValue());
            assertThat(receipt.path("output_sha256").textValue()).isEqualTo(observation.path("outputSha256").textValue());
            assertThat(receipt.path("source_snapshot_sha256").textValue()).isEqualTo(observation.path("inputSha256").textValue());
            assertThat(receipt.path("success").booleanValue()).isEqualTo(observation.path("success").booleanValue());
            assertThat(observation.path("representation").textValue())
                    .isEqualTo("REVALIDATED_ORIGINAL_OPERATION_LOGICAL_SEQUENCE");
            assertThat(observation.path("sequenceBasis").textValue()).isEqualTo("VERIFIED_OPERATION_AND_EFFECT_JOURNAL_ORDER");
            assertThat(observation.path("truncated").booleanValue()).isFalse();
            assertThat(observation.has("callMessageIndex")).isFalse();
            assertThat(observation.has("resultMessageIndex")).isFalse();
        }
        org.mockito.Mockito.verify(coordinator).resume(first.identity());
        org.mockito.Mockito.verify(coordinator).resume(last.identity());
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(firstRequest), eq(COMMAND), eq(OLD), any());
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(lastRequest), eq(COMMAND), eq(NEW), any());
    }

    @Test void missingUnknownOrTamperedProofNeverBecomesEvidence() throws Exception {
        var unresolved = mock(ManagedSandboxExecutionCoordinator.Result.class);
        when(unresolved.reconciliationRequired()).thenReturn(true);
        when(coordinator.resume(first.identity())).thenReturn(unresolved);
        assertThat(verify()).isNull();
        var observedFailure = mock(ManagedSandboxExecutionCoordinator.Result.class);
        when(observedFailure.failure()).thenReturn(Optional.of(failure));
        when(coordinator.resume(first.identity())).thenReturn(observedFailure);
        assertThat(verify()).isNotNull();
        when(factory.matchesCurrentSnapshot(eq(firstRequest), eq(COMMAND), eq(OLD), any())).thenReturn(false);
        assertThat(verify()).isNull();
        when(factory.matchesCurrentSnapshot(eq(firstRequest), eq(COMMAND), eq(OLD), any())).thenReturn(true);
        when(failure.outputPreview()).thenReturn("tampered"); assertThat(verify()).isNull();
        when(failure.outputPreview()).thenReturn(FAILED_OUTPUT);
        when(journal.sandboxOperationByReceipt(first.effectReceiptId(), 1)).thenReturn(Optional.empty());
        assertThat(verify()).isNull();
    }

    @Test void wrongCandidateCommandOrderOrScopeAreRejected() throws Exception {
        var changedNode = node.withToolArguments(Map.of("command", COMMAND, "candidate", OLD));
        assertThat(ManagedSandboxRecoveryEvidence.verified(snapshot.withGraph(new TaskGraph(List.of(changedNode))),
                changedNode, current, journal, coordinator, factory, verifier)).isNull();
        WorkspaceContext.setSessionOverride("other-session"); assertThat(verify()).isNull();
        WorkspaceContext.setSessionOverride("session");
        assertThat(verify()).isNotNull();
        when(journal.history(first.effectReceiptId(), 200, 0)).thenReturn(List.of(
                event(8, first.effectReceiptId(), 2, ActionExecutionStatus.RUNNING, ActionExecutionStatus.SUCCEEDED,
                        ActionJournalEvent.Source.TERMINAL_APPEND, ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, hash(rawSuccess()))));
        assertThat(verify()).isNull();
    }

    @Test void finalJudgeReceivesVerifiedFailureAndSuccessCandidatesWithLiteralRequestLabel() throws Exception {
        StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);
        ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", verifier);
        ReflectionTestUtils.setField(evaluator, "actionJournal", journal);
        ReflectionTestUtils.setField(evaluator, "sandboxCoordinator", coordinator);
        ReflectionTestUtils.setField(evaluator, "sandboxRequestFactory", factory);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString())).thenAnswer(call -> {
            TaskTodoStore.TodoItem item = call.getArgument(0);
            return AcceptanceFeedback.pass(item.doneWhen().substring((DoneWhen.JUDGE + ":").length()),
                    "verified sequence", AcceptanceFeedback.Protocol.STRUCTURED);
        });

        var evaluated = evaluator.evaluate(node, current.result(), "", List.of(current), snapshot);

        assertThat(evaluated.ok()).as(evaluated.reason()).isTrue();
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        var evidence = PlannerStateJson.MAPPER.readTree(captured.getValue());
        assertThat(evidence.path("commandContract").path("userInputProvenance").asText())
                .isEqualTo("USER_MESSAGE_CODE_BLOCK");
        assertThat(evidence.path("userRequestMetadata").path("value").asText()).isEqualTo("wasi.acceptance");
        assertThat(evidence.path("userRequestMetadata").path("declaration").asText())
                .isEqualTo("本轮验收输入标签为 wasi.acceptance");
        assertThat(evidence.path("observationBasis").asText())
                .isEqualTo("VERIFIED_OPERATION_AND_EFFECT_JOURNAL_ORDER");
        var judgeObservations = evidence.path("observations");
        assertThat(judgeObservations.isArray()).isTrue();
        assertThat(judgeObservations.size()).isEqualTo(2);
        assertThat(evidence.path("callCount").asInt()).isEqualTo(2);
        assertThat(evidence.path("pairedCount").asInt()).isEqualTo(2);
        var invocations = evidence.path("verifiedRecoveryInvocations");
        assertThat(invocations.isArray()).isTrue();
        assertThat(invocations.size()).isEqualTo(2);
        var failed = invocations.get(0); var repaired = invocations.get(1);
        assertThat(judgeObservations.get(0)).isEqualTo(failed);
        assertThat(judgeObservations.get(1)).isEqualTo(repaired);
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(PlannerStateJson.MAPPER.readTree(failed.path("arguments").asText()).path("command").asText()).isEqualTo(COMMAND);
        assertThat(PlannerStateJson.MAPPER.readTree(failed.path("arguments").asText()).path("candidate").asText()).isEqualTo(OLD);
        assertThat(failed.path("exitCode").asInt()).isEqualTo(1);
        assertThat(failed.path("output").asText()).isEqualTo(FAILED_OUTPUT);
        assertThat(repaired.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(PlannerStateJson.MAPPER.readTree(repaired.path("arguments").asText()).path("command").asText()).isEqualTo(COMMAND);
        assertThat(PlannerStateJson.MAPPER.readTree(repaired.path("arguments").asText()).path("candidate").asText()).isEqualTo(NEW);
        assertThat(repaired.path("exitCode").asInt()).isZero();
        assertThat(repaired.path("output").asText()).isEqualTo(SUCCESS_OUTPUT);
        assertThat(captured.getValue()).doesNotContain("callMessageIndex", "resultMessageIndex", "FORGED_MODEL_CLAIM");
        org.mockito.Mockito.verify(coordinator).resume(first.identity()); org.mockito.Mockito.verify(coordinator).resume(last.identity());
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(firstRequest), eq(COMMAND), eq(OLD), any());
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(lastRequest), eq(COMMAND), eq(NEW), any());
    }

    @Test void judgeEvidenceIncludesBothAuthoritativeCandidateInvocationsInOrder() throws Exception {
        StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);
        ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", verifier);
        ReflectionTestUtils.setField(evaluator, "actionJournal", journal);
        ReflectionTestUtils.setField(evaluator, "sandboxCoordinator", coordinator);
        ReflectionTestUtils.setField(evaluator, "sandboxRequestFactory", factory);
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString())).thenAnswer(call -> {
            var item = call.getArgument(0, TaskTodoStore.TodoItem.class);
            return AcceptanceFeedback.pass(item.doneWhen().substring((DoneWhen.JUDGE + ":").length()),
                    "verified", AcceptanceFeedback.Protocol.STRUCTURED);
        });

        var evaluated = evaluator.evaluate(node, current.result(), "", List.of(current), snapshot);

        assertThat(evaluated.ok()).as(evaluated.reason()).isTrue();
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), captured.capture());
        var evidence = PlannerStateJson.MAPPER.readTree(captured.getValue());
        assertThat(evidence.path("commandContract").path("userInputProvenance").asText())
                .isEqualTo("USER_MESSAGE_CODE_BLOCK");
        assertThat(evidence.path("userRequestMetadata").path("value").asText()).isEqualTo("wasi.acceptance");
        assertThat(evidence.path("userRequestMetadata").path("declaration").asText())
                .isEqualTo("本轮验收输入标签为 wasi.acceptance");
        var observations = evidence.path("verifiedRecoveryInvocations");
        assertThat(observations.isArray()).isTrue();
        assertThat(observations.size()).isEqualTo(2);
        var failed = observations.get(0); var repaired = observations.get(1);
        var failedArguments = PlannerStateJson.MAPPER.readTree(failed.path("arguments").asText());
        var repairedArguments = PlannerStateJson.MAPPER.readTree(repaired.path("arguments").asText());
        assertThat(failed.path("sequence").asInt()).isZero();
        assertThat(failed.path("toolName").asText()).isEqualTo("sandbox_exec");
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.path("success").asBoolean()).isFalse();
        assertThat(failedArguments.path("command").asText()).isEqualTo(COMMAND);
        assertThat(failedArguments.path("candidate").asText()).isEqualTo(OLD);
        assertThat(failed.path("exitCode").asInt()).isEqualTo(1);
        assertThat(failed.path("output").asText()).isEqualTo(FAILED_OUTPUT);
        assertThat(failed.path("outputSha256").asText()).isEqualTo(hash(FAILED_OUTPUT));
        assertThat(repaired.path("sequence").asInt()).isEqualTo(1);
        assertThat(repaired.path("toolName").asText()).isEqualTo("sandbox_exec");
        assertThat(repaired.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(repaired.path("success").asBoolean()).isTrue();
        assertThat(repairedArguments.path("command").asText()).isEqualTo(COMMAND);
        assertThat(repairedArguments.path("candidate").asText()).isEqualTo(NEW);
        assertThat(repaired.path("exitCode").asInt()).isZero();
        assertThat(repaired.path("output").asText()).isEqualTo(SUCCESS_OUTPUT);
        assertThat(repaired.path("outputSha256").asText()).isEqualTo(hash(SUCCESS_OUTPUT));
        for (var observation : observations) {
            assertThat(observation.path("receipt").asText()).isNotBlank();
            assertThat(observation.path("inputSha256").asText()).hasSize(64);
            assertThat(observation.path("requestDigest").asText()).hasSize(64);
            assertThat(observation.path("cleanup").asText()).isEqualTo("CONFIRMED");
            assertThat(observation.path("representation").asText())
                    .isEqualTo("REVALIDATED_ORIGINAL_OPERATION_LOGICAL_SEQUENCE");
            assertThat(observation.has("callMessageIndex")).isFalse();
            assertThat(observation.has("resultMessageIndex")).isFalse();
            assertThat(observation.has("batch")).isFalse();
        }
        assertThat(captured.getValue()).doesNotContain("FORGED_MODEL_CLAIM");
        org.mockito.Mockito.verify(coordinator).resume(first.identity());
        org.mockito.Mockito.verify(coordinator).resume(last.identity());
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(firstRequest), eq(COMMAND), eq(OLD), any());
        org.mockito.Mockito.verify(factory).matchesCurrentSnapshot(eq(lastRequest), eq(COMMAND), eq(NEW), any());
    }

    private Map<String, Object> verify() { return ManagedSandboxRecoveryEvidence.verified(snapshot, node, current, journal, coordinator, factory, verifier); }
    private static String hash(String text) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
    private static String rawSuccess() throws Exception {
        return PlannerStateJson.MAPPER.writeValueAsString(Map.of("success", true, "status", "succeeded", "exit_code", 0,
                "output", SUCCESS_OUTPUT, "output_bytes", SUCCESS_OUTPUT.getBytes(StandardCharsets.UTF_8).length,
                "output_truncated", false, "cleanup", "CONFIRMED", "source_snapshot_sha256", "2".repeat(64),
                "output_sha256", hash(SUCCESS_OUTPUT)));
    }
    private static SandboxOperationCorrelation correlation(String operation, String request, String args, SandboxExecutionIdentity id, int attempt) {
        return new SandboxOperationCorrelation(1, operation.repeat(64), 1, SandboxOperationCorrelation.commandDigest(args),
                "e".repeat(64), attempt, "f".repeat(64), id, request.repeat(64), SandboxOperationCorrelation.commandDigest(COMMAND), "9".repeat(64));
    }
    private static SandboxExecutionRequest request(SandboxExecutionIdentity id, String digest, String inputHash) {
        var request = mock(SandboxExecutionRequest.class); var input = mock(SandboxInputArtifact.class);
        when(request.identity()).thenReturn(id); when(request.requestDigest()).thenReturn(digest);
        when(request.input()).thenReturn(input); when(input.sha256()).thenReturn(inputHash.repeat(64)); return request;
    }
    private static ActionJournalEvent event(long id, String receipt, int attempt, ActionExecutionStatus from,
                                            ActionExecutionStatus to, ActionJournalEvent.Source source, String code, String digest) {
        return new ActionJournalEvent(id, receipt, attempt, from, to, source, code, digest, 1);
    }
}

