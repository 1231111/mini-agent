package com.miniagent.agent.planner;

import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.trace.AgentStepNode;
import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.trace.TraceRecorder;
import com.miniagent.common.RunStatus;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 失败诊断四类 + 按类熔断。
 */
@Component
public class RecoveryEngine {

    private static final Logger log = LoggerFactory.getLogger(RecoveryEngine.class);

    private final PlannerStateStore stateStore;
    private final CapabilityRegistry capabilityRegistry;
    private final PlannerProperties properties;
    private TraceRecorder traceRecorder;

    public RecoveryEngine(PlannerStateStore stateStore,
                          CapabilityRegistry capabilityRegistry,
                          PlannerProperties properties) {
        this.stateStore = stateStore;
        this.capabilityRegistry = capabilityRegistry;
        this.properties = properties;
    }

    public void setTraceRecorder(TraceRecorder traceRecorder) {
        this.traceRecorder = traceRecorder;
    }

    public FailureDiagnosis diagnose(TaskNode node, String tool, String error) {
        return diagnose(node, tool, error, ToolErrorCode.NONE);
    }

    public FailureDiagnosis diagnose(TaskNode node, String tool, String error,
                                     ToolErrorCode errorCode) {
        FailureKind kind = classify(errorCode, error);
        if ("tool_surface".equals(tool)) {
            return new FailureDiagnosis(FailureClass.REWRITE_GRAPH, FailureKind.UNKNOWN_TOOL,
                    node == null ? "" : node.id(), tool, error,
                    "根据必需工具与实际工具面的缺口重规划能力；保留冻结验收与产物，工具完整前不得重跑原节点");
        }
        ActionRetryPolicy policy = ActionRetryPolicy.forCapability(
                node == null ? "" : node.capability());
        FailureClass fc = mapClass(kind, node == null ? 0 : node.retryCount(),
                policy, errorCode);
        // A confirmed offline test/compile failure requires an actual source
        // repair. Re-running the identical sandbox command cannot correct it.
        // UNKNOWN, timeout and infrastructure failures retain their existing
        // reconciliation/transient handling rather than being called safe to retry.
        if ("sandbox_exec".equals(tool)
                && (errorCode == ToolErrorCode.EXECUTION_FAILED || errorCode == ToolErrorCode.CONFLICT)) {
            fc = FailureClass.REWRITE_GRAPH;
        }
        String fix = switch (fc) {
            case LOCAL_REPAIR -> "修正参数/纠偏后重试同一工具";
            case REPLACE_TOOL -> "更换同类能力工具";
            case REWRITE_GRAPH -> "重写任务子图";
            case REVISE_GOAL -> "修订 Goal 约束";
        };
        return new FailureDiagnosis(fc, kind, node == null ? "" : node.id(), tool, error, fix);
    }

    /**
     * Acceptance is a control-loop failure, not an ordinary tool retry.  The
     * feedback is already the result of a frozen-criterion evaluation, so the
     * next action must be a strategy change (a focused sub-graph) rather than
     * another invocation of the same node with a larger retry counter.
     */
    public FailureDiagnosis diagnoseAcceptance(TaskNode node, String tool, AcceptanceFeedback feedback) {
        String id = node == null ? "" : node.id();
        String reason = acceptanceReason(feedback);
        String fix = feedback != null && feedback.nextAction() == AcceptanceFeedback.NextAction.COLLECT_EVIDENCE
                ? "按验收反馈补齐缺失的真实工具证据；保留已有产物和成功节点，完成后重新验收"
                : "根据验收反馈重新规划未完成子图；先核验现状，再修复实际缺陷并重新验收";
        return new FailureDiagnosis(FailureClass.REWRITE_GRAPH, FailureKind.EVAL_FAILED,
                id, tool, reason, fix);
    }

    /** Semantic checks without a structured judge response still require a strategy change. */
    public FailureDiagnosis diagnoseSemanticFailure(TaskNode node, String tool, String reason) {
        return new FailureDiagnosis(FailureClass.REWRITE_GRAPH, FailureKind.EVAL_FAILED,
                node == null ? "" : node.id(), tool,
                reason == null ? "语义验收未通过" : reason,
                "重新规划当前验收失败节点；先补齐可信观察或验证步骤，禁止盲目重复相同动作");
    }

    private static String acceptanceReason(AcceptanceFeedback feedback) {
        if (feedback == null) return "语义验收未通过：未返回结构化反馈";
        StringBuilder out = new StringBuilder("语义验收反馈")
                .append(" criterionId=").append(feedback.criterionId())
                .append(" kind=").append(feedback.kind())
                .append(" nextAction=").append(feedback.nextAction())
                .append(" reason=").append(abbreviate(feedback.reason(), 1200));
        if (!feedback.missingEvidence().isEmpty()) {
            out.append(" missingEvidence=").append(feedback.missingEvidence());
        }
        return abbreviate(out.toString(), 2200);
    }

    static FailureKind classify(ToolErrorCode code, String error) {
        if (code != null && code != ToolErrorCode.NONE) {
            return switch (code) {
                case INVALID_ARGUMENT -> FailureKind.PARAM_ERROR;
                case UNKNOWN_TOOL -> FailureKind.UNKNOWN_TOOL;
                case PERMISSION_DENIED -> FailureKind.PERMISSION_DENIED;
                case TIMEOUT -> FailureKind.TIMEOUT;
                case RATE_LIMITED, DEPENDENCY_UNAVAILABLE, RESOURCE_BUSY -> FailureKind.RESOURCE_EXHAUSTED;
                case CONFLICT -> FailureKind.CONFLICT;
                case NOT_FOUND, EXECUTION_FAILED, INTERNAL_ERROR -> FailureKind.TOOL_ERROR;
                case MODEL_AUTHENTICATION_FAILED, MODEL_CONTEXT_LIMIT, MODEL_TOOL_HISTORY_INVALID,
                        MODEL_REASONING_HISTORY_INVALID, MODEL_INVALID_REQUEST,
                        MODEL_PERMANENT_FAILURE -> FailureKind.GENERIC;
                case CANCELLED -> FailureKind.GENERIC;
                case EMPTY_RESULT, OUTCOME_UNKNOWN -> FailureKind.EVAL_FAILED;
                case NONE -> classifyKind(error);
            };
        }
        return classifyKind(error);
    }

    static FailureKind classifyKind(String error) {
        String err = error == null ? "" : error.toLowerCase(Locale.ROOT);
        if (err.startsWith("drift:") || err.contains("drift:")) {
            return FailureKind.DRIFT;
        }
        if (err.contains("硬闸门") || err.contains("hard_gate") || err.contains("hard gate"))
            return FailureKind.HARD_GATE;
        if (err.contains("orphan_running")) {
            return FailureKind.ORPHAN_RUNNING;
        }
        if (err.contains("未知工具") || err.contains("unknown tool") || err.contains("not found")
                || err.contains("unsupported") || err.contains("不可用") || err.contains("unavailable"))
            return FailureKind.UNKNOWN_TOOL;
        if (err.contains("参数") || err.contains("argument") || err.contains("missing")
                || err.contains("required") || (err.contains("json") && err.contains("parse")))
            return FailureKind.PARAM_ERROR;
        if (err.contains("evidence") || err.contains("语义验收") || err.contains("file_exists")
                || err.contains("验收") || err.contains("eval"))
            return FailureKind.EVAL_FAILED;
        if (err.contains("no ready") || err.contains("无 ready")) {
            return FailureKind.NO_READY;
        }
        if (err.contains("目标") || err.contains("goal") || err.contains("无法完成")
                || err.contains("contradict"))
            return FailureKind.GOAL_BLOCKED;
        if (err.contains("\"error\"") || err.contains("timeout") || err.contains("工具执行"))
            return FailureKind.TOOL_ERROR;
        return FailureKind.GENERIC;
    }

    static FailureClass mapClass(FailureKind kind, int retryCount) {
        return mapClass(kind, retryCount, ActionRetryPolicy.none(), ToolErrorCode.NONE);
    }

    static FailureClass mapClass(FailureKind kind, int retryCount,
                                 ActionRetryPolicy policy, ToolErrorCode code) {
        if (policy != null && policy.retryable(code) && policy.withinLocalAttempts(retryCount)) {
            return FailureClass.LOCAL_REPAIR;
        }
        return switch (kind) {
            case PARAM_ERROR, HARD_GATE -> FailureClass.LOCAL_REPAIR;
            case UNKNOWN_TOOL -> FailureClass.REPLACE_TOOL;
            case TOOL_BUDGET_EXHAUSTED -> FailureClass.REWRITE_GRAPH;
            case DRIFT -> retryCount >= 1 ? FailureClass.REWRITE_GRAPH : FailureClass.LOCAL_REPAIR;
            case EVAL_FAILED, TOOL_ERROR, GENERIC, ORPHAN_RUNNING -> {
                if (retryCount >= 2) {
                    yield FailureClass.REWRITE_GRAPH;
                }
                if (retryCount >= 1) {
                    yield FailureClass.REPLACE_TOOL;
                }
                yield FailureClass.LOCAL_REPAIR;
            }
            case NO_READY -> FailureClass.REWRITE_GRAPH;
            case GOAL_BLOCKED, PERMISSION_DENIED -> FailureClass.REVISE_GOAL;
            case TIMEOUT, RESOURCE_EXHAUSTED, CONFLICT, DEPENDENCY_FAILED -> {
                if (retryCount >= 1) {
                    yield FailureClass.REWRITE_GRAPH;
                }
                yield FailureClass.LOCAL_REPAIR;
            }
        };
    }

    public int classLimit(FailureClass fc) {
        return switch (fc) {
            case LOCAL_REPAIR -> properties.getMaxLocalRepair();
            case REPLACE_TOOL -> properties.getMaxReplaceTool();
            case REWRITE_GRAPH -> properties.getMaxRewriteGraph();
            case REVISE_GOAL -> properties.getMaxReviseGoal();
        };
    }

    /** Recovery counters live in the execution map so old snapshots stay readable. */
    public static int counter(Object value) {
        return RecoveryBudget.counter(value);
    }

    public int classCount(StateSnapshot snap, FailureClass fc) {
        if (snap == null || fc == null) {
            return 0;
        }
        return RecoveryBudget.classUsed(snap, fc);
    }

    public int classCount(StateSnapshot snap, TaskNode node, FailureDiagnosis failure) {
        if (snap == null || node == null || failure == null || failure.failureClass() == null) return 0;
        return RecoveryBudget.classUsed(snap, node, failure);
    }

    /**
     * 应用恢复并 CAS 升版本。总上限或分类熔断时返回 empty。
     */
    public Optional<StateSnapshot> recover(String sessionId, FailureDiagnosis dx) {
        return recover(sessionId, stateStore.get(sessionId).orElse(null), dx);
    }

    /** A diagnosis belongs to the exact execution and plan that produced it, never a later task. */
    public Optional<StateSnapshot> recover(String sessionId, StateSnapshot expected, FailureDiagnosis dx) {
        if (StringUtils.isBlank(sessionId) || expected == null || dx == null
                || StringUtils.isBlank(expected.sessionId()) || StringUtils.isBlank(expected.executionId())) {
            return Optional.empty();
        }
        StateSnapshot cur = stateStore.get(sessionId).orElse(null);
        if (cur == null || !java.util.Objects.equals(expected.sessionId(), cur.sessionId())
                || !java.util.Objects.equals(expected.executionId(), cur.executionId())
                || expected.planVersion() != cur.planVersion() || expected.version() != cur.version()) {
            log.info("Recovery 拒绝过期失败诊断 session={} task={}", sessionId, dx.taskId());
            return Optional.empty();
        }
        int roundUsed = RecoveryBudget.roundUsed(cur);
        if (properties.getMaxRecoveries() > 0 && roundUsed >= properties.getMaxRecoveries()) {
            log.warn("Recovery 本轮上限 session={} round={}/{} total={}",
                    sessionId, roundUsed, properties.getMaxRecoveries(), cur.recoveryCount());
            return Optional.empty();
        }
        TaskNode node = cur.graph().byId(dx.taskId());
        if (node == null) {
            return Optional.empty();
        }
        int used = classCount(cur, node, dx);
        int limit = classLimit(dx.failureClass());
        if (used >= limit) {
            log.warn("Recovery 分类熔断 session={} class={} used={}/{}",
                    sessionId, dx.failureClass(), used, limit);
            return Optional.empty();
        }
        if (node.status() == TaskNodeStatus.SUCCESS || node.status() == TaskNodeStatus.CANCELLED
                || dx.failureClass() == FailureClass.REWRITE_GRAPH
                || dx.failureClass() == FailureClass.REVISE_GOAL) {
            // These classes require a validated replacement graph. Resetting the
            // same node used to claim a strategy change without changing any
            // action, and REVISE_GOAL silently appended a guessed constraint.
            return Optional.empty();
        }
        // This is not a failed attempt: it may already have applied a side effect.
        // Only an explicit reconciliation/reset may make the node executable again.
        if (node.status() == TaskNodeStatus.OUTCOME_UNKNOWN
                || node.status() == TaskNodeStatus.RUNNING
                || node.toolStatus() == com.miniagent.agent.tool.ToolStatus.UNKNOWN) {
            log.warn("Recovery 拒绝恢复结果未知节点 session={} task={}", sessionId, node.id());
            return Optional.empty();
        }
        ExecutionEvidence observed = ExecutionEvidence.fromEnvelope(node.output());
        String priorSignature = RecoveryStrategyHistory.failureSignature(node, dx);
        String evidenceSignature = RecoveryStrategyHistory.evidenceSignature(observed);
        boolean safeTransientRetry = node.retryCount() > 0
                && ActionRetryPolicy.forCapability(node.capability()).withinLocalAttempts(node.retryCount())
                && (dx.kind() == FailureKind.TIMEOUT || dx.kind() == FailureKind.RESOURCE_EXHAUSTED)
                && com.miniagent.agent.tool.ToolConcurrencyPolicy.isReadOnly(
                        dx.tool(), argumentsJson(node.toolArguments()));
        List<Object> attempts;
        try { attempts = RecoveryStrategyHistory.attemptRecords(cur.execution().get(RecoveryStrategyHistory.ATTEMPTS_KEY)); }
        catch (IllegalArgumentException invalidHistory) {
            log.warn("Recovery rejected invalid strategy history session={} task={}", sessionId, node.id());
            return Optional.empty();
        }
        if (!safeTransientRetry) {
            for (Object raw : attempts) {
                if (raw instanceof Map<?, ?> attempt
                        && cur.executionId().equals(attempt.get("executionId"))
                        && cur.sessionId().equals(attempt.get("sessionId"))
                        && priorSignature.equals(attempt.get("failureSignature"))
                        && evidenceSignature.equals(attempt.get("evidenceSignature"))
                        && RecoveryStrategyHistory.strategyFingerprint(cur.graph()).equals(attempt.get("strategyFingerprint"))) {
                    log.warn("Recovery 拒绝重复无进展规则策略 session={} task={}", sessionId, node.id());
                    return Optional.empty();
                }
            }
        }

        String recoveryContext = "上一轮失败: " + abbreviate(dx.reason(), 600)
                + "\n建议处置: " + dx.suggestedFix();
        TaskNode recovering = node.withStatus(TaskNodeStatus.RECOVERING)
                .withError(recoveryContext);
        TaskGraph working = cur.graph().replace(recovering);

        TaskGraph nextGraph = switch (dx.failureClass()) {
            case LOCAL_REPAIR -> working.replace(
                    recovering.withStatus(TaskNodeStatus.PENDING).withRetryInc());
            case REPLACE_TOOL -> {
                TaskNode next = recovering.withStatus(TaskNodeStatus.PENDING)
                        .withRetryInc();
                if (capabilityRegistry.containsTool(dx.tool())) {
                    next = next.withBlockedTool(dx.tool());
                }
                yield working.replace(next);
            }
            case REWRITE_GRAPH -> working.replace(
                    recovering.withStatus(TaskNodeStatus.PENDING).withRetryInc());
            case REVISE_GOAL -> working.replace(
                    recovering.withStatus(TaskNodeStatus.PENDING).withRetryInc());
        };
        // REWRITE_GRAPH 的子图重写只走 PlanningLoop.tryLlmReplan；
        // 这里不再拆「准备/执行」过程节点。

        Goal nextGoal = cur.goal();

        Map<String, Object> exec = RecoveryBudget.consume(cur, node, dx,
                properties.getMaxRecoveries(), limit, false);
        exec.put("lastFailureKind", dx.kind().name());

        // Recovery 可能替换工具、重写节点或修订目标，必须让旧 dispatch fence 失效。
        StateSnapshot patched = cur.revisePlan(nextGraph, nextGoal,
                "recovery_" + dx.failureClass().name().toLowerCase())
                .withExecution(exec).withRecoveryInc();
        try { patched = RecoveryStrategyHistory.rememberApplied(patched, cur, node, dx, observed, null, nextGraph); }
        catch (IllegalArgumentException invalidHistory) {
            log.warn("Recovery rejected invalid diagnostic history session={} task={}", sessionId, node.id());
            return Optional.empty();
        }
        try {
            // The graph transition and its recovery audit are one durable workflow
            // transition.  Appending after commit used to leave a successful state
            // without RECOVERY_APPLIED when the worker crashed between the two DB
            // writes; replay then had no audit/diagnostic boundary to resume from.
            DomainEvent recoveryEvent = new DomainEvent(
                    "ev_" + UUID.randomUUID().toString().substring(0, 8),
                    DomainEventType.RECOVERY_APPLIED, null, dx.taskId(),
                    Map.of("class", dx.failureClass().name(), "kind", dx.kind().name(),
                            "tool", dx.tool(), "classCount", used + 1),
                    null);
            StateSnapshot committed = stateStore.commit(sessionId, cur.version(), patched,
                    List.of(recoveryEvent));
            traceRecovery(sessionId, dx, node);
            if (traceRecorder != null) {
                traceRecorder.recordNode(sessionId, 0, AgentStepNode.STATE_COMMIT.name(),
                        "{\"version\":" + committed.version() + ",\"recovery\":true}",
                        RunStatus.SUCCESS.name(), 0);
            }
            return Optional.of(committed);
        } catch (PlannerStateStore.VersionConflictException e) {
            stateStore.appendEvent(sessionId, cur, new DomainEvent(
                    "ev_" + UUID.randomUUID().toString().substring(0, 8),
                    DomainEventType.VERSION_CONFLICT, null, dx.taskId(),
                    Map.of("expected", e.expected(), "actual", e.actual()), null));
            return Optional.empty();
        }
    }

    /**
     * 恢复事件写进轨迹。
     *
     * <p>{@code taskName} 是给人看的：前端要把「从哪个节点重跑/重规划」直接渲染出来，
     * 只有图里那串 {@code rp1_node3} 的 id 没法读。所以这里把节点名一起带上。</p>
     */
    private void traceRecovery(String sessionId, FailureDiagnosis dx, TaskNode failed) {
        if (traceRecorder == null) {
            return;
        }
        String stepType = switch (dx.failureClass()) {
            case LOCAL_REPAIR -> AgentStepNode.RECOVERY_LOCAL.name();
            case REPLACE_TOOL -> AgentStepNode.RECOVERY_REPLACE_TOOL.name();
            case REWRITE_GRAPH -> AgentStepNode.RECOVERY_REWRITE_GRAPH.name();
            case REVISE_GOAL -> AgentStepNode.RECOVERY_REVISE_GOAL.name();
        };
        String taskName = failed == null ? "" : StringUtils.defaultString(failed.name());
        traceRecorder.recordNode(sessionId, 0, stepType,
                "{\"taskId\":\"" + dx.taskId() + "\",\"taskName\":" + quote(taskName)
                        + ",\"kind\":\"" + dx.kind()
                        + "\",\"tool\":\"" + dx.tool()
                        + "\",\"reason\":" + quote(dx.reason()) + "}",
                RunStatus.SUCCESS.name(), 0);
    }

    private static String quote(String s) {
        if (s == null) {
            return "\"\"";
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String argumentsJson(Map<String, Object> arguments) {
        try { return PlannerStateJson.MAPPER.writeValueAsString(arguments); }
        catch (Exception invalid) { return ""; }
    }
}
