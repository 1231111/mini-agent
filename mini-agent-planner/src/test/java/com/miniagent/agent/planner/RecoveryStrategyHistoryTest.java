package com.miniagent.agent.planner;

import com.miniagent.agent.tool.ToolResult;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecoveryStrategyHistoryTest {
    @Test void nodeIdsNamesListOrderAndRetryCountsCannotManufactureStrategyProgress() {
        TaskGraph first = strategy("a", "read_file", Map.of("path", "source.txt"));
        TaskNode read = first.nodes().get(0), work = first.nodes().get(1);
        TaskNode renamedRead = new TaskNode("different-read", "cosmetic rename", read.capability(), List.of(),
                read.inputs(), read.outputs(), TaskNodeStatus.PENDING, read.priority(), read.doneWhen(), read.toolHint(),
                read.toolArguments(), "", List.of(), "", 8, "");
        TaskNode renamedWork = node("different-work", "other label", work.capability(), List.of("different-read"),
                work.outputs(), work.doneWhen(), work.toolArguments()).withStatus(TaskNodeStatus.FAILED);
        assertThat(RecoveryStrategyHistory.strategyFingerprint(new TaskGraph(List.of(renamedWork, renamedRead))))
                .isEqualTo(RecoveryStrategyHistory.strategyFingerprint(first));
    }

    @Test void actualArgumentsAndCausalSequenceChangeTheStrategyFingerprint() {
        TaskGraph first = strategy("a", "read_file", Map.of("path", "source.txt"));
        assertThat(RecoveryStrategyHistory.strategyFingerprint(strategy("a", "read_file", Map.of("path", "other.txt"))))
                .isNotEqualTo(RecoveryStrategyHistory.strategyFingerprint(first));
        TaskNode consumer = first.nodes().get(1);
        assertThat(RecoveryStrategyHistory.strategyFingerprint(new TaskGraph(List.of(first.nodes().get(0),
                node(consumer.id(), consumer.name(), consumer.capability(), List.of(), consumer.outputs(),
                        consumer.doneWhen(), consumer.toolArguments())))))
                .isNotEqualTo(RecoveryStrategyHistory.strategyFingerprint(first));
    }

    @Test void replacingAnUnavailableToolIsAMaterialStrategyChange() {
        TaskNode failed = state().graph().nodes().get(0);
        TaskGraph original = new TaskGraph(List.of(failed));
        TaskGraph replaced = new TaskGraph(List.of(failed.withBlockedTool("unavailable_tool")));
        assertThat(RecoveryStrategyHistory.strategyFingerprint(replaced))
                .isNotEqualTo(RecoveryStrategyHistory.strategyFingerprint(original));
        TaskNode one = failed.withBlockedTool("a").withBlockedTool("b");
        TaskNode reordered = failed.withBlockedTool("b").withBlockedTool("a");
        assertThat(RecoveryStrategyHistory.strategyFingerprint(new TaskGraph(List.of(one))))
                .isEqualTo(RecoveryStrategyHistory.strategyFingerprint(new TaskGraph(List.of(reordered))));
    }

    @Test void unchangedFailedGraphCannotBeReopenedByRenaming() {
        StateSnapshot before = state();
        TaskNode failed = before.graph().nodes().get(0);
        TaskGraph renamed = new TaskGraph(List.of(node("renamed", "new label", failed.capability(), List.of(),
                failed.outputs(), failed.doneWhen(), failed.toolArguments())));
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed),
                ExecutionEvidence.claims("I fixed everything"), renamed).code())
                .isEqualTo("RECOVERY_STRATEGY_UNCHANGED");
    }

    @Test void aFailedStrategyCannotReturnAfterAnAlternativeAlsoFailed() {
        StateSnapshot initial = state();
        TaskNode original = initial.graph().nodes().get(0);
        TaskGraph a = strategy("a", "read_file", Map.of("path", "source.txt"));
        StateSnapshot afterA = apply(initial, original, a, ExecutionEvidence.claims(""));
        TaskNode failedA = afterA.graph().byId("awork");
        TaskGraph b = strategy("b", "search_code", Map.of("query", "facts"));
        StateSnapshot afterB = apply(afterA, failedA, b, ExecutionEvidence.claims(""));
        TaskNode failedB = afterB.graph().byId("bwork");
        var denied = RecoveryStrategyHistory.checkCandidate(afterB, failedB, failure(failedB),
                ExecutionEvidence.claims("different prose, same missing facts"), a);
        assertThat(denied.code()).isEqualTo("RECOVERY_STRATEGY_ALREADY_FAILED");
        assertThat(RecoveryStrategyHistory.checkCandidate(afterB, failedB, failure(failedB),
                evidence("new actual file state"), a).allowed()).isTrue();
    }

    @Test void freeFormClaimsAndFailedReadsDoNotChangeEvidenceProgress() {
        assertThat(RecoveryStrategyHistory.evidenceSignature(ExecutionEvidence.claims("I repaired it")))
                .isEqualTo(RecoveryStrategyHistory.evidenceSignature(ExecutionEvidence.claims("new claim")));
        ExecutionEvidence read = evidence("actual state");
        assertThat(RecoveryStrategyHistory.evidenceSignature(new ExecutionEvidence(read.observations(),
                "invented result", read.completeness())))
                .isEqualTo(RecoveryStrategyHistory.evidenceSignature(read));
        assertThat(RecoveryStrategyHistory.evidenceSignature(evidence("actual changed state")))
                .isNotEqualTo(RecoveryStrategyHistory.evidenceSignature(read));
    }

    @Test void diagnosisRetainsFrozenContractAndReceiptHashesButNeverPromotesModelCauseToFact() {
        StateSnapshot before = state();
        TaskNode failed = before.graph().nodes().get(0);
        FailureRecoveryPlanner.Decision decision = new FailureRecoveryPlanner.Decision(1, before.sessionId(),
                before.executionId(), before.planVersion(), failed.id(), FailureRecoveryPlanner.Action.REPLAN,
                "Possibly a stale file snapshot", List.of("Read the current file"), List.of("current file hash"));
        RecoveryDiagnosticRecord record = RecoveryDiagnosticRecord.capture(before, failed, failure(failed),
                null, evidence("actual file state"), decision);
        assertThat(record.hypotheses()).singleElement().satisfies(hypothesis -> {
            assertThat(hypothesis.verificationStatus()).isEqualTo("UNVERIFIED_HYPOTHESIS");
            assertThat(hypothesis.consideredEvidence()).hasSize(1);
            assertThat(hypothesis.verificationNeeded()).contains("current file hash");
        });
        assertThat(record.samples()).singleElement().satisfies(sample -> {
            assertThat(sample.successfulRead()).isTrue();
            assertThat(sample.resultSha256()).matches("[0-9a-f]{64}");
        });
        assertThat(record.frozenContractSignature()).isEqualTo(RecoveryStrategyHistory.contractSignature(before));
        assertThat(record.complete()).isTrue();
        assertThat(RecoveryStrategyHistory.rememberDiagnosis(before, record).execution())
                .containsKey(RecoveryStrategyHistory.DIAGNOSTICS_KEY);
    }

    @Test void diagnosticAndAppliedAttemptCannotCrossExecutionOrPlanFences() {
        StateSnapshot before = state(); TaskNode failed = before.graph().nodes().get(0);
        var record = RecoveryDiagnosticRecord.capture(before, failed, failure(failed), null, null, null);
        assertThatThrownBy(() -> RecoveryStrategyHistory.rememberDiagnosis(
                before.revisePlan(before.graph(), before.goal(), "changed"), record))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecoveryStrategyHistory.rememberApplied(before, before, failed, failure(failed),
                null, null, before.graph())).isInstanceOf(IllegalArgumentException.class);
        assertThat(RecoveryStrategyHistory.checkCandidate(before, failed.withRetryInc(), failure(failed),
                null, strategy("a", "read_file", Map.of("path", "source.txt"))).code())
                .isEqualTo("RECOVERY_STRATEGY_SCOPE_MISMATCH");
    }

    @Test void corruptedHistoryFailsClosedRatherThanForgettingPreviouslyFailedStrategies() {
        StateSnapshot before = state().withExecution(Map.of(RecoveryStrategyHistory.ATTEMPTS_KEY, "corrupt"));
        TaskNode failed = before.graph().nodes().get(0);
        assertThatThrownBy(() -> RecoveryStrategyHistory.checkCandidate(before, failed, failure(failed), null,
                strategy("a", "read_file", Map.of("path", "source.txt"))))
                .isInstanceOf(IllegalArgumentException.class);
        StateSnapshot missingFields = state().withExecution(Map.of(RecoveryStrategyHistory.ATTEMPTS_KEY,
                List.of(Map.of("sessionId", "strategy-session", "executionId", "strategy-execution"))));
        assertThatThrownBy(() -> RecoveryStrategyHistory.checkCandidate(missingFields, failed, failure(failed), null,
                strategy("a", "read_file", Map.of("path", "source.txt"))))
                .isInstanceOf(IllegalArgumentException.class);
        var record = RecoveryDiagnosticRecord.capture(state(), failed, failure(failed), null, null, null);
        StateSnapshot corruptDiagnosis = state().withExecution(Map.of(RecoveryStrategyHistory.DIAGNOSTICS_KEY,
                List.of(Map.of("schemaVersion", 1))));
        assertThatThrownBy(() -> RecoveryStrategyHistory.rememberDiagnosis(corruptDiagnosis, record))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void objectArgumentKeyOrderingIsCanonicalButInputValuesAreNotDiscarded() {
        var one = new java.util.LinkedHashMap<String, Object>(); one.put("path", "file"); one.put("start", 10);
        var two = new java.util.LinkedHashMap<String, Object>(); two.put("start", 10); two.put("path", "file");
        assertThat(RecoveryStrategyHistory.strategyFingerprint(strategy("a", "read_file", one)))
                .isEqualTo(RecoveryStrategyHistory.strategyFingerprint(strategy("b", "read_file", two)));
    }

    private static StateSnapshot apply(StateSnapshot before, TaskNode failed, TaskGraph graph, ExecutionEvidence evidence) {
        StateSnapshot target = before.revisePlan(graph, before.goal(), "test-recovery");
        return RecoveryStrategyHistory.rememberApplied(target, before, failed, failure(failed), evidence, null, graph);
    }

    private static FailureDiagnosis failure(TaskNode node) {
        return new FailureDiagnosis(FailureClass.REWRITE_GRAPH, FailureKind.EVAL_FAILED,
                node.id(), "read_file", "frozen source validation failed", "resample and repair");
    }

    private static StateSnapshot state() {
        TaskNode failed = node("work", "produce report", "transform", List.of(), List.of("report"),
                DoneWhen.validation("all claims must match sources"), Map.of()).withStatus(TaskNodeStatus.FAILED);
        return new StateSnapshot(1, "strategy-session", "strategy-execution",
                new Goal("goal", "produce report", "", "research", Map.of(), List.of("retain scope"),
                        List.of("claims supported")), new TaskGraph(List.of(failed)), Map.of(), Map.of(), List.of(), 0);
    }

    private static TaskGraph strategy(String prefix, String readTool, Map<String, Object> arguments) {
        TaskNode sample = node(prefix + "read", "collect current facts", "file_read", List.of(),
                List.of("source"), DoneWhen.note(), arguments);
        sample = new TaskNode(sample.id(), sample.name(), sample.capability(), sample.dependsOn(), sample.inputs(),
                sample.outputs(), sample.status(), sample.priority(), sample.doneWhen(), readTool, arguments,
                "", List.of(), "", 0, "");
        TaskNode work = node(prefix + "work", "produce report", "transform", List.of(sample.id()), List.of("report"),
                DoneWhen.validation("all claims must match sources"), Map.of());
        return new TaskGraph(List.of(sample, work));
    }

    private static TaskNode node(String id, String name, String capability, List<String> dependsOn,
                                 List<String> outputs, DoneWhen doneWhen, Map<String, Object> arguments) {
        return new TaskNode(id, name, capability, dependsOn, List.of(), outputs, TaskNodeStatus.PENDING,
                50, doneWhen, "", arguments, "", List.of(), "", 0, "");
    }

    private static ExecutionEvidence evidence(String receipt) {
        List<ChatMessage> messages = List.of(AiMessage.from(ToolExecutionRequest.builder().id("actual-read")
                        .name("read_file").arguments("{\"path\":\"source.txt\"}").build()),
                ToolExecutionResultMessage.from("actual-read", "read_file", ToolResult.success(receipt).legacyText()));
        return ExecutionEvidence.fromEnvelope(ExecutionEvidence.build("", messages));
    }
}
