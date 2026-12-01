package com.miniagent.agent.planner;

import com.miniagent.agent.core.GoalContinuationContext;
import com.miniagent.agent.execution.ActionJournal;
import com.miniagent.agent.execution.SandboxOperationResolution;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Reconciles a recorded sandbox-only UNKNOWN cause without ever invoking a tool or submitting a request. */
@Component
public class ManagedSandboxUnknownRecovery {
    private final ActionJournal journal;
    private final PlannerStateStore states;
    private final StepEvaluator evaluator;
    private ManagedSandboxExecutionCoordinator coordinator;
    private ManagedSandboxValidationVerifier verifier;

    public ManagedSandboxUnknownRecovery(ActionJournal journal, PlannerStateStore states, StepEvaluator evaluator) {
        this.journal = journal; this.states = states; this.evaluator = evaluator;
    }

    @Autowired(required = false)
    public void setCoordinator(ManagedSandboxExecutionCoordinator coordinator) { this.coordinator = coordinator; }
    @Autowired(required = false)
    public void setVerifier(ManagedSandboxValidationVerifier verifier) { this.verifier = verifier; }

    /** Any missing, stale, running, mixed-effect or invalid selector preserves the existing quarantine. */
    public StateSnapshot tryRecover(String sessionId, StateSnapshot snapshot, TaskNode node, BooleanSupplier fence) {
        if (snapshot == null || node == null || coordinator == null || verifier == null || GoalContinuationContext.active()
                || fence == null || !(node.status() == TaskNodeStatus.OUTCOME_UNKNOWN || node.status() == TaskNodeStatus.RUNNING
                || node.toolStatus() == ToolStatus.UNKNOWN)) return snapshot;
        try (var ignored = SandboxValidationContext.bind(snapshot.executionId())) {
            var selector = ManagedSandboxRecoveryMetadata.selector(snapshot, node);
            if (selector == null || !fence.getAsBoolean()) return snapshot;
            var correlated = journal.sandboxOperationByReceipt(selector.correlation().effectReceiptId(),
                    selector.correlation().effectAttempt()).orElse(null);
            if (!selector.correlation().equals(correlated)) return snapshot;
            correlated.requireCurrentScope();
            // Only the original durable identity is observed. No code path here can dispatch or execute a replacement.
            var observed = coordinator.resume(correlated.identity());
            ToolResult result;
            SandboxOperationResolution resolution;
            if (observed.completion().isPresent()) {
                // A sandbox call can be an intermediate step. Its success must not certify a larger node.
                if (node.doneWhen() == null || !node.doneWhen().isCommand() || !node.outputs().isEmpty()
                        || !node.doneWhen().semanticChecks().isEmpty()
                        || !node.doneWhen().criteria().equals(selector.command().trim())) return snapshot;
                var completion = observed.completion().orElseThrow();
                resolution = SandboxOperationResolution.verified(correlated, completion, verifier, selector.command());
                result = ToolResult.managedSandboxSuccess(resultJson(true, completion.receipt().exitCode(),
                        completion.outputPreview()), completion);
                if (!evaluator.evaluate(node.withToolStatus(ToolStatus.SUCCESS), result, result.rawText(),
                        List.of(new StepEvaluator.CommandReceipt("sandbox_exec", selector.arguments(), result))).ok()) return snapshot;
            } else if (observed.failure().isPresent()) {
                var failure = observed.failure().orElseThrow();
                resolution = SandboxOperationResolution.verified(correlated, failure, verifier, selector.command());
                result = ToolResult.managedSandboxFailure(resultJson(false, failure.receipt().exitCode(), failure.outputPreview()), failure);
            } else return snapshot;
            if (!fence.getAsBoolean() || !sameSnapshot(snapshot, states.get(sessionId).orElse(null))) return snapshot;
            journal.resolveManagedSandboxOutcome(resolution);
            if (!fence.getAsBoolean()) return snapshot;
            var bindings = new LinkedHashMap<>(node.outputBindings());
            bindings.remove("__sandbox_proof");
            if (result.isSuccess()) bindings.put("__sandbox_proof", resolution.proof().toJson());
            bindings.put("__command_receipt", PlannerStateJson.MAPPER.valueToTree(Map.of(
                    "tool", "sandbox_exec", "command", selector.command())).toString());
            TaskNode reconciled = node.withStatus(result.isSuccess() ? TaskNodeStatus.SUCCESS : TaskNodeStatus.FAILED)
                    .withToolStatus(result.status()).withOutput(result.rawText(), bindings)
                    .withError(result.isSuccess() ? "" : "EXECUTION_FAILED: original sandbox operation returned nonzero exit; "
                            + clip(result.sandboxFailure().outputPreview(), 1000));
            StateSnapshot current = states.get(sessionId).orElse(null);
            if (!sameSnapshot(snapshot, current)) return snapshot;
            StateSnapshot next = ManagedSandboxRecoveryMetadata.clearCause(
                    snapshot.withGraph(snapshot.graph().replace(reconciled)), node.id());
            if (!result.isSuccess()) next = RecoveryRequirement.remember(next, reconciled,
                    new FailureDiagnosis(FailureClass.REWRITE_GRAPH, FailureKind.TOOL_ERROR, node.id(), "sandbox_exec",
                            reconciled.lastError(), "修复已核验的原沙箱失败后再执行，禁止只重跑同一命令"));
            return states.commit(sessionId, snapshot.version(), next);
        } catch (RuntimeException unavailable) {
            return snapshot;
        }
    }

    private static boolean sameSnapshot(StateSnapshot expected, StateSnapshot actual) {
        return actual != null && actual.version() == expected.version() && actual.planVersion() == expected.planVersion()
                && Objects.equals(expected.executionId(), actual.executionId()) && Objects.equals(expected.sessionId(), actual.sessionId());
    }

    private static String resultJson(boolean success, Integer exitCode, String preview) {
        var result = PlannerStateJson.MAPPER.createObjectNode();
        result.put("success", success).put("status", success ? "succeeded" : "failed")
                .put("exit_code", exitCode).put("cleanup", "CONFIRMED").put("output", clip(preview, 16000));
        return result.toString();
    }

    private static String clip(String value, int maximum) {
        if (value == null) return "";
        return value.length() <= maximum ? value : value.substring(0, maximum);
    }
}
