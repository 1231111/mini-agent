package com.miniagent.agent.planner;

import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.tool.ToolConcurrencyPolicy;
import com.miniagent.agent.trace.TraceDataSanitizer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A bounded diagnosis of an exact failed execution. Samples reference actual
 * paired receipts; model explanations remain explicitly unverified hypotheses.
 * This record neither samples the world nor grants permission to act on it.
 */
public record RecoveryDiagnosticRecord(int schemaVersion, String sessionId, String executionId,
                                       long planVersion, String nodeId, String failureKind,
                                       String failureClass, String symptom, String failureSignature,
                                       String evidenceSignature, String frozenContractSignature,
                                       List<ObservationSample> samples, boolean complete,
                                       List<Hypothesis> hypotheses, List<String> evidenceNeeded,
                                       Map<String, String> completedReceipts,
                                       String strategyFingerprint, String proposedAction) {
    public static final int MAX_SAMPLES = 32;
    public static final int MAX_COMPLETED_RECEIPTS = 256;

    public record ObservationSample(String reference, String tool, String argumentsSha256,
                                    String resultSha256, String status, boolean successfulRead,
                                    boolean complete) { }

    /** consideredEvidence is context, never a claim that those receipts prove the hypothesis. */
    public record Hypothesis(String statement, String verificationStatus,
                             List<String> consideredEvidence, List<String> verificationNeeded) {
        public Hypothesis {
            consideredEvidence = List.copyOf(consideredEvidence);
            verificationNeeded = List.copyOf(verificationNeeded);
        }
    }

    public RecoveryDiagnosticRecord {
        if (schemaVersion != 1 || sessionId == null || sessionId.isBlank()
                || executionId == null || executionId.isBlank() || planVersion < 0
                || nodeId == null || nodeId.isBlank() || samples == null || samples.size() > MAX_SAMPLES
                || hypotheses == null || hypotheses.size() > 4 || evidenceNeeded == null
                || evidenceNeeded.size() > 16 || completedReceipts == null
                || completedReceipts.size() > MAX_COMPLETED_RECEIPTS) {
            throw new IllegalArgumentException("Invalid recovery diagnosis record");
        }
        for (String digest : List.of(failureSignature, evidenceSignature, frozenContractSignature,
                strategyFingerprint)) {
            if (digest == null || !digest.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid recovery diagnosis digest");
        }
        samples = List.copyOf(samples);
        hypotheses = List.copyOf(hypotheses);
        evidenceNeeded = List.copyOf(evidenceNeeded);
        completedReceipts = Map.copyOf(completedReceipts);
        proposedAction = proposedAction == null ? "" : proposedAction;
    }

    public static RecoveryDiagnosticRecord capture(StateSnapshot snapshot, TaskNode node,
                                                   FailureDiagnosis failure, AcceptanceFeedback feedback,
                                                   ExecutionEvidence evidence,
                                                   FailureRecoveryPlanner.Decision decision) {
        if (snapshot == null || node == null || failure == null
                || snapshot.graph().byId(node.id()) == null)
            throw new IllegalArgumentException("Diagnosis requires the current failed node");
        ExecutionEvidence actual = evidence == null ? ExecutionEvidence.claims("") : evidence;
        List<ObservationSample> samples = new ArrayList<>();
        for (ExecutionEvidence.Observation observation : actual.observations()) {
            if (observation == null || observation.callMessageIndex() < 0
                    || observation.resultMessageIndex() <= observation.callMessageIndex()
                    || !observation.resultSha256().matches("[0-9a-f]{64}")) continue;
            if (samples.size() == MAX_SAMPLES) break;
            samples.add(new ObservationSample("receipt:" + observation.sequence() + ":" + observation.resultSha256(),
                    observation.toolName(), RecoveryStrategyHistory.digest(observation.arguments()),
                    observation.resultSha256(), observation.status(), observation.success()
                    && !observation.truncated()
                    && ToolConcurrencyPolicy.isReadOnly(observation.toolName(), observation.arguments()),
                    !observation.truncated()));
        }
        List<String> needed = new ArrayList<>();
        if (!actual.completeness().complete()) needed.add("重新采集当前节点完整配对的真实状态回执，不能依据缺失记录推断外部状态");
        if (feedback != null) feedback.missingEvidence().stream().limit(8).map(RecoveryDiagnosticRecord::safe).forEach(needed::add);
        if (decision != null) decision.evidenceNeeded().stream().limit(Math.max(0, 16 - needed.size()))
                .map(RecoveryDiagnosticRecord::safe).forEach(needed::add);
        if (needed.isEmpty()) needed.add("使用当前只读状态采样验证根因假设，并按冻结验收条件复核；模型解释不能作为已确认根因");
        String explanation = decision == null ? failure.suggestedFix() : decision.rootCause();
        Hypothesis hypothesis = new Hypothesis(safe(explanation), "UNVERIFIED_HYPOTHESIS",
                samples.stream().map(ObservationSample::reference).toList(), List.copyOf(needed));
        Map<String, String> successes = new LinkedHashMap<>();
        snapshot.graph().nodes().stream().filter(n -> n.status() == TaskNodeStatus.SUCCESS)
                .limit(MAX_COMPLETED_RECEIPTS).forEach(n -> successes.put(n.id(),
                        RecoveryStrategyHistory.digest(Map.of("output", n.output(), "bindings", n.outputBindings(),
                                "doneWhen", n.doneWhen(), "outputs", n.outputs()))));
        return new RecoveryDiagnosticRecord(1, snapshot.sessionId(), snapshot.executionId(), snapshot.planVersion(),
                node.id(), failure.kind().name(), failure.failureClass().name(), safe(failure.reason()),
                RecoveryStrategyHistory.failureSignature(node, failure),
                RecoveryStrategyHistory.evidenceSignature(actual), RecoveryStrategyHistory.contractSignature(snapshot),
                samples, actual.completeness().complete() && actual.observations().size() <= MAX_SAMPLES,
                List.of(hypothesis), needed, successes, RecoveryStrategyHistory.strategyFingerprint(snapshot.graph()),
                decision == null ? failure.failureClass().name() : decision.action().name());
    }

    private static String safe(String text) {
        String value = TraceDataSanitizer.sanitize(text == null ? "" : text);
        return value.length() > 800 ? value.substring(0, 800) : value;
    }
}
