package com.miniagent.agent.planner;

import com.miniagent.agent.tool.ToolStatus;
import org.springframework.stereotype.Component;

/** Explicit human reconciliation. Never exposed as a model tool and never replays an uncertain action. */
@Component
public class UnknownOutcomeReconciler {
    public enum Decision { CONFIRMED_APPLIED, CONFIRMED_NOT_APPLIED }
    public record Request(String executionId, long version, long planVersion, String nodeId,
                          Decision decision, String evidence, boolean confirmed) { }

    private final PlannerStateStore states;

    public UnknownOutcomeReconciler(PlannerStateStore states, StepEvaluator evaluator,
                                   TodoStateProjector projector) {
        this.states = states;
    }

    public StateSnapshot reconcile(String sessionId, Long reviewerId, Request request) {
        return reconcile(sessionId, reviewerId, request, () -> { });
    }

    public StateSnapshot reconcile(String sessionId, Long reviewerId, Request request, Runnable beforeCommit) {
        if (reviewerId == null || request == null || !request.confirmed()
                || request.decision() == null || request.evidence() == null
                || request.evidence().isBlank() || request.evidence().length() > 8000) {
            throw new IllegalArgumentException("请核对实际页面或业务回执，填写不超过8000字的核验依据，并明确确认处理。");
        }
        StateSnapshot current = states.get(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("当前任务没有可核验的执行图。"));
        if (current.version() != request.version() || current.planVersion() != request.planVersion()
                || !java.util.Objects.equals(current.executionId(), request.executionId())) {
            throw new PlannerStateStore.VersionConflictException(request.version(), current.version());
        }
        if (current.graph().hasRunning()) throw new IllegalStateException("请等待任务完全停止后再核验。");
        TaskNode node = current.graph().byId(request.nodeId());
        if (node == null || (node.status() != TaskNodeStatus.OUTCOME_UNKNOWN
                && node.toolStatus() != ToolStatus.UNKNOWN)) {
            throw new IllegalArgumentException("该节点当前不是结果待核验状态，请刷新任务状态。");
        }
        // A graph without RUNNING nodes does not prove that an interrupted worker
        // has stopped, and free-form testimony is not authoritative evidence of
        // an external effect. Neither retry nor success is safe until a durable
        // termination fence and effect-specific evidence are available.
        throw new IllegalStateException("结果仍待核验：无法证明原执行已停止并权威确认副作用，"
                + "不能重新执行或标记完成；原执行记录保持隔离。");
    }
}
