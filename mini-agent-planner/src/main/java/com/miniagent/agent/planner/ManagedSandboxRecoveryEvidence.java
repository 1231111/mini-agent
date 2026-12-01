package com.miniagent.agent.planner;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.execution.ActionExecutionStatus;
import com.miniagent.agent.execution.ActionJournal;
import com.miniagent.agent.execution.ActionJournalEvent;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxRequestFactory;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.spi.SandboxCleanupState;
import com.miniagent.agent.sandbox.spi.SandboxExecutionState;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Re-observe two original managed operations; selectors and model text never grant authority. */
final class ManagedSandboxRecoveryEvidence {
    private static final int HISTORY_LIMIT = 200;
    private static final int MAX_OUTPUT = 16_000;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private ManagedSandboxRecoveryEvidence() { }

    static Map<String, Object> verified(StateSnapshot snapshot, TaskNode node, StepEvaluator.CommandReceipt current,
                                        ActionJournal journal, ManagedSandboxExecutionCoordinator coordinator,
                                        ManagedSandboxRequestFactory factory, ManagedSandboxValidationVerifier verifier) {
        if (snapshot == null || node == null || current == null || current.result() == null
                || !current.result().isSuccess() || !"sandbox_exec".equals(current.toolName())
                || journal == null || coordinator == null || factory == null || verifier == null
                || snapshot.planVersion() <= 1 || !node.equals(snapshot.graph().byId(node.id()))
                || !"compute".equals(node.capability()) || !node.doneWhen().isCommand()) return null;
        try (var scope = SandboxValidationContext.bind(snapshot.executionId())) {
            Object rawInput = snapshot.execution().get(ExplicitSandboxInput.STATE_KEY);
            if (!(rawInput instanceof Map<?, ?> input) || !Objects.equals(input.get("schemaVersion"), 1)
                    || !(input.get("planVersion") instanceof Number firstVersion) || firstVersion.longValue() != 1
                    || !(input.get("nodeId") instanceof String firstNode) || firstNode.isBlank()
                    || !(input.get("command") instanceof String command) || command.isBlank()
                    || !(input.get("candidate") instanceof String original) || original.isBlank()
                    || !command.equals(node.doneWhen().criteria())) return null;
            Object rawGuard = snapshot.execution().get(RecoveryExecutionGuard.STATE_KEY);
            if (!(rawGuard instanceof Map<?, ?> guards)
                    || !(guards.get(snapshot.planVersion() + ":" + node.id()) instanceof Map<?, ?> guard)
                    || !snapshot.executionId().equals(guard.get("executionId"))
                    || !(guard.get("sourcePlanVersion") instanceof Number source) || source.longValue() != 1
                    || !(guard.get("targetPlanVersion") instanceof Number target) || target.longValue() != snapshot.planVersion()
                    || !(guard.get("sourceNodeIds") instanceof List<?> ids) || !ids.equals(List.of(firstNode))
                    || !(guard.get("sourceEffects") instanceof List<?> effects) || effects.size() != 1
                    || !(effects.getFirst() instanceof Map<?, ?> effect)
                    || !firstNode.equals(effect.get("nodeId")) || !"sandbox_exec".equals(effect.get("tool"))
                    || !"FAILED".equals(effect.get("status")) || !(effect.get("resultSha256") instanceof String failedResultDigest)
                    || !failedResultDigest.matches("[a-f0-9]{64}")) return null;
            if (!hasAppliedRecovery(snapshot)) return null;
            Object rawOps = snapshot.execution().get(ManagedSandboxRecoveryMetadata.OPERATIONS);
            if (!(rawOps instanceof Map<?, ?> operations) || operations.size() > 32) return null;
            ManagedSandboxRecoveryMetadata.Selector failed = null, success = null;
            for (var entry : operations.entrySet()) {
                var selector = entry.getValue() instanceof ManagedSandboxRecoveryMetadata.Selector direct ? direct
                        : PlannerStateJson.MAPPER.convertValue(entry.getValue(), ManagedSandboxRecoveryMetadata.Selector.class);
                if (!Objects.equals(entry.getKey(), selector.correlation().operationReceiptId())) return null;
                if (selector.planVersion() == 1 && firstNode.equals(selector.nodeId())) {
                    if (failed != null) return null; failed = selector;
                }
                if (selector.planVersion() == snapshot.planVersion() && node.id().equals(selector.nodeId())) {
                    if (success != null) return null; success = selector;
                }
            }
            if (failed == null || success == null || !command.equals(failed.command()) || !command.equals(success.command())) return null;
            var a = failed.correlation(); var b = success.correlation();
            if (!SandboxValidationContext.matches(a.identity()) || !SandboxValidationContext.matches(b.identity())
                    || !a.effectReceiptId().equals(b.effectReceiptId()) || a.effectAttempt() != 1 || b.effectAttempt() != 2
                    || a.operationReceiptId().equals(b.operationReceiptId())
                    || !a.equals(journal.sandboxOperationByReceipt(a.effectReceiptId(), a.effectAttempt()).orElse(null))
                    || !b.equals(journal.sandboxOperationByReceipt(b.effectReceiptId(), b.effectAttempt()).orElse(null))) return null;
            JsonNode failedArgs = JSON.readTree(failed.arguments()), successArgs = JSON.readTree(success.arguments());
            if (failedArgs == null || successArgs == null || !failedArgs.isObject() || !successArgs.isObject()
                    || !failedArgs.path("command").isTextual() || !successArgs.path("command").isTextual()
                    || !command.equals(failedArgs.path("command").textValue())
                    || !command.equals(successArgs.path("command").textValue())
                    || !failedArgs.path("candidate").isTextual() || !original.equals(failedArgs.path("candidate").textValue())
                    || !successArgs.path("candidate").isTextual()) return null;
            String repaired = successArgs.path("candidate").textValue();
            if (repaired.isBlank() || original.equals(repaired)
                    || !repaired.equals(node.toolArguments().get("candidate"))
                    || !command.equals(node.toolArguments().get("command"))) return null;
            var fother = ((com.fasterxml.jackson.databind.node.ObjectNode) failedArgs).deepCopy(); fother.remove("candidate");
            var sother = ((com.fasterxml.jackson.databind.node.ObjectNode) successArgs).deepCopy(); sother.remove("candidate");
            if (!fother.equals(sother)) return null;
            String successResultDigest = sha256(current.result().legacyText());
            var firstEvents = journal.history(a.operationReceiptId(), HISTORY_LIMIT, 0);
            var lastEvents = journal.history(b.operationReceiptId(), HISTORY_LIMIT, 0);
            var effectEvents = journal.history(a.effectReceiptId(), HISTORY_LIMIT, 0);
            if (!stableHistory(firstEvents, a.operationReceiptId()) || !stableHistory(lastEvents, b.operationReceiptId())
                    || !stableHistory(effectEvents, a.effectReceiptId())) return null;
            var firstTerminal = terminal(firstEvents, a.operationAttempt(), ActionExecutionStatus.FAILED, failedResultDigest, false);
            var lastTerminal = terminal(lastEvents, b.operationAttempt(), ActionExecutionStatus.SUCCEEDED, successResultDigest, false);
            if (firstTerminal == null || lastTerminal == null || effectEvents.size() != 4) return null;
            var firstClaim = effectEvents.getFirst();
            if (firstClaim.attempt() != a.effectAttempt() || firstClaim.fromStatus() != null
                    || firstClaim.toStatus() != ActionExecutionStatus.RUNNING
                    || firstClaim.source() != ActionJournalEvent.Source.EFFECT_CLAIM) return null;
            var firstEffect = effectEvents.get(1); var retryClaim = effectEvents.get(2); var lastEffect = effectEvents.get(3);
            if (!matchesTerminal(firstEffect, a.effectAttempt(), ActionExecutionStatus.FAILED, failedResultDigest, true)
                    || retryClaim.attempt() != b.effectAttempt() || retryClaim.fromStatus() != ActionExecutionStatus.FAILED
                    || retryClaim.toStatus() != ActionExecutionStatus.RUNNING
                    || retryClaim.source() != ActionJournalEvent.Source.EFFECT_RETRY_CLAIM
                    || !failedResultDigest.equals(retryClaim.resultDigest())
                    || !matchesTerminal(lastEffect, b.effectAttempt(), ActionExecutionStatus.SUCCEEDED, successResultDigest, true)
                    || !(firstTerminal.eventId() < firstEffect.eventId() && firstEffect.eventId() < retryClaim.eventId()
                    && retryClaim.eventId() < lastTerminal.eventId() && lastTerminal.eventId() < lastEffect.eventId())) return null;
            var first = coordinator.resume(a.identity()); var last = coordinator.resume(b.identity());
            if (first == null || last == null || first.reconciliationRequired() || last.reconciliationRequired()
                    || first.failure().isEmpty() || last.completion().isEmpty()) return null;
            var failure = first.failure().orElseThrow(); var completion = last.completion().orElseThrow();
            var failureProof = ManagedSandboxProofRef.from(failure); var successProof = ManagedSandboxProofRef.from(completion);
            ManagedSandboxProofRef currentProof = current.sandboxProof();
            if (currentProof == null && current.result().sandboxCompletion() != null)
                currentProof = ManagedSandboxProofRef.from(current.result().sandboxCompletion());
            if (!successProof.equals(currentProof) || !a.identity().equals(failure.request().identity())
                    || !b.identity().equals(completion.request().identity())
                    || !a.requestDigest().equals(failure.request().requestDigest())
                    || !b.requestDigest().equals(completion.request().requestDigest())
                    || !verifier.verify(failureProof, command) || !verifier.verify(successProof, command)
                    || !factory.matchesCurrentSnapshot(failure.request(), command, original, BuiltinTools.effectiveWorkspaceRoot())
                    || !factory.matchesCurrentSnapshot(completion.request(), command, repaired, BuiltinTools.effectiveWorkspaceRoot())
                    || failure.receipt().state() != SandboxExecutionState.FAILED
                    || failure.receipt().cleanupState() != SandboxCleanupState.CONFIRMED
                    || failure.receipt().exitCode() == null || failure.receipt().exitCode() == 0
                    || completion.receipt().state() != SandboxExecutionState.SUCCEEDED
                    || completion.receipt().cleanupState() != SandboxCleanupState.CONFIRMED
                    || !Objects.equals(completion.receipt().exitCode(), 0)
                    || !completeOutput(failure.outputPreview(), failure.outputByteCount(), failure.outputSha256())
                    || !completeOutput(completion.outputPreview(), completion.outputByteCount(), completion.outputSha256())) return null;
            if (!firstEvents.equals(journal.history(a.operationReceiptId(), HISTORY_LIMIT, 0))
                    || !lastEvents.equals(journal.history(b.operationReceiptId(), HISTORY_LIMIT, 0))
                    || !effectEvents.equals(journal.history(a.effectReceiptId(), HISTORY_LIMIT, 0))) return null;
            var value = Map.<String, Object>of("kind", "VERIFIED_SANDBOX_RECOVERY_SEQUENCE", "order", "FAILURE_THEN_SUCCESS",
                    "command", command, "commandComparison", "EXACT_BYTES", "otherArgumentsComparison", "EXACT_VALUES",
                    "initialCandidate", original, "correctedCandidate", repaired,
                    "initialFailure", Map.of("exitCode", failure.receipt().exitCode(), "output", failure.outputPreview(),
                            "outputSha256", failure.outputSha256(), "cleanup", "CONFIRMED"),
                    "correctedSuccess", Map.of("exitCode", 0, "output", completion.outputPreview(),
                            "outputSha256", completion.outputSha256(), "cleanup", "CONFIRMED"),
                    "invocationObservations", List.of(
                            invocationObservation(0, "FAILED", command, original, failure.receipt().exitCode(),
                                    failure.outputPreview(), failure.outputSha256(), failure.receipt().cleanupState().name(),
                                    failure.request().requestDigest(), failure.request().input().sha256()),
                            invocationObservation(1, "SUCCESS", command, repaired, completion.receipt().exitCode(),
                                    completion.outputPreview(), completion.outputSha256(), completion.receipt().cleanupState().name(),
                                    completion.request().requestDigest(), completion.request().input().sha256())));
            return JSON.writeValueAsBytes(value).length <= LlmJudgeTodoValidator.MAX_EVIDENCE_CHARS / 2 ? value : null;
        } catch (Exception unavailable) {
            com.miniagent.agent.core.ModelCallControl.rethrowIfStopped(unavailable);
            return null;
        }
    }

    /** Called only after both original operations, code inputs and output bytes were revalidated. */
    private static Map<String, Object> invocationObservation(int sequence, String status, String command, String candidate,
                                                            int exitCode, String output, String outputSha256,
                                                            String cleanup, String requestDigest, String inputSha256) throws Exception {
        boolean succeeded = "SUCCESS".equals(status);
        String arguments = JSON.writeValueAsString(Map.of("command", command, "candidate", candidate));
        // This is a projection of the revalidated operation, not a claimed copy
        // of an original conversation message or an unverified raw JSON body.
        String receipt = JSON.writeValueAsString(Map.ofEntries(
                Map.entry("success", succeeded), Map.entry("status", succeeded ? "succeeded" : "failed"),
                Map.entry("exit_code", exitCode), Map.entry("output", output), Map.entry("output_sha256", outputSha256),
                Map.entry("output_bytes", output.getBytes(StandardCharsets.UTF_8).length),
                Map.entry("source_snapshot_sha256", inputSha256), Map.entry("cleanup", cleanup),
                Map.entry("output_truncated", false)));
        return Map.ofEntries(
                Map.entry("sequence", sequence), Map.entry("toolName", "sandbox_exec"), Map.entry("status", status),
                Map.entry("arguments", arguments), Map.entry("receipt", receipt),
                Map.entry("success", succeeded), Map.entry("truncated", false),
                Map.entry("exitCode", exitCode), Map.entry("output", output), Map.entry("outputSha256", outputSha256),
                Map.entry("cleanup", cleanup), Map.entry("requestDigest", requestDigest), Map.entry("inputSha256", inputSha256),
                Map.entry("representation", "REVALIDATED_ORIGINAL_OPERATION_LOGICAL_SEQUENCE"),
                Map.entry("sequenceBasis", "VERIFIED_OPERATION_AND_EFFECT_JOURNAL_ORDER"),
                Map.entry("verifiedBy", "MANAGED_SANDBOX_COORDINATOR_AND_INPUT_SNAPSHOT"));
    }

    private static boolean hasAppliedRecovery(StateSnapshot snapshot) {
        Object raw = snapshot.execution().get(RecoveryStrategyHistory.ATTEMPTS_KEY);
        if (!(raw instanceof List<?> attempts) || attempts.size() > 32) return false;
        return attempts.stream().filter(a -> a instanceof Map<?, ?> m && "APPLIED".equals(m.get("outcome"))
                && Objects.equals(m.get("sessionId"), snapshot.sessionId())
                && Objects.equals(m.get("executionId"), snapshot.executionId())
                && m.get("sourcePlanVersion") instanceof Number source && source.longValue() == 1
                && m.get("targetPlanVersion") instanceof Number target && target.longValue() == snapshot.planVersion()).count() == 1;
    }
    private static boolean stableHistory(List<ActionJournalEvent> events, String id) {
        if (events == null || events.isEmpty() || events.size() >= HISTORY_LIMIT) return false;
        long previous = -1;
        for (var event : events) {
            if (event == null || !id.equals(event.receiptId()) || event.eventId() <= previous) return false;
            previous = event.eventId();
        }
        return true;
    }
    private static ActionJournalEvent terminal(List<ActionJournalEvent> events, int attempt,
                                                ActionExecutionStatus status, String digest, boolean effect) {
        var last = events.getLast(); return matchesTerminal(last, attempt, status, digest, effect) ? last : null;
    }
    private static boolean matchesTerminal(ActionJournalEvent event, int attempt, ActionExecutionStatus status,
                                           String digest, boolean effect) {
        return event.attempt() == attempt && event.fromStatus() == ActionExecutionStatus.RUNNING
                && event.toStatus() == status && event.source() == ActionJournalEvent.Source.TERMINAL_APPEND
                && digest.equals(event.resultDigest()) && (!effect || ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX.equals(event.errorCode()));
    }
    private static boolean completeOutput(String output, long bytes, String digest) throws Exception {
        return output != null && bytes >= 0 && bytes <= MAX_OUTPUT && output.getBytes(StandardCharsets.UTF_8).length == bytes
                && Objects.equals(digest, sha256(output));
    }
    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
