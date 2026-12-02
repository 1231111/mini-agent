package com.miniagent.agent.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.miniagent.agent.coding.DiagnosticCollector;
import com.miniagent.agent.desktop.DesktopInteractionService;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.core.SessionEventCenter;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.hook.ToolHookContext;
import com.miniagent.agent.hook.ToolPreDecision;
import com.miniagent.agent.permission.ExecPolicyService;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.PermissionPolicy;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.permission.AskGrant;
import com.miniagent.agent.permission.SharedAskPersistence;
import com.miniagent.agent.tool.AskUserQuestionTool;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.ToolConcurrencyPolicy;
import com.miniagent.agent.tool.ToolDescriptor;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.PreparedToolExecution;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.tool.ToolSideEffect;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.impl.ExecCommandParams;
import com.miniagent.agent.sandbox.managed.SandboxInvocationContext;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.managed.SandboxDispatchContext;
import com.miniagent.agent.planner.PlannerStateStore;
import com.miniagent.agent.planner.ManagedSandboxRecoveryMetadata;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.todo.TodoTool;
import com.miniagent.agent.todo.TodoSubmissionContext;
import com.miniagent.agent.trace.AgentStepNode;
import com.miniagent.agent.trace.TraceRecorder;
import com.miniagent.common.MessageConstants;
import com.miniagent.common.RunStatus;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.permission.ExecPolicy;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import com.miniagent.agent.core.ExecutionProperties;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import com.miniagent.agent.permission.ToolRiskPolicy;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 工具执行唯一入口。ReAct 循环与规划器绑定动作走同一条管道：
 * 控制面 → fence → 探测限额 → 硬闸门 → 权限 → Hook → Journal → Registry。
 */
@Component
@EnableConfigurationProperties(ExecutionProperties.class)
public class ToolPipeline {

    private static final Logger log = LoggerFactory.getLogger(ToolPipeline.class);
    private static final String BROWSER_EVALUATE = "browser_evaluate";

    /** 只为解析工具参数里的 {@code path}，不复用全局 ObjectMapper：这里不需要任何定制。 */
    private static final ObjectMapper ARGS_JSON = new ObjectMapper();

    private final ExecutionControl executionControl;
    private final ToolHookChain toolHookChain;
    private final SessionPermissionStore permissionStore;
    private final ActionJournal actionJournal;
    private final ToolExecutionGuards toolExecutionGuards;
    private final ToolRegistry toolRegistry;
    /**
     * exec_command 策略。之前这里是一个构造器注入的 {@code final boolean execEnabled} ——
     * 启动后改不了，而用户需要在会话里随时切换，所以改成走 {@link ExecPolicyService}。
     */
    private final ExecPolicyService execPolicyService;
    private SessionEventCenter eventCenter;
    private TraceRecorder traceRecorder;
    /**
     * 代码诊断收集器。写成 setter 注入而不是构造器参数：构造器已被两个测试手工调用，
     * 加参数等于无谓地改测试。这里允许缺席（{@code required=false}），
     * 缺席时只是没有诊断反馈，不影响任何工具执行。
     */
    private DiagnosticCollector diagnosticCollector;
    private DesktopInteractionService desktopInteractionService;
    private TaskTodoStore taskTodoStore;
    private TodoTool todoTool;
    private ManagedSandboxValidationVerifier managedSandboxValidationVerifier;
    private PlannerStateStore plannerStateStore;
    private EffectObserver localFileEffectObserver;
    @Value("${agent.effects.file-verification-required:false}")
    private boolean fileVerificationRequired;
    @Value("${agent.browser.evaluate-enabled:false}")
    private boolean browserEvaluateEnabled;
    @Value("${agent.permissions.ask-grant-ttl-seconds:300}")
    private long askGrantTtlSeconds = 300L;
    private ToolRiskPolicy riskPolicy = new ToolRiskPolicy();

    @Autowired
    public void setRiskPolicy(ToolRiskPolicy policy) { this.riskPolicy = policy; }

    public ToolPipeline(
            ExecutionControl executionControl,
            ToolHookChain toolHookChain,
            SessionPermissionStore permissionStore,
            ActionJournal actionJournal,
            ToolExecutionGuards toolExecutionGuards,
            ToolRegistry toolRegistry,
            ExecPolicyService execPolicyService) {
        this.executionControl = executionControl;
        this.toolHookChain = toolHookChain;
        this.permissionStore = permissionStore;
        this.actionJournal = actionJournal;
        this.toolExecutionGuards = toolExecutionGuards;
        this.toolRegistry = toolRegistry;
        this.execPolicyService = execPolicyService;
    }

    @Autowired(required = false)
    public void setEventCenter(SessionEventCenter eventCenter) {
        this.eventCenter = eventCenter;
    }

    @Autowired(required = false)
    public void setTraceRecorder(TraceRecorder traceRecorder) {
        this.traceRecorder = traceRecorder;
    }

    @Autowired(required = false)
    public void setDiagnosticCollector(DiagnosticCollector diagnosticCollector) {
        this.diagnosticCollector = diagnosticCollector;
    }

    @Autowired(required = false)
    public void setDesktopInteractionService(DesktopInteractionService desktopInteractionService) {
        this.desktopInteractionService = desktopInteractionService;
    }

    @Autowired(required = false)
    public void setTaskTodoStore(TaskTodoStore taskTodoStore) {
        this.taskTodoStore = taskTodoStore;
    }
    @Autowired(required = false)
    public void setTodoTool(TodoTool todoTool) { this.todoTool = todoTool; }

    /** Legacy injection hook retained for callers; old receipt keys confer no authority. */
    @Deprecated
    public void setSandboxExecutor(com.miniagent.agent.sandbox.ContainerSandboxExecutor ignored) { }

    @Autowired(required = false)
    public void setManagedSandboxValidationVerifier(ManagedSandboxValidationVerifier verifier) {
        this.managedSandboxValidationVerifier = verifier;
    }

    @Autowired(required = false)
    public void setPlannerStateStore(PlannerStateStore store) { this.plannerStateStore = store; }

    @Autowired(required = false)
    public void setLocalFileEffectObserver(@Qualifier("localFileEffectObserver") EffectObserver observer) {
        this.localFileEffectObserver = observer;
    }

    /**
     * 一次审批的有效窗口（秒）。
     *
     * <p>审批窗口由管道单独管理，不占用 handler 的执行预算。
     * 工具计时器在审批及暂停检查点通过并拿到资源锁后才启动。</p>
     */
    public long askGrantTtlSeconds() {
        return Math.max(1L, askGrantTtlSeconds);
    }

    /** Bound planner actions use the same argument-aware deadline as ReAct calls. */
    public long timeoutSeconds(String name, String arguments) {
        return toolExecutionGuards.timeoutSeconds(name, arguments);
    }

    public ToolInvocation invoke(ToolRequest request) {
        if (request == null || request.name().isBlank()) {
            return ToolInvocation.policyDenied("", ToolResult.failure(
                    ToolErrorCode.EXECUTION_FAILED, "工具名为空", false));
        }
        RunScope run = request.scope();
        String sid = run.sessionId();
        String permissionSession = permissionAuthoritySession(run);
        String name = request.name();
        ToolRegistry.Registration registration = toolRegistry.capture(name);
        String args = request.arguments();
        int turn = request.turn();

        if (BROWSER_EVALUATE.equals(name) && !browserEvaluateEnabled) {
            recordNode(sid, turn, AgentStepNode.PERM_DENY,
                    "{\"tool\":\"" + name
                            + "\",\"reason\":\"browser_evaluate_disabled\"}",
                    RunStatus.FAILURE.name());
            return ToolInvocation.policyDenied(name, ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED,
                    "browser_evaluate 已被配置禁止",
                    false));
        }
        if (request.allowedTools() != null && !request.allowedTools().contains(name)) {
            recordNode(sid, turn, AgentStepNode.PERM_DENY,
                    "{\"tool\":\"" + name + "\",\"reason\":\"tool_surface\"}",
                    RunStatus.FAILURE.name());
            return ToolInvocation.policyDenied(name, ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED,
                    "工具不在本轮允许列表中: " + name,
                    false));
        }
        ExecutionControl.StopReason stop = executionControl.beforeTool(sid);
        if (stop != ExecutionControl.StopReason.NONE) {
            return ToolInvocation.controlStop(name, ToolResult.failure(
                    controlErrorCode(stop), controlMessage(stop), false), stop);
        }
        ExecutionTurnContext.Scope fence = run.execution();
        if (fence != null && !fence.isValid()) {
            return ToolInvocation.fenceRejected(name, ToolResult.failure(
                    ToolErrorCode.CONFLICT, fence.rejectionReason(), false));
        }
        if (request.probeDeny() != null) {
            return ToolInvocation.policyDenied(
                    name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, request.probeDeny(), false));
        }
        String proposalDeny = run.turnPolicy().denyToolInvocation(name, request.arguments());
        if (proposalDeny == null && registration != null)
            proposalDeny = run.turnPolicy().denyToolDescriptor(registration.descriptor());
        if (run.goalContinuation() != null && run.goalContinuation().unattended()
                && !com.miniagent.agent.core.GoalContinuationContext.allows(name)
                && !continuationRepairAllowed(run, name, args)) {
            return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    "无人值守续跑只允许读取和补充证据；该动作需要用户确认后继续: " + name, false));
        }
        if (proposalDeny != null) {
            recordNode(sid, turn, AgentStepNode.HOOK_DENY,
                    "{\"tool\":\"" + name + "\",\"reason\":\"planner_hard_gate\"}",
                    RunStatus.FAILURE.name());
            return ToolInvocation.gateDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, proposalDeny, false));
        }
        PermissionMode mode = run.permissionMode();
        boolean planOk = run.planApproved();
        if (mode == PermissionMode.PLAN && planOk && fence == null
                && !PermissionPolicy.isPlanSafe(name)) {
            recordNode(sid, turn, AgentStepNode.PERM_DENY,
                    "{\"tool\":\"" + name + "\",\"mode\":\"PLAN\",\"reason\":\"planner_binding_required\"}",
                    RunStatus.FAILURE.name());
            return ToolInvocation.policyDenied(name, ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED,
                    "PLAN 模式的写入工具必须由已批准的规划节点绑定执行: " + name, false));
        }
        if (mode == PermissionMode.PLAN && !planOk && !PermissionPolicy.isPlanSafe(name)) {
            recordNode(sid, turn, AgentStepNode.PERM_DENY,
                    "{\"tool\":\"" + name + "\",\"mode\":\"PLAN\"}",
                    RunStatus.FAILURE.name());
            return ToolInvocation.policyDenied(name, ToolResult.fromLegacy(
                    "{\"error\":\"Plan 模式未批准，禁止执行: " + name + "\"}"));
        }
        if (AskUserQuestionTool.TOOL_NAME.equals(name)) {
            String text = AskUserQuestionTool.displayText(args);
            emitUserQuestion(sid, AskUserQuestionTool.sseJson(args));
            recordNode(sid, turn, AgentStepNode.WAITING_FOR_HUMAN,
                    "{\"tool\":\"" + name + "\"}", RunStatus.SUCCESS.name());
            return ToolInvocation.userQuestion(
                    name,
                    ToolResult.fromLegacy(MessageConstants.AGENT_USER_QUESTION_TOOL_PENDING),
                    text);
        }
        boolean sub = run.subagent();
        // Resolve hook rewrites before authorization. The digest must cover
        // the arguments that will actually reach the registry, otherwise a
        // rewrite hook could turn an approved invocation into another one.
        ToolPreDecision pre = toolHookChain.before(
                new ToolHookContext(sid, name, args, turn, sub));
        if (pre != null && pre.deny()) {
            recordNode(sid, turn, AgentStepNode.HOOK_DENY,
                    "{\"tool\":\"" + name + "\"}", RunStatus.FAILURE.name());
            String msg = Optional.ofNullable(pre.denyMessage())
                    .orElse("{\"error\":\"工具被 Hook 拒绝\"}");
            return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, msg, false));
        }
        String effective = (pre != null && pre.argumentsJson() != null)
                ? pre.argumentsJson() : args;
        // The bound sandbox receipt and transcript describe the frozen
        // invocation. Reject hook rewrites so they cannot describe different
        // arguments from those dispatched to the sandbox.
        if ("bound".equals(request.runId()) && "sandbox_exec".equals(name)
                && !Objects.equals(args, effective)) {
            return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    "绑定的沙箱参数不允许被 Hook 改写", false));
        }
        if (run.goalContinuation() != null && run.goalContinuation().unattended()
                && !com.miniagent.agent.core.GoalContinuationContext.allows(name)
                && !continuationRepairAllowed(run, name, effective)) {
            return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    "工作区修复授权已失效，或改写后的目标超出原任务工作区", false));
        }
        String rewrittenDeny = run.turnPolicy().denyRewrittenToolInvocation(name, effective);
        if (rewrittenDeny != null) {
            return ToolInvocation.gateDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, rewrittenDeny, false));
        }
        SessionPermissionStore.SessionPerm authority = currentPermissionAuthority(run);
        if (hardPermissionDenied(run, authority, name)) {
            return permissionChanged(run, name, turn);
        }
        // Grants are exact invocation approvals. A grant for one command or
        // request must never become a standing approval for the tool name.
        boolean alwaysHuman = riskPolicy.requiresHuman(name);
        boolean standingGrant = !alwaysHuman && permissionSession != null && registration != null
                && permissionStore.isStandingAllowed(permissionSession, name, registration.identity(), run.owner());
        AskGrant storedGrant = !alwaysHuman && !standingGrant && permissionSession != null && registration != null
                ? permissionStore.findExecutableGrant(permissionSession, name, effective, registration.identity(), run.owner()).orElse(null) : null;
        boolean granted = storedGrant != null || standingGrant;
        SharedAskPersistence.DecisionSource decisionSource = storedGrant != null
                ? storedGrant.decisionSource() : SharedAskPersistence.DecisionSource.NONE;
        boolean grantAuditRecorded = false;

        // exec_command 的生效策略：会话覆盖 ?? 全局默认，再计入会话模式（ACCEPT_EDITS 相当于"别问我"）。
        ExecPolicy effectiveExec = currentExecPolicy(run, authority);

        // BLOCK 是硬闸门，必须排在 needsSessionGrant 之前：
        // needsSessionGrant 对 BLOCK 返回 false（禁止不该有"批准一下就放行"的路），
        // 所以如果不在这里拦，就变成了放行 —— 这是唯一一处必须前置的判定。
        if (PermissionPolicy.isExecBlocked(name, effectiveExec)) {
            recordNode(sid, turn, AgentStepNode.PERM_DENY,
                    "{\"tool\":\"" + name + "\",\"execPolicy\":\"block\"}",
                    RunStatus.FAILURE.name());
            return ToolInvocation.policyDenied(name, ToolResult.fromLegacy(
                    "{\"error\":\"exec_command 已被策略禁止（exec-policy=block）。"
                            + "本会话或全局把终端命令执行设为禁止，且该档位不受会话模式影响。"
                            + "要执行命令请先把策略切到 ask 或 allow。\"}"));
        }
        // 全自动（自动编辑 + 自动确认）：不产生任何授权入口。留一条 PERM_AUTO 轨迹 ——
        // 否则事后无法区分「这个工具本来就不需要授权」与「本来要授权、被全自动吞掉了」。
        boolean needsGrant = alwaysHuman || PermissionPolicy.needsSessionGrant(
                mode, name, effectiveExec, run.confirmPolicy())
                || PermissionPolicy.needsSessionGrant(authority.mode(), name,
                effectiveExec, authority.confirmPolicy());
        if (!needsGrant && !granted && PermissionPolicy.isFullAuto(mode, run.confirmPolicy())
                && PermissionPolicy.isAskDangerous(name)) {
            recordNode(sid, turn, AgentStepNode.PERM_AUTO,
                    permissionAuditJson(name, effective, "auto", ""),
                    RunStatus.SUCCESS.name());
        }
        if (needsGrant && !granted) {
            if (registration == null) return ToolInvocation.executed(name,
                    ToolResult.failure(ToolErrorCode.UNKNOWN_TOOL, "未知工具: " + name, false));
            AskGrant grant;
            if ("desktop_act".equals(name)) {
                long observationExpiry = desktopObservationExpiry(run, effective);
                if (observationExpiry <= System.currentTimeMillis()) return staleDesktopObservation(name);
                long ttl = TimeUnit.SECONDS.toMillis(askGrantTtlSeconds());
                long now = System.currentTimeMillis();
                long normalExpiry = now > Long.MAX_VALUE - ttl ? Long.MAX_VALUE : now + ttl;
                grant = permissionStore.issueAskGrantUntil(permissionSession, name, effective,
                        Math.min(normalExpiry, observationExpiry), registration.identity(), run.owner());
                if (grant == null) return staleDesktopObservation(name);
            } else {
                grant = permissionStore.issueAskGrant(permissionSession, name, effective,
                        TimeUnit.SECONDS.toMillis(askGrantTtlSeconds()), registration.identity(), run.owner());
            }
            boolean attached = request.waitForApproval() && grant != null
                    && permissionStore.attachAskResume(permissionSession, grant.token(), run.owner());
            emitPermissionAsk(permissionSession, name, effective, grant == null ? null : grant.token(),
                    grant == null ? 0L : grant.expiresAtEpochMillis());
            recordNode(sid, turn, AgentStepNode.WAITING_FOR_HUMAN,
                    permissionAuditJson(name, effective, "ask", "\"mode\":\"" + mode.wireName() + "\","),
                    RunStatus.SUCCESS.name());
            if (!attached) {
                String pending = String.format(
                        MessageConstants.AGENT_PERM_ASK_TOOL_PENDING, name, name);
                return ToolInvocation.permissionAsk(name, ToolResult.fromLegacy(pending));
            }
            try {
                executionControl.markHumanWaitpoint(sid, true);
                var waitStop = executionControl.checkpoint(sid);
                if (waitStop != ExecutionControl.StopReason.NONE) {
                    permissionStore.denyAskToken(permissionSession, grant.token(), name, run.owner());
                    recordNode(sid, turn, AgentStepNode.PERM_DENY,
                            permissionAuditJson(name, effective, "deny", "\"reason\":\"control_stop\","),
                            RunStatus.FAILURE.name());
                    return ToolInvocation.controlStop(name, ToolResult.failure(
                            controlErrorCode(waitStop), controlMessage(waitStop), false), waitStop);
                }
                var approval = permissionStore.awaitAskApproval(permissionSession, grant.token(),
                        Math.max(1L, grant.expiresAtEpochMillis() - System.currentTimeMillis()),
                        () -> executionControl.stopReason(sid) != ExecutionControl.StopReason.NONE, run.owner());
                if (approval.isEmpty()) {
                    waitStop = executionControl.stopReason(sid);
                    if (waitStop != ExecutionControl.StopReason.NONE) {
                        return ToolInvocation.controlStop(name, ToolResult.failure(
                                controlErrorCode(waitStop), controlMessage(waitStop), false), waitStop);
                    }
                    // 拒绝、超时、取消都会走到这里。必须留一条 PERM_DENY：
                    // 前端那句「用户未在有效期内批准」和真实原因（点了拒绝 / 超时）
                    // 在界面上长得一样，只有轨迹能区分。
                    recordNode(sid, turn, AgentStepNode.PERM_DENY,
                            permissionAuditJson(name, effective, "deny", "\"reason\":\"approval_not_granted\","),
                            RunStatus.FAILURE.name());
                    return ToolInvocation.permissionDenied(name, ToolResult.failure(
                            ToolErrorCode.PERMISSION_DENIED, "用户未批准本次工具调用（已拒绝或已超时）", false));
                }
                AskGrant approvedGrant = approval.get();
                decisionSource = approvedGrant.decisionSource();
                granted = approvedGrant.toolName().equals(name)
                        && approvedGrant.argumentsDigest().equals(
                        SessionPermissionStore.argumentDigest(name, effective))
                        && registration.identity().equals(approvedGrant.registrationIdentity());
                if (!granted) {
                    recordNode(sid, turn, AgentStepNode.PERM_DENY,
                            permissionAuditJson(name, effective, "deny", "\"reason\":\"argument_mismatch\","),
                            RunStatus.FAILURE.name());
                    return ToolInvocation.permissionDenied(name, ToolResult.failure(
                            ToolErrorCode.PERMISSION_DENIED, "批准与当前工具参数不匹配", false));
                }
                recordNode(sid, turn, AgentStepNode.PERM_GRANT,
                        permissionAuditJson(name, effective, "grant", "\"resumed\":true,"),
                        RunStatus.SUCCESS.name());
                grantAuditRecorded = true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                recordNode(sid, turn, AgentStepNode.PERM_DENY,
                        permissionAuditJson(name, effective, "deny", "\"reason\":\"interrupted\","),
                        RunStatus.FAILURE.name());
                return ToolInvocation.controlStop(name, ToolResult.failure(
                        ToolErrorCode.CANCELLED, "等待批准时任务已取消", false), ExecutionControl.StopReason.CANCELLED);
            } finally {
                executionControl.markHumanWaitpoint(sid, false);
            }
        }
        if (granted && needsGrant && !grantAuditRecorded) {
            recordNode(sid, turn, AgentStepNode.PERM_GRANT,
                    permissionAuditJson(name, effective, "grant", "\"source\":\"exact_prior_grant\","),
                    RunStatus.SUCCESS.name());
        }
        PermissionAdmission admission = new PermissionAdmission(authority, effectiveExec, granted, storedGrant,
                standingGrant, registration == null ? null : registration.identity(), decisionSource);
        ToolInvocation boundaryRejection = executionBoundary(run, name, effective, turn, admission, false);
        if (boundaryRejection != null) return boundaryRejection;
        ToolInvocation invocation = executeJournaled(
                run,
                sid,
                name,
                effective,
                turn,
                request.runId(),
                request.allowedTools(),
                request.actionBinding(),
                request.budget(),
                admission, registration);
        if (invocation.outcome() != ToolInvocation.Outcome.EXECUTED) return invocation;
        ToolResult raw = invocation.result();
        // A text-only post hook has no authority to turn a failed or unresolved
        // execution into success. Keep the exact structured and legacy terminal
        // result that was persisted to the journal.
        if (!raw.isSuccess()) return invocation;
        String processed = toolHookChain.after(
                new ToolHookContext(sid, name, effective, turn, sub), raw.legacyText());
        ToolResult result = Objects.equals(processed, raw.legacyText())
                ? raw : ToolResult.fromLegacy(processed);
        // 写类工具成功后登记待检查文件，由 AgentLoop 在下次问模型之前统一检查。
        // 不在这里当场编译：那会把每次编辑从毫秒级拖到秒级，而多轮编辑的中间状态
        // 本来就编译不过，检查了也是噪声。
        if (result.isSuccess() && diagnosticCollector != null) {
            Path changed = changedSourcePath(name, effective);
            if (changed != null) {
                diagnosticCollector.registerChanged(changed);
            }
        }
        return ToolInvocation.executed(name, result);
    }

    private long desktopObservationExpiry(RunScope run, String arguments) {
        if (desktopInteractionService == null) return 0L;
        try {
            JsonNode args = ARGS_JSON.readTree(arguments);
            String id = args == null ? "" : args.path("observationId").asText("");
            return desktopInteractionService.observationExpiresAt(run.owner().userId(), run.owner().tenantId(),
                    run.sessionId(), id).map(java.time.Instant::toEpochMilli).orElse(0L);
        } catch (Exception invalid) { return 0L; }
    }

    private static ToolInvocation staleDesktopObservation(String name) {
        return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.CONFLICT,
                "STALE_OBSERVATION: 桌面观察已过期、已撤销或不属于当前任务，请重新desktop_observe并为新动作重新申请授权。", false));
    }

    /** Recheck after every blocking boundary, including the resource lock wait. */
    private ToolInvocation executionBoundary(RunScope run, String name, String arguments, int turn,
                                             PermissionAdmission admission, boolean consume) {
        String sid = run.sessionId();
        String permissionSession = permissionAuthoritySession(run);
        ExecutionControl.StopReason stop = executionControl.checkpoint(sid);
        if (stop != ExecutionControl.StopReason.NONE) {
            return ToolInvocation.controlStop(name, ToolResult.failure(
                    controlErrorCode(stop), controlMessage(stop), false), stop);
        }
        ExecutionTurnContext.Scope fence = run.execution();
        if (fence != null && !fence.isValid()) {
            return ToolInvocation.fenceRejected(name, ToolResult.failure(
                    ToolErrorCode.CONFLICT, fence.rejectionReason(), false));
        }
        SessionPermissionStore.SessionPerm current = currentPermissionAuthority(run);
        ExecPolicy currentExec = currentExecPolicy(run, current);
        if (hardPermissionDenied(run, current, name)
                || PermissionPolicy.isExecBlocked(name, currentExec))
            return permissionChanged(run, name, turn);
        boolean currentNeedsGrant = PermissionPolicy.needsSessionGrant(
                current.mode(), name, currentExec, current.confirmPolicy());
        boolean originallyNeededGrant = PermissionPolicy.needsSessionGrant(
                admission.authority().mode(), name, admission.execPolicy(),
                admission.authority().confirmPolicy());
        boolean requiresGrant = riskPolicy.requiresHuman(name) || currentNeedsGrant
                || PermissionPolicy.needsSessionGrant(run.permissionMode(), name,
                currentExec, run.confirmPolicy());
        // A queued automatic call cannot inherit a newly introduced approval
        // requirement. A consumed approval is valid only under its admission
        // policy; in particular ALLOW -> ASK revokes the old execution permit.
        if ((currentNeedsGrant && !originallyNeededGrant)
                || (PermissionPolicy.EXEC_TOOL.equals(name)
                && currentExec == ExecPolicy.ASK && admission.execPolicy() == ExecPolicy.ALLOW)
                || (!admission.granted() && requiresGrant)
                || (riskPolicy.requiresHuman(name) && admission.granted()
                && admission.decisionSource() != SharedAskPersistence.DecisionSource.HUMAN)
                || (admission.standingGrant() && requiresGrant
                && !permissionStore.isStandingAllowed(permissionSession, name, admission.registrationIdentity(), run.owner()))
                // Stored exact/standing grants remain revocable while queued.
                // A consumed single-use approval is intentionally not looked up
                // here: it belongs only to this already resumed invocation.
                || (admission.storedGrant() != null
                && (riskPolicy.requiresHuman(name)
                || !(consume ? permissionStore.consumeExecutableGrant(permissionSession, admission.storedGrant(), run.owner())
                        : permissionStore.containsExecutableGrant(permissionSession, admission.storedGrant(), run.owner())))))
            return permissionChanged(run, name, turn);
        return null;
    }

    private record PermissionAdmission(SessionPermissionStore.SessionPerm authority,
                                       ExecPolicy execPolicy, boolean granted, AskGrant storedGrant,
                                       boolean standingGrant, com.miniagent.agent.tool.RegistrationIdentity registrationIdentity,
                                       SharedAskPersistence.DecisionSource decisionSource) { }

    private String permissionAuthoritySession(RunScope run) {
        if (!run.subagent()) return run.sessionId();
        if (StringUtils.isNotBlank(run.operationRootSession())) return run.operationRootSession();
        throw new IllegalStateException("SUBAGENT_ROOT_AUTHORITY_REQUIRED");
    }

    private SessionPermissionStore.SessionPerm currentPermissionAuthority(RunScope run) {
        // Derived scopes have no independent mode record. Their frozen limits
        // remain in force, while revocation belongs to the originating session.
        return permissionStore.get(permissionAuthoritySession(run), run.owner());
    }

    private ExecPolicy currentExecPolicy(RunScope run, SessionPermissionStore.SessionPerm authority) {
        if (execPolicyService.isBlockLocked()) return ExecPolicy.BLOCK;
        ExecPolicy root = authority.execPolicyOverride() == null
                ? execPolicyService.globalDefault() : authority.execPolicyOverride();
        // A derived scope has no independently persisted session record. Its frozen
        // mode still constrains admission while the root remains the authority.
        return PermissionPolicy.effectiveExecPolicy(run.permissionMode(), root);
    }

    private static boolean hardPermissionDenied(RunScope run,
                                                SessionPermissionStore.SessionPerm current,
                                                String name) {
        if (PermissionPolicy.isPlanSafe(name)) return false;
        if (run.permissionMode() == PermissionMode.READ_ONLY || current.mode() == PermissionMode.READ_ONLY)
            return true;
        return (run.permissionMode() == PermissionMode.PLAN
                && (!run.planApproved() || run.execution() == null))
                || (current.mode() == PermissionMode.PLAN
                && (!current.planApproved() || run.execution() == null));
    }

    private ToolInvocation permissionChanged(RunScope run, String name, int turn) {
        recordNode(run.sessionId(), turn, AgentStepNode.PERM_DENY,
                "{\"tool\":\"" + name + "\",\"reason\":\"policy_changed_before_execution\"}",
                RunStatus.FAILURE.name());
        return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                "当前权限不再允许本次工具调用；请按最新权限重新规划并申请授权。", false));
    }

    /**
     * 从工具参数里取「被改动的源文件」的绝对路径。
     *
     * <p>只有 {@code write_file} / {@code edit_file} 走这条路 —— 别的工具不产生需要语法检查的改动。
     * {@code exec_command} 也可能改了文件，但它改了什么无从得知，硬猜会引入错误归因。</p>
     *
     * <p>相对路径的解析必须和工具自身一致，否则诊断会对着一份不存在的路径跑：
     * {@code write_file} 落到 {@code effectiveWorkspaceRoot()}，{@code edit_file} 优先项目根。
     * 这里两个都试一遍，取真实存在的那个；都不存在就按工作区解析（后续会被
     * {@code Files.isRegularFile} 挡掉，不会误报）。</p>
     */
    private static Path changedSourcePath(String toolName, String args) {
        if (!"write_file".equals(toolName) && !"edit_file".equals(toolName)) {
            return null;
        }
        if (args == null || args.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ARGS_JSON.readTree(args);
            JsonNode pathNode = node == null ? null : node.get("path");
            if (pathNode == null || pathNode.isNull()) {
                return null;
            }
            String raw = pathNode.asText("").trim();
            if (raw.isEmpty()) {
                return null;
            }
            Path candidate = Path.of(raw);
            if (candidate.isAbsolute()) {
                return candidate.normalize();
            }
            Path fromWorkspace = BuiltinTools.effectiveWorkspaceRoot()
                    .resolve(raw).normalize();
            Path fromProject = Path.of(System.getProperty("user.dir"))
                    .resolve(raw).normalize();
            if (Files.isRegularFile(fromWorkspace)) {
                return fromWorkspace;
            }
            return Files.isRegularFile(fromProject) ? fromProject : fromWorkspace;
        } catch (Exception e) {
            // 参数解析失败不是错误：拿不到路径就只是没有诊断，工具本身已经执行成功了。
            log.debug("无法从参数中解析改动路径，跳过诊断登记: {}", e.getMessage());
            return null;
        }
    }

    private ToolInvocation executeJournaled(
            RunScope run, String sessionId, String name, String arguments,
            int turn, String runId, Set<String> allowedTools,
            ExecutionTurnContext.ActionBinding actionBinding, ToolInvocationBudget budget,
            PermissionAdmission admission, ToolRegistry.Registration registration) {
        // 必须吃参数：exec_command 的幂等性取决于命令行（只读命令可安全重试，
        // 写类命令重跑可能重复副作用）。按名字取到的永远是注册期那份保守契约。
        ToolDescriptor descriptor = registration == null ? toolExecutionGuards.descriptor(name, arguments)
                : toolExecutionGuards.descriptor(registration.descriptor(), arguments);
        if ("todo".equals(name) && (todoTool == null || !todoTool.ownsRegistration(registration))) {
            return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    "todo 注册代次未经受信校验，已拒绝执行", false));
        }
        ActionJournalKey key = journalKey(run, sessionId, name, arguments, turn, runId,
                actionBinding);
        if (!"sandbox_exec".equals(name)) {
            try { ManagedSandboxRecoveryMetadata.unknown(plannerStateStore, run, key.nodeId(), null); }
            catch (RuntimeException unavailable) {
                return ToolInvocation.executed(name, ToolResult.unknown("无法保存原沙箱调用与当前节点边界，已停止执行", null));
            }
        }
        String argumentsHash = sha256(arguments);
        ExecutionTurnContext.Scope effectScope = run.execution();
        String effectHash = descriptor.sideEffect() != ToolSideEffect.READ_ONLY
                ? effectArgumentsHash(name, arguments) : null;
        ActionJournalKey effectKey = effectHash == null ? null
                : effectKey(sessionId, effectScope, name, effectHash);
        int attempt;
        ActionJournal.GoalAdmission goalAdmission = null;
        try {
            if (effectKey != null) {
                Optional<ActionJournalEntry> pendingEffect = actionJournal.latest(effectKey);
                if (pendingEffect.isPresent() && (pendingEffect.get().status() == ActionExecutionStatus.RUNNING
                        || pendingEffect.get().status() == ActionExecutionStatus.UNKNOWN
                        || pendingEffect.get().status() == ActionExecutionStatus.TIMEOUT
                        || pendingEffect.get().status() == ActionExecutionStatus.CANCELLED)) {
                    return ToolInvocation.executed(name, ToolResult.unknown(
                            "相同副作用已有未确认记录，禁止变更调用编号后自动重试", null));
                }
            }
            if (effectKey != null) {
                ActionJournalKey oldEffect = legacyEffectKey(effectScope, name, arguments);
                if (oldEffect != null && !oldEffect.equals(effectKey)) {
                    Optional<ActionJournalEntry> previousFormat = actionJournal.latest(oldEffect);
                    if (previousFormat.isPresent() && (previousFormat.get().status() == ActionExecutionStatus.RUNNING
                            || previousFormat.get().status() == ActionExecutionStatus.UNKNOWN
                            || previousFormat.get().status() == ActionExecutionStatus.TIMEOUT
                            || previousFormat.get().status() == ActionExecutionStatus.CANCELLED)) {
                        return ToolInvocation.executed(name, ToolResult.unknown(
                                "A pre-upgrade side-effect record is unresolved; verify the real state before continuing", null));
                    }
                }
            }
            // Pre-upgrade DAG receipts have no execution identity. They cannot
            // prove a new task succeeded, but unresolved side effects must still
            // stop a resumed task until explicit human review revises its plan.
            ActionJournalKey legacy = legacyJournalKey(run, name, arguments, turn, actionBinding);
            if (legacy != null) {
                Optional<ActionJournalEntry> old = actionJournal.latest(legacy);
                if (old.isPresent() && (old.get().status() == ActionExecutionStatus.RUNNING
                        || old.get().status() == ActionExecutionStatus.UNKNOWN))
                    return ToolInvocation.executed(name,
                            ToolResult.unknown("旧动作仍有未确认执行记录，需人工核验后再继续", null));
                // The preceding format already included execution identity but
                // used the planner binding directly for the first model call.
                ExecutionTurnContext.ActionBinding original = run.execution().legacyBinding(actionBinding != null
                        ? actionBinding : run.execution().resolve(name + "@" + turn + "@" + sha256(arguments), name));
                ActionJournalKey oldOperation = journalKey(run, sessionId, name, arguments, turn, runId, original);
                if (!oldOperation.equals(key)) {
                    old = actionJournal.latest(oldOperation);
                    if (old.isPresent() && (old.get().status() == ActionExecutionStatus.RUNNING
                            || old.get().status() == ActionExecutionStatus.UNKNOWN))
                        return ToolInvocation.executed(name,
                                ToolResult.unknown("旧操作仍有未确认执行记录，需先核验实际状态", null));
                }
            }
            ActionJournal.Claim claim;
            if (run.goalContinuation() != null && run.goalContinuation().unattended()) {
                ActionJournal.GoalClaim goalClaim = run.goalContinuation().goalClaim();
                if (goalClaim == null || run.owner() == null || run.owner().userId() == null
                        || goalClaim.userId() != run.owner().userId()
                        || !goalClaim.tenantId().equals(run.owner().tenantId())
                        || !goalClaim.sessionId().equals(run.subagent() ? run.operationRootSession() : run.sessionId()))
                    throw new IllegalStateException("GOAL_ADMISSION_IDENTITY_MISMATCH");
                goalAdmission = actionJournal.claimForGoal(goalClaim, key, name, argumentsHash,
                        descriptor.idempotent(), effectKey, effectHash);
                claim = goalAdmission.operation();
            } else {
                claim = actionJournal.claim(key, name, argumentsHash, descriptor.idempotent());
            }
            ActionJournalEntry entry = claim.entry();
            if (!name.equals(entry.toolName()) || !argumentsHash.equals(entry.argumentsHash())) {
                return ToolInvocation.executed(name, ToolResult.failure(ToolErrorCode.CONFLICT,
                        "动作幂等键与原工具或参数不一致", false));
            }
            if (!claim.acquired()) {
                if (entry.status() == ActionExecutionStatus.UNKNOWN
                        || entry.status() == ActionExecutionStatus.RUNNING) {
                    return ToolInvocation.executed(name,
                            ToolResult.unknown("动作已有未确认执行记录，禁止自动重试", null));
                }
                if (entry.status() == ActionExecutionStatus.SUCCEEDED) {
                    // A receipt proves execution, not the original business
                    // result. Never feed an empty success into DAG acceptance.
                    return ToolInvocation.executed(name,
                            ToolResult.unknown("动作已确认执行过，本次已去重；原业务结果不可回放，请只读回验实际结果后再完成验收",
                                    "{\"success\":false,\"status\":\"unknown\",\"errorCode\":\"OUTCOME_UNKNOWN\","
                                            + "\"deduplicated\":true,\"requiresReadback\":true,"
                                            + "\"error\":\"动作已确认执行过，禁止重复执行；原业务结果不可回放，请先只读回验\"}"));
                }
                return ToolInvocation.executed(name, ToolResult.failure(ToolErrorCode.CONFLICT,
                        "动作已有记录且不满足安全重试条件: " + entry.status(), false));
            }
            if (entry.status() != ActionExecutionStatus.RUNNING || entry.attempt() < 1)
                throw new IllegalStateException("ACTION_JOURNAL_INVALID_PERMIT");
            attempt = entry.attempt();
        } catch (ActionJournal.GoalClaimRevokedException revoked) {
            return ToolInvocation.fenceRejected(name, ToolResult.failure(ToolErrorCode.CONFLICT,
                    "自主任务租约已撤销，本次动作未派发", false));
        } catch (Exception e) {
            log.error("Action Journal 预写失败，拒绝工具 {}: {}", name, e.getMessage());
            if (run.goalContinuation() != null && run.goalContinuation().unattended()) {
                return ToolInvocation.executed(name, ToolResult.unknown(
                        "无法确认自主任务的派发许可与历史状态，已停止自动执行", null));
            }
            return ToolInvocation.executed(name, ToolResult.failure(
                    ToolErrorCode.INTERNAL_ERROR, "无法持久化工具执行计划", false));
        }

        EffectPermit effect = null;
        if (effectKey != null) {
            try {
                ActionJournal.Claim permit = goalAdmission == null
                        ? actionJournal.claimEffect(effectKey, name, effectHash) : goalAdmission.effect();
                ActionJournalEntry receipt = permit.entry();
                if (!permit.acquired() || receipt.status() != ActionExecutionStatus.RUNNING
                        || receipt.attempt() < 1 || !name.equals(receipt.toolName())
                        || !effectHash.equals(receipt.argumentsHash())) {
                    ToolResult blocked = ToolResult.unknown(
                            "相同副作用已有未确认记录，变更工具调用编号也不能重放；请先核验实际状态", null);
                    journal(key, name, argumentsHash, ActionExecutionStatus.UNKNOWN, attempt,
                            blocked.errorCode(), blocked.message(), sha256(blocked.legacyText()));
                    return ToolInvocation.executed(name, blocked);
                }
                effect = new EffectPermit(effectKey, effectHash, receipt.attempt());
            } catch (Exception unavailable) {
                // This operation owns a receipt but has no effect permission. It
                // must be closed before returning, and must never reach a handler.
                ToolResult blocked = ToolResult.unknown("无法确认副作用执行许可，禁止自动重试", null);
                try {
                    journal(key, name, argumentsHash, ActionExecutionStatus.UNKNOWN, attempt,
                            blocked.errorCode(), blocked.message(), sha256(blocked.legacyText()));
                } catch (Exception persistenceFailure) {
                    log.error("工具 {} 副作用许可及操作收口失败，保留 RUNNING 记录", name);
                }
                return ToolInvocation.executed(name, blocked);
            }
        }

        ToolResult result;
        ToolResult journalResult;
        ToolInvocation invocation = null;
        boolean interrupted = false;
        boolean handlerStarted = false;
        boolean handlerStopped = false;
        ActionEffectEvidence completedEvidence = null;
        PreparedCompletion completedPreparation = null;
        boolean durablySucceeded = false;
        AtomicReference<ActionEffectEvidence> preparedEvidence = new AtomicReference<>();
        AtomicReference<PreparedCompletion> postCompletion = new AtomicReference<>();
        AtomicBoolean preparationCommitStarted = new AtomicBoolean();
        AtomicBoolean externalPreparationStarted = new AtomicBoolean();
        try {
            GuardedExecution execution = executeBounded(run, name, arguments, turn, allowedTools,
                    budget == null ? new ToolInvocationBudget(descriptor.timeoutSeconds()) : budget,
                    descriptor, registration, admission, key, attempt, effect, preparedEvidence, postCompletion,
                    goalAdmission, preparationCommitStarted, externalPreparationStarted);
            invocation = execution.invocation();
            result = invocation.result();
            journalResult = execution.journalResult();
            interrupted = execution.interrupted();
            handlerStarted = execution.handlerStarted();
            handlerStopped = execution.handlerExitedOrNeverStarted();
            if (handlerStarted && invocation.outcome() == ToolInvocation.Outcome.EXECUTED
                    && journalResult.status() != ToolStatus.TIMEOUT && journalResult.status() != ToolStatus.CANCELLED) {
                completedPreparation = postCompletion.get();
                completedEvidence = completedPreparation == null ? null : completedPreparation.evidence();
            }
        } catch (ToolLockTimeoutException e) {
            // 没轮到锁 = 工具根本没跑 = 零副作用。必须是可重试的失败，
            // 绝不能落进下面那个 EXECUTION_FAILED（更不能升级成 OUTCOME_UNKNOWN 中止整轮）。
            log.warn("  工具 {} 未拿到锁，退让: {}", name, e.getMessage());
            result = ToolResult.failure(ToolErrorCode.RESOURCE_BUSY, e.getMessage(), true);
            journalResult = result;
        } catch (Exception e) {
            result = ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                    "工具执行异常: " + Objects.requireNonNullElse(
                            e.getMessage(), e.getClass().getSimpleName()),
                    false);
            journalResult = result;
        }
        try {
            if ((preparedEvidence.get() != null || preparationCommitStarted.get()) && completedEvidence == null) {
                // Neither no-dispatch interruption nor an unpaired post failure has
                // an atomic evidence closure yet. Keep both receipts RUNNING rather
                // than committing inconsistent terminal snapshots or retry authority.
                ToolResult unknown = ToolResult.unknown(
                        "文件执行前观测已进入持久化边界，但本次执行未完成原子收口；需人工核验", null);
                return invocation == null ? ToolInvocation.executed(name, unknown)
                        : new ToolInvocation(invocation.outcome(), name, unknown, invocation.loopSignal());
            }
            if (externalPreparationStarted.get()) {
                ToolResult unknown = ToolResult.unknown(
                        "外部准备已进入派发边界但结果未能权威核验，禁止自动重试", null);
                invocation = invocation == null ? ToolInvocation.executed(name, unknown)
                        : new ToolInvocation(invocation.outcome(), name, unknown, invocation.loopSignal());
                // A file APPLIED observation proves only the artifact postcondition.
                // It cannot close navigation, input, or provider work performed while
                // preparing that artifact. Preserve the paired file evidence for audit,
                // but retain both durable receipts as UNKNOWN and never acknowledge.
                if (completedEvidence == null) return invocation;
                result = unknown;
                journalResult = unknown;
            }
            if (goalAdmission != null) {
                ActionExecutionStatus operationStatus = handlerStopped ? terminalStatus(journalResult) : ActionExecutionStatus.UNKNOWN;
                EffectOutcome effectOutcome = effect == null ? null : effectOutcome(run, name, arguments, journalResult, handlerStarted, key, attempt);
                ActionExecutionStatus effectStatus = effect == null ? null
                        : handlerStopped ? effectOutcome.status() : ActionExecutionStatus.UNKNOWN;
                // A Java handler returning does not prove a remote async effect
                // or child process stopped. Without an authoritative observation
                // or verified isolated sandbox receipt it remains quarantined.
                if (effect != null && handlerStarted && effectStatus == ActionExecutionStatus.SUCCEEDED
                        && completedEvidence == null
                        && !ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX.equals(effectOutcome.errorCode())) {
                    effectStatus = ActionExecutionStatus.UNKNOWN;
                }
                if (effectStatus == ActionExecutionStatus.UNKNOWN) operationStatus = ActionExecutionStatus.UNKNOWN;
                if (completedEvidence != null && effectStatus != ActionExecutionStatus.SUCCEEDED) {
                    operationStatus = ActionExecutionStatus.UNKNOWN;
                    effectStatus = ActionExecutionStatus.UNKNOWN;
                }
                ActionJournalEntry operationTerminal = new ActionJournalEntry(key, name, argumentsHash,
                        operationStatus, attempt, System.currentTimeMillis(), journalResult.errorCode().name(),
                        journalResult.message(), sha256(journalResult.legacyText()));
                ActionJournalEntry effectTerminal = effect == null ? null : new ActionJournalEntry(effect.key(), name,
                        effect.argumentsHash(), effectStatus, effect.attempt(), System.currentTimeMillis(),
                        effectOutcome.errorCode(), journalResult.message(), sha256(journalResult.legacyText()));
                actionJournal.finishGoal(goalAdmission, operationTerminal, effectTerminal, completedEvidence, handlerStopped);
                durablySucceeded = operationStatus == ActionExecutionStatus.SUCCEEDED
                        && effectStatus == ActionExecutionStatus.SUCCEEDED;
                if (operationStatus == ActionExecutionStatus.UNKNOWN || effectStatus == ActionExecutionStatus.UNKNOWN) {
                    result = ToolResult.unknown("自主任务操作结果未确认，已隔离等待核验", null);
                    invocation = ToolInvocation.executed(name, result);
                }
            } else if (completedEvidence != null && effect != null) {
                ActionExecutionStatus status = terminalStatus(journalResult);
                if (status != ActionExecutionStatus.SUCCEEDED) status = ActionExecutionStatus.UNKNOWN;
                ActionJournalEntry operationTerminal = new ActionJournalEntry(key, name, argumentsHash,
                        status, attempt, System.currentTimeMillis(), journalResult.errorCode().name(),
                        journalResult.message(), sha256(journalResult.legacyText()));
                ActionJournalEntry effectTerminal = new ActionJournalEntry(effect.key(), name, effect.argumentsHash(),
                        status, effect.attempt(), System.currentTimeMillis(), journalResult.errorCode().name(),
                        journalResult.message(), sha256(journalResult.legacyText()));
                actionJournal.appendWithEffectEvidence(operationTerminal, effectTerminal, completedEvidence);
                durablySucceeded = status == ActionExecutionStatus.SUCCEEDED;
            } else {
                journal(key, name, argumentsHash, terminalStatus(journalResult), attempt,
                        journalResult.errorCode(), journalResult.message(), sha256(journalResult.legacyText()));
            // Never release the stable effect quarantine until its operation
            // outcome committed. A failure in either write leaves it blocking.
            if (effect != null) {
                EffectOutcome outcome = effectOutcome(run, name, arguments, journalResult, handlerStarted, key, attempt);
                actionJournal.append(new ActionJournalEntry(effect.key(), name, effect.argumentsHash(),
                        outcome.status(), effect.attempt(), System.currentTimeMillis(), outcome.errorCode(),
                        journalResult.message(), sha256(journalResult.legacyText())));
            }
            }
        } catch (Exception e) {
            log.error("工具 {} 已执行但无法写入终态 Journal: {}", name, e.getMessage());
            // A new sandbox attempt with an unpersisted terminal result must
            // invalidate any earlier success proof. Otherwise final delivery
            // could accept the stale receipt after this attempt is UNKNOWN.
            invalidateSandboxValidation(run, name);
            markSandboxUnknown(run, name, key, attempt, effect);
            return ToolInvocation.executed(name,
                    ToolResult.unknown("工具可能已执行，但终态无法持久化；禁止自动重试", null));
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (durablySucceeded && handlerStopped && journalResult.isSuccess()
                && completedPreparation != null && completedPreparation.completion() != null
                && completedEvidence.authority() == EffectObserver.Authority.AUTHORITATIVE
                && completedEvidence.outcome() == EffectObserver.Outcome.APPLIED) {
            // Publish bookkeeping completion only after the paired durable terminal
            // committed. A late worker never owns this acknowledgment path.
            try (var ignored = run.bind()) {
                toolRegistry.acknowledgePreparedCompletion(completedPreparation.completion());
            } catch (RuntimeException cleanupFailure) {
                // The durable success already exists. Preserve the local history
                // and fence; do not rewrite that journal as an uncommitted failure.
                log.error("工具 {} 终态已持久化但本地结清失败，保留隔离状态", name);
                return ToolInvocation.executed(name, ToolResult.unknown(
                        "文件结果已持久核验，但本地结清未完成；需人工核验，禁止自动重试", null));
            }
        }
        if (invocation == null) {
            // No terminal invocation means the handler boundary itself failed. A prior
            // sandbox proof must not survive an unconfirmed new attempt.
            invalidateSandboxValidation(run, name);
        } else {
            recordSandboxValidation(run, name, arguments, result, invocation);
        }
        if (result != null && result.status() == ToolStatus.UNKNOWN) markSandboxUnknown(run, name, key, attempt, effect);
        return invocation != null && invocation.outcome() != ToolInvocation.Outcome.EXECUTED
                ? invocation : ToolInvocation.executed(name, result);
    }

    private void markSandboxUnknown(RunScope run, String name, ActionJournalKey operation, int attempt, EffectPermit effect) {
        if (!"sandbox_exec".equals(name) || effect == null || plannerStateStore == null || run == null
                || run.execution() == null || !run.execution().bindsNode(operation.nodeId())) return;
        try (var ignored = run.bind()) {
            var correlation = actionJournal.sandboxOperation(effect.key(), effect.attempt()).orElse(null);
            if (correlation != null && correlation.operationReceiptId().equals(SandboxOperationCorrelation.receiptId(operation))
                    && correlation.operationAttempt() == attempt)
                ManagedSandboxRecoveryMetadata.unknown(plannerStateStore, run, operation.nodeId(), correlation.operationReceiptId());
        } catch (RuntimeException unavailable) {
            log.warn("SANDBOX_UNKNOWN_RECOVERY_SELECTOR_NOT_COMMITTED");
        }
    }

    private void invalidateSandboxValidation(RunScope run, String name) {
        if (taskTodoStore == null || run == null || !"sandbox_exec".equals(name)
                || run.sessionId() == null || run.sessionId().isBlank()) return;
        try (var ignored = run.bind()) {
            taskTodoStore.recordCodeValidationFailure(run.sessionId());
        } catch (RuntimeException invalidationFailure) {
            log.warn("sandbox validation proof could not be invalidated: {}",
                    invalidationFailure.getClass().getSimpleName());
        }
    }

    /** Original completion only: journal dedup/denial paths return before this method. */
    private void recordSandboxValidation(RunScope run, String name, String arguments,
                                         ToolResult result, ToolInvocation invocation) {
        if (taskTodoStore == null || !"sandbox_exec".equals(name)
                || invocation == null || invocation.outcome() != ToolInvocation.Outcome.EXECUTED) return;
        try (var ignored = run.bind()) {
            JsonNode args = ARGS_JSON.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(arguments);
            String command = args != null && args.path("command").isTextual() ? args.path("command").textValue() : "";
            ToolResult trusted = result;
            if (executionControl.stopReason(run.sessionId()) != ExecutionControl.StopReason.NONE
                    || (run.execution() != null && !run.execution().isValid())) {
                trusted = ToolResult.failure(ToolErrorCode.CONFLICT, "sandbox validation execution is no longer current", false);
            }
            taskTodoStore.recordTrustedSandboxCodeValidation(run, command, trusted);
        } catch (Exception invalid) {
            // The code gate stays closed if context, parsing or execution ownership cannot be confirmed.
            log.warn("sandbox code validation could not be recorded: {}", invalid.getClass().getSimpleName());
            try (var ignored = run.bind()) {
                taskTodoStore.recordCodeValidationFailure(run.sessionId());
            }
        }
    }

    /** Publish the matching evidence and local bookkeeping token as one worker result. */
    private record PreparedCompletion(ActionEffectEvidence evidence, ToolRegistry.CompletionHandle completion) { }

    private record GuardedExecution(ToolInvocation invocation, ToolResult journalResult,
                                    boolean interrupted, boolean handlerStarted, boolean handlerExitedOrNeverStarted) {
        private GuardedExecution(ToolInvocation invocation, ToolResult journalResult, boolean interrupted) {
            this(invocation, journalResult, interrupted, false, true);
        }
    }

    private record EffectPermit(ActionJournalKey key, String argumentsHash, int attempt) { }

    private record EffectOutcome(ActionExecutionStatus status, String errorCode) { }

    /** Sort every JSON object, retaining array order and the exact tool arguments. */
    static String effectArgumentsHash(String toolName, String arguments) {
        try {
            JsonNode root = ARGS_JSON.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(arguments);
            if (("exec_command".equals(toolName) || "sandbox_exec".equals(toolName))
                    && root != null && root.path("command").isTextual()) {
                return sha256(ARGS_JSON.writeValueAsString(java.util.Map.of(
                        "command", root.path("command").textValue())));
            }
            Object value = ARGS_JSON.readerFor(Object.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(arguments);
            return sha256(ARGS_JSON.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(value));
        } catch (Exception invalidJson) {
            return sha256(arguments);
        }
    }

    static ActionJournalKey effectKey(String sessionId, ExecutionTurnContext.Scope scope,
                                      String toolName, String effectHash) {
        String logicalScope = scope == null ? "session-v2"
                : StringUtils.isNotBlank(scope.executionId())
                    ? "execution-v2-" + sha256(scope.executionId())
                    : "binding-v2-" + sha256(scope.effectNamespace());
        return new ActionJournalKey(sessionId, logicalScope, "effect-v2-" + toolName,
                sha256(toolName + "\n" + effectHash));
    }

    private static ActionJournalKey legacyEffectKey(ExecutionTurnContext.Scope scope,
                                                     String toolName, String arguments) {
        if (scope == null) return null;
        String oldHash = legacyEffectArgumentsHash(arguments);
        return new ActionJournalKey(scope.sessionId(), sha256(scope.executionId()) + ":" + scope.planVersion(),
                "effect-" + scope.effectNamespace(), sha256(toolName + "\n" + oldHash));
    }

    private static String legacyEffectArgumentsHash(String arguments) {
        try {
            Object value = ARGS_JSON.readerFor(Object.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(arguments);
            return sha256(ARGS_JSON.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(value));
        } catch (Exception invalidJson) {
            return sha256(arguments);
        }
    }

    static ActionExecutionStatus effectTerminalStatus(String toolName, ToolStatus status,
                                                       boolean handlerStarted, boolean recoverableSandboxFailure) {
        if (status == null || status == ToolStatus.UNKNOWN) return ActionExecutionStatus.UNKNOWN;
        if (status == ToolStatus.CANCELLED) {
            // A user/worker cancellation is a stop signal, never planner recovery evidence.
            // If the handler started, its side effect may still need reconciliation.
            return handlerStarted ? ActionExecutionStatus.UNKNOWN : ActionExecutionStatus.FAILED;
        }
        if (status == ToolStatus.TIMEOUT || status == ToolStatus.FAILED) {
            if (!handlerStarted) return ActionExecutionStatus.FAILED;
            if ("sandbox_exec".equals(toolName) && recoverableSandboxFailure) return ActionExecutionStatus.FAILED;
            return ActionExecutionStatus.UNKNOWN;
        }
        return switch (status) {
            case SUCCESS -> ActionExecutionStatus.SUCCEEDED;
            case FAILED -> ActionExecutionStatus.FAILED;
            case AWAITING_USER -> throw new IllegalStateException("unexecuted action cannot be journaled as terminal");
            case TIMEOUT, CANCELLED, UNKNOWN -> ActionExecutionStatus.UNKNOWN;
        };
    }

    private EffectOutcome effectOutcome(RunScope run, String toolName, String arguments,
                                        ToolResult result, boolean handlerStarted,
                                        ActionJournalKey operationKey, int operationAttempt) {
        ToolStatus status = result == null ? ToolStatus.UNKNOWN : result.status();
        boolean recoverableSandboxFailure = false;
        if ("sandbox_exec".equals(toolName) && result != null && run != null && run.execution() != null) {
            try (var ignored = run.bind()) {
                boolean exactOwner = run.owner() != null
                        && Objects.equals(run.owner().tenantId(), OwnerContext.currentTenantId())
                        && run.owner().userId() != null && run.owner().userId() > 0
                        && Objects.equals(run.owner().userId(), OwnerContext.currentUserId())
                        && Objects.equals(run.sessionId(), com.miniagent.agent.tool.WorkspaceContext.getSessionOverride())
                        && run.execution().isValid() && managedSandboxValidationVerifier != null;
                UUID expectedAction = SandboxValidationContext.actionId(operationKey.sessionId(), operationKey.planVersion(),
                        operationKey.nodeId(), operationKey.idempotencyKey(), operationAttempt);
                if (exactOwner && status == ToolStatus.SUCCESS && result.sandboxCompletion() != null) {
                    var completion = result.sandboxCompletion();
                    recoverableSandboxFailure = identityMatchesRun(completion.request().identity(), run)
                            && expectedAction.equals(completion.request().identity().idempotencyKey())
                            && managedSandboxValidationVerifier.verify(completion, commandArgument(arguments));
                } else if (exactOwner && status == ToolStatus.FAILED && result.sandboxFailure() != null) {
                    var failure = result.sandboxFailure();
                    recoverableSandboxFailure = identityMatchesRun(failure.request().identity(), run)
                            && expectedAction.equals(failure.request().identity().idempotencyKey())
                            && managedSandboxValidationVerifier.verify(failure, commandArgument(arguments));
                }
            } catch (RuntimeException unavailable) { recoverableSandboxFailure = false; }
        }
        ActionExecutionStatus terminal = effectTerminalStatus(toolName, status, handlerStarted, recoverableSandboxFailure);
        String errorCode = result == null ? "OUTCOME_UNKNOWN" : result.errorCode().name();
        if (terminal == ActionExecutionStatus.FAILED && !handlerStarted
                && (status == ToolStatus.FAILED || status == ToolStatus.TIMEOUT || status == ToolStatus.CANCELLED)) {
            errorCode = ActionJournal.EFFECT_RETRY_NO_DISPATCH;
        } else if (terminal == ActionExecutionStatus.FAILED && recoverableSandboxFailure) {
            errorCode = ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX;
        } else if (terminal == ActionExecutionStatus.SUCCEEDED && recoverableSandboxFailure
                && "sandbox_exec".equals(toolName)) {
            errorCode = ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX;
        }
        return new EffectOutcome(terminal, errorCode);
    }

    private static boolean identityMatchesRun(com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity identity,
                                               RunScope run) {
        if (identity == null || run == null || run.owner() == null || run.owner().userId() == null
                || run.execution() == null) return false;
        UUID expectedExecution;
        try { expectedExecution = SandboxValidationContext.executionId(run.owner().tenantId(), run.owner().userId(),
                run.sessionId(), run.execution().executionId()); }
        catch (RuntimeException invalid) { return false; }
        return identity.executionId().equals(expectedExecution)
                && identity.ownerId().equals(run.owner().userId().toString())
                && identity.tenantId().equals(run.owner().tenantId())
                && identity.sessionId().equals(run.sessionId());
    }

    private static SandboxInvocationContext.Scope bindSandboxInvocation(RunScope run, String toolName,
                                                                        ActionJournalKey operation, int operationAttempt) {
        if (!"sandbox_exec".equals(toolName)) return SandboxInvocationContext.bind(null);
        if (run == null || run.owner() == null || run.owner().userId() == null || run.owner().userId() <= 0
                || run.sessionId() == null || run.sessionId().isBlank() || run.execution() == null
                || operation == null || operationAttempt < 1 || !run.execution().isValid())
            return SandboxInvocationContext.bind(null);
        UUID executionId;
        UUID actionId;
        try {
            executionId = SandboxValidationContext.executionId(run.owner().tenantId(), run.owner().userId(),
                    run.sessionId(), run.execution().executionId());
            actionId = SandboxValidationContext.actionId(operation.sessionId(), operation.planVersion(),
                    operation.nodeId(), operation.idempotencyKey(), operationAttempt);
        } catch (RuntimeException invalid) { return SandboxInvocationContext.bind(null); }
        SandboxInvocationContext.Scope invocation = SandboxInvocationContext.bind(
                new SandboxInvocationContext.Invocation(executionId, actionId));
        SandboxValidationContext.Scope validation = SandboxValidationContext.bind(executionId);
        return () -> { try { validation.close(); } finally { invocation.close(); } };
    }

    private static String commandArgument(String arguments) {
        try {
            JsonNode root = ARGS_JSON.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(arguments);
            return root != null && root.path("command").isTextual() ? root.path("command").textValue() : "";
        } catch (Exception invalid) { return ""; }
    }

    /**
     * Keep locks on the actual handler thread until it really exits. Interrupting
     * an uncooperative handler must still let the caller persist a terminal state;
     * a late handler result is deliberately unable to write to the journal.
     */
    private GuardedExecution executeBounded(RunScope run, String name, String arguments,
                                            int turn, Set<String> allowedTools,
                                            ToolInvocationBudget budget,
                                            ToolDescriptor descriptor, ToolRegistry.Registration registration, PermissionAdmission admission,
                                            ActionJournalKey operationKey, int operationAttempt, EffectPermit effect,
                                            AtomicReference<ActionEffectEvidence> preparedEvidence,
                                            AtomicReference<PreparedCompletion> postCompletion,
                                            ActionJournal.GoalAdmission goalAdmission,
                                            AtomicBoolean preparationCommitStarted,
                                            AtomicBoolean externalPreparationStarted) throws Exception {
        Object gate = new Object();
        AtomicBoolean abandoned = new AtomicBoolean();
        AtomicBoolean handlerStarted = new AtomicBoolean();
        FutureTask<ToolInvocation> future = new FutureTask<>(() -> {
            try (var ignored = run.bind(); var tools = ToolCallContext.bind(allowedTools);
                 var todoProof = todoSubmissionScope(run, name, arguments, registration, goalAdmission);
                 var sandboxInvocation = bindSandboxInvocation(run, name, operationKey, operationAttempt);
                 var sandboxDispatch = SandboxDispatchContext.bind("sandbox_exec".equals(name) ? request -> {
                     if (effect == null) throw new IllegalStateException("SANDBOX_EFFECT_PERMIT_REQUIRED");
                     synchronized (gate) {
                         if (preDispatchStop(run, name, budget, descriptor, abandoned) != null)
                             throw new IllegalStateException("SANDBOX_CORRELATION_STOPPED_BEFORE_COMMIT");
                     }
                     var correlation = SandboxOperationCorrelation.create(operationKey, operationAttempt, sha256(arguments),
                             effect.key(), effect.attempt(), effect.argumentsHash(), request, commandArgument(arguments));
                     actionJournal.bindSandboxOperation(correlation);
                     ManagedSandboxRecoveryMetadata.register(plannerStateStore, run, operationKey.nodeId(),
                             arguments, commandArgument(arguments), correlation);
                     synchronized (gate) {
                         if (preDispatchStop(run, name, budget, descriptor, abandoned) != null)
                             throw new IllegalStateException("SANDBOX_CORRELATION_STOPPED_AFTER_COMMIT");
                     }
                 } : null)) {
                return toolExecutionGuards.executeGuarded(descriptor, arguments, run.sessionId(), null, () -> {
                    ToolInvocation rejection = executionBoundary(run, name, arguments, turn, admission, true);
                    if (rejection != null) return rejection;
                    if (run.goalContinuation() != null && run.goalContinuation().unattended()
                            && !com.miniagent.agent.core.GoalContinuationContext.allows(name)
                            && !continuationRepairAllowed(run, name, arguments)) {
                        return ToolInvocation.policyDenied(name, ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                                "实际派发前工作区修复授权已被撤销、到期或目标不再有效", false));
                    }
                    synchronized (gate) {
                        if (abandoned.get()) return ToolInvocation.controlStop(name,
                                ToolResult.failure(ToolErrorCode.CANCELLED, "工具调用已停止", false),
                                ExecutionControl.StopReason.CANCELLED);
                        // Approval, pauses and resource-lock waits have their own bounds.
                        // Rendering, observation and pre-commit share the handler budget.
                        budget.start();
                    }
                    try (var deadlineScope = com.miniagent.agent.tool.ToolExecutionDeadline.bind(budget.deadline())) {
                        ToolRegistry.PreparedHandle prepared = null;
                        if (registration != null && toolRegistry.hasPreparedEffect(registration)) {
                            if (fileVerificationRequired) {
                                return ToolInvocation.policyDenied(name, ToolResult.failure(
                                        ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                                        "严格文件安全模式缺少受支持的句柄相对写入后端，已在派发前拒绝", false));
                            }
                            if (effect == null || localFileEffectObserver == null) {
                                return ToolInvocation.policyDenied(name, ToolResult.failure(
                                        ToolErrorCode.DEPENDENCY_UNAVAILABLE, "文件观测器或副作用回执不可用", false));
                            }
                            try {
                                String ownerId = LocalFileEffectObserver.currentOwnerIdentity();
                                EffectContract.AuthorizedWorkspace workspace = EffectContract.AuthorizedWorkspace.pin(
                                        ownerId, BuiltinTools.effectiveWorkspaceRoot());
                                String scopeDigest = sha256(run.owner().tenantId() + "\n" + run.owner().userId() + "\n"
                                        + run.sessionId() + "\n" + run.taskId() + "\n"
                                        + Objects.requireNonNullElse(run.executionRunToken(), "") + "\n"
                                        + workspace.rootIdentity());
                                EffectExecutionContext context = new EffectExecutionContext(fileVerificationRequired,
                                        workspace, localFileEffectObserver, scopeDigest, (contract, before) -> {
                                    ActionEffectEvidence pre = new ActionEffectEvidence(operationKey, operationAttempt,
                                            effect.key(), effect.attempt(), scopeDigest, contract.intentDigest(),
                                            contract.observationNonce(), localFileEffectObserver.observerId(),
                                            before.observed() ? EffectObserver.Authority.AUTHORITATIVE
                                                    : EffectObserver.Authority.NON_AUTHORITATIVE,
                                            before, null, EffectObserver.Outcome.INDETERMINATE, "PREPARED",
                                            fileVerificationRequired, false);
                                    synchronized (gate) {
                                        synchronized (budget) {
                                            if (preDispatchStop(run, name, budget, descriptor, abandoned) != null)
                                                throw new IllegalStateException("FILE_PREPARATION_STOPPED_BEFORE_COMMIT");
                                            // A failed/late commit can still have persisted a target claim.
                                            // Fence it before entering storage, even if storage never returns.
                                            preparationCommitStarted.set(true);
                                        }
                                    }
                                    actionJournal.recordEffectPre(pre);
                                    preparedEvidence.set(pre);
                                }, () -> {
                                    synchronized (gate) {
                                        synchronized (budget) {
                                            ToolInvocation stopped = preDispatchStop(run, name, budget, descriptor, abandoned);
                                            if (stopped != null)
                                                throw new IllegalStateException("EXTERNAL_PREPARATION_STOPPED_BEFORE_DISPATCH");
                                            if (!externalPreparationStarted.compareAndSet(false, true))
                                                throw new IllegalStateException("EXTERNAL_PREPARATION_ALREADY_STARTED");
                                        }
                                    }
                                });
                                prepared = toolRegistry.prepareEffect(registration, arguments, context);
                                if (prepared == null) throw new IllegalStateException("prepared effect adapter disappeared");
                                synchronized (gate) {
                                    ToolInvocation stopped = preDispatchStop(run, name, budget, descriptor, abandoned);
                                    if (stopped != null) {
                                        toolRegistry.discardPrepared(prepared);
                                        return stopped;
                                    }
                                }
                                if (prepared.rejected()) {
                                    ToolResult rejectionResult = prepared.rejectedBeforeDispatch();
                                    toolRegistry.discardPrepared(prepared);
                                    return ToolInvocation.executed(name, rejectionResult);
                                }
                                toolRegistry.commitPrepared(prepared);
                            } catch (Exception invalid) {
                                if (prepared != null && !prepared.rejected()) toolRegistry.discardPrepared(prepared);
                                synchronized (gate) {
                                    ToolInvocation stopped = preDispatchStop(run, name, budget, descriptor, abandoned);
                                    if (stopped != null) return stopped;
                                }
                                return ToolInvocation.executed(name, ToolResult.failure(
                                        ToolErrorCode.DEPENDENCY_UNAVAILABLE, "无法持久化文件执行前观测，已拒绝写入", false));
                            }
                        }
                        final ToolRegistry.PreparedHandle ready = prepared;
                        synchronized (gate) {
                            synchronized (budget) {
                                ToolInvocation stopped = preDispatchStop(run, name, budget, descriptor, abandoned);
                                if (stopped != null) {
                                    if (ready != null) toolRegistry.discardPrepared(ready);
                                    return stopped;
                                }
                                handlerStarted.set(true);
                            }
                        }
                        if (ready != null) {
                            PreparedToolExecution execution;
                            execution = toolRegistry.executePrepared(ready);
                            ActionEffectEvidence pre = preparedEvidence.get();
                            EffectObserver.EffectObservation observation = execution.observation();
                            EffectObserver.Outcome verifiedOutcome = observation.authority() == EffectObserver.Authority.AUTHORITATIVE
                                    ? observation.outcome() : EffectObserver.Outcome.INDETERMINATE;
                            ActionEffectEvidence post = new ActionEffectEvidence(pre.operationKey(), pre.operationAttempt(),
                                    pre.effectKey(), pre.effectAttempt(), pre.scopeDigest(), pre.intentDigest(),
                                    pre.observationNonce(), pre.observerId(), observation.authority(),
                                    pre.before(), execution.after(), verifiedOutcome, observation.reasonCode(),
                                    pre.required(), true);
                            synchronized (gate) {
                                if (!abandoned.get()) postCompletion.set(new PreparedCompletion(post, execution.completionHandle()));
                            }
                            ToolResult delivered = execution.result();
                            if (observation.authority() != EffectObserver.Authority.AUTHORITATIVE
                                    || observation.outcome() != EffectObserver.Outcome.APPLIED) {
                                delivered = ToolResult.unknown("文件已派发但后置状态未能权威核验，禁止自动重试", null);
                            } else if (!delivered.isSuccess()) {
                                delivered = ToolResult.unknown("文件动作已进入派发边界，结果需人工核验", null);
                            }
                            return ToolInvocation.executed(name, delivered);
                        }
                        return ToolInvocation.executed(name, registration == null
                                ? ToolResult.failure(ToolErrorCode.UNKNOWN_TOOL, "未知工具: " + name, false)
                                : toolRegistry.executeResult(registration, arguments));
                    } finally {
                        budget.finish();
                    }
                });
            }
        });
        Thread worker = Thread.ofVirtual().name("tool-handler-" + name).start(future);
        try {
            while (true) {
                ExecutionControl.StopReason stop = executionControl.stopReason(run.sessionId());
                if (stop != ExecutionControl.StopReason.NONE) {
                    return abandonExecution(name, descriptor, gate, abandoned, handlerStarted, externalPreparationStarted, worker,
                            ToolInvocation.controlStop(name, ToolResult.failure(
                                    controlErrorCode(stop), controlMessage(stop), false), stop), false);
                }
                if (budget.expired()) {
                    // Give cooperative handlers a short opportunity to release resources.
                    // The outer AgentLoop grants a larger persistence grace period.
                    try {
                        return expiredExecution(name, descriptor, budget,
                                future.get(100L, TimeUnit.MILLISECONDS), handlerStarted.get(), externalPreparationStarted.get());
                    } catch (TimeoutException stillRunning) {
                        return abandonExecution(name, descriptor, gate, abandoned, handlerStarted, externalPreparationStarted, worker,
                                ToolInvocation.executed(name, budget.timeoutResult(descriptor, handlerStarted.get())), false);
                    }
                }
                try {
                    ToolInvocation invocation = future.get(50L, TimeUnit.MILLISECONDS);
                    if (budget.expired()) {
                        return expiredExecution(name, descriptor, budget, invocation, handlerStarted.get(), externalPreparationStarted.get());
                    }
                    return new GuardedExecution(invocation, invocation.result(), false, handlerStarted.get(), true);
                } catch (TimeoutException waiting) {
                    // Observe stop/deadline without entering a pause checkpoint while a
                    // handler is running. The handler reaches its next safe boundary itself.
                }
            }
        } catch (InterruptedException e) {
            return abandonExecution(name, descriptor, gate, abandoned, handlerStarted, externalPreparationStarted, worker,
                    ToolInvocation.controlStop(name,
                            ToolResult.failure(ToolErrorCode.CANCELLED, "工具执行被取消", false),
                            ExecutionControl.StopReason.CANCELLED), true);
        } catch (ExecutionException e) {
            if (budget.expired()) {
                ToolResult timedOut = externalPreparationStarted.get()
                        ? ToolResult.unknown("外部准备已进入派发边界但结果未能权威核验，禁止自动重试", null)
                        : budget.timeoutResult(descriptor, handlerStarted.get());
                return new GuardedExecution(ToolInvocation.executed(name, timedOut), timedOut, false,
                        handlerStarted.get(), true);
            }
            if ((handlerStarted.get() || externalPreparationStarted.get()) && descriptor.sideEffect() != ToolSideEffect.READ_ONLY) {
                ToolResult unknown = ToolResult.unknown("工具已开始执行但处理或后置观测异常，结果需人工核验", null);
                return new GuardedExecution(ToolInvocation.executed(name, unknown), unknown, false, true, true);
            }
            Throwable cause = e.getCause();
            if (cause instanceof ToolLockTimeoutException lockTimeout) {
                ToolResult busy = ToolResult.failure(ToolErrorCode.RESOURCE_BUSY, lockTimeout.getMessage(), true);
                return new GuardedExecution(ToolInvocation.executed(name, busy), busy, false, false, true);
            }
            ToolResult failed = ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                    "工具执行异常: " + (cause == null ? "unknown" : cause.getClass().getSimpleName()), false);
            return new GuardedExecution(ToolInvocation.executed(name, failed), failed, false, handlerStarted.get(), true);
        } catch (RuntimeException e) {
            return abandonExecution(name, descriptor, gate, abandoned, handlerStarted, externalPreparationStarted, worker,
                    ToolInvocation.executed(name, ToolResult.failure(ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                            "无法确认执行控制状态: " + Objects.requireNonNullElse(e.getMessage(), "unknown"), false)), false);
        }
    }

    /** Called under the abandonment gate before any durable preparation or target dispatch. */
    private ToolInvocation preDispatchStop(RunScope run, String name, ToolInvocationBudget budget,
                                          ToolDescriptor descriptor, AtomicBoolean abandoned) {
        if (budget.expired()) return ToolInvocation.executed(name, budget.timeoutResult(descriptor, false));
        ExecutionControl.StopReason stop = executionControl.stopReason(run.sessionId());
        if (stop != ExecutionControl.StopReason.NONE) return ToolInvocation.controlStop(name,
                ToolResult.failure(controlErrorCode(stop), controlMessage(stop), false), stop);
        if (abandoned.get() || Thread.currentThread().isInterrupted()) return ToolInvocation.controlStop(name,
                ToolResult.failure(ToolErrorCode.CANCELLED, "工具调用已停止", false),
                ExecutionControl.StopReason.CANCELLED);
        return null;
    }

    private TodoSubmissionContext.Scope todoSubmissionScope(RunScope run, String name, String arguments,
                                                             ToolRegistry.Registration registration,
                                                             ActionJournal.GoalAdmission admission) {
        if (!"todo".equals(name) || todoTool == null || !todoTool.ownsRegistration(registration)
                || admission == null || run.goalContinuation() == null || run.goalContinuation().goalClaim() == null)
            return () -> { };
        try {
            JsonNode args = ARGS_JSON.readTree(arguments == null ? "{}" : arguments);
            if (!args.path("action").asText("").trim().equalsIgnoreCase("submit")) return () -> { };
            return new TodoSubmissionContext(run.goalContinuation().goalClaim(), admission.admissionId(),
                    registration.identity(), arguments).bind();
        } catch (Exception invalid) { throw new IllegalArgumentException("TODO_SUBMISSION_ARGUMENTS_INVALID", invalid); }
    }

    private static GuardedExecution expiredExecution(String name, ToolDescriptor descriptor,
                                                     ToolInvocationBudget budget, ToolInvocation completed,
                                                     boolean handlerStarted, boolean externalPreparationStarted) {
        // The handler may already have supplied precise evidence of an unknown
        // outcome while responding to the deadline's interrupt. Never replace
        // that evidence with a weaker retryable timeout or a late success.
        ToolResult terminal = externalPreparationStarted
                ? ToolResult.unknown("外部准备已进入派发边界但执行超时，禁止自动重试", null)
                : completed.result().status() == ToolStatus.UNKNOWN
                    ? completed.result() : budget.timeoutResult(descriptor, handlerStarted);
        return new GuardedExecution(ToolInvocation.executed(name, terminal), terminal, false, handlerStarted, true);
    }

    private static GuardedExecution abandonExecution(String name, ToolDescriptor descriptor,
                                                      Object gate, AtomicBoolean abandoned,
                                                      AtomicBoolean handlerStarted, AtomicBoolean externalPreparationStarted,
                                                      Thread worker,
                                                      ToolInvocation invocation, boolean interrupted) {
        boolean started;
        synchronized (gate) {
            abandoned.set(true);
            started = handlerStarted.get();
        }
        worker.interrupt();
        ToolResult terminal = invocation.result();
        boolean externalStarted = externalPreparationStarted.get();
        if ((started || externalStarted) && descriptor.sideEffect() != ToolSideEffect.READ_ONLY) {
            terminal = ToolResult.unknown("工具已开始执行但尚未确认退出，禁止自动重试"
                    + descriptor.recoveryHint(), null);
            // Preserve the control outcome (so the loop stops), but expose the
            // unresolved result too. A caller must never treat cancellation or
            // deadline as a confirmed failure after a side effect started.
            invocation = new ToolInvocation(invocation.outcome(), name, terminal,
                    invocation.loopSignal());
        }
        // Preparation can still be running even though the target handler never
        // started. Its fenced no-dispatch status is not proof that the worker exited.
        return new GuardedExecution(invocation, terminal, interrupted, started, !worker.isAlive());
    }

    private ActionJournalKey journalKey(
            RunScope run, String sessionId, String name, String arguments,
            int turn, String runId, ExecutionTurnContext.ActionBinding suppliedBinding) {
        ExecutionTurnContext.Scope fence = run == null ? null : run.execution();
        if (fence != null) {
            ExecutionTurnContext.ActionBinding binding = suppliedBinding != null
                    ? suppliedBinding
                    : fence.resolve(name + "@" + turn + "@" + sha256(arguments), name);
            return new ActionJournalKey(
                    fence.sessionId(), sha256(fence.executionId()) + ":" + fence.planVersion(),
                    binding.nodeId(), sha256(binding.idempotencyKey() + "\n" + name + "\n" + sha256(arguments)));
        }
        return new ActionJournalKey(
                sessionId, "run-" + runId, "turn-" + turn + "-" + name,
                sha256(name + "\n" + Objects.requireNonNullElse(arguments, "")));
    }

    private ActionJournalKey legacyJournalKey(RunScope run, String name, String arguments, int turn,
                                              ExecutionTurnContext.ActionBinding suppliedBinding) {
        ExecutionTurnContext.Scope fence = run == null ? null : run.execution();
        if (fence == null) return null;
        ExecutionTurnContext.ActionBinding binding = suppliedBinding != null ? suppliedBinding
                : fence.resolve(name + "@" + turn + "@" + sha256(arguments), name);
        binding = fence.legacyBinding(binding);
        return new ActionJournalKey(fence.sessionId(), fence.planVersion(), binding.nodeId(), binding.idempotencyKey());
    }

    private void journal(
            ActionJournalKey key, String name, String argumentsHash,
            ActionExecutionStatus status, int attempt, ToolErrorCode code,
            String message, String resultDigest) {
        actionJournal.append(new ActionJournalEntry(
                key, name, argumentsHash, status, attempt,
                System.currentTimeMillis(),
                code == null ? "" : code.name(), message, resultDigest));
    }

    private static ActionExecutionStatus terminalStatus(ToolResult result) {
        return switch (result.status()) {
            case SUCCESS -> ActionExecutionStatus.SUCCEEDED;
            case FAILED -> ActionExecutionStatus.FAILED;
            case TIMEOUT -> ActionExecutionStatus.TIMEOUT;
            case CANCELLED -> ActionExecutionStatus.CANCELLED;
            case UNKNOWN -> ActionExecutionStatus.UNKNOWN;
            case AWAITING_USER -> throw new IllegalStateException(
                    "未执行的结果没有终态：工具在等用户批准或回答，尚未运行");
        };
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Objects.requireNonNullElse(value, "")
                            .getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private boolean continuationRepairAllowed(RunScope run, String name, String args) {
        try {
        var continuation = run.goalContinuation();
        if (!com.miniagent.agent.core.GoalContinuationContext.repairLive(continuation)
                || run.subagent() || run.execution() == null || !run.execution().isValid()) return false;
        var grant = continuation.repairAuthority();
        var live = permissionStore.get(run.sessionId(), run.owner());
        return com.miniagent.agent.planner.WorkspaceRepairAuthority.validRuntime(grant,
                run.owner().userId(), run.owner().tenantId(), run.sessionId(), grant.sessionId(), run.execution().executionId(),
                run.taskId(), continuation.recoveryRoundId(), run.workspaceRoot(),
                live.mode(), live.confirmPolicy(), live.planApproved(), System.currentTimeMillis())
                && com.miniagent.agent.planner.WorkspaceRepairAuthority.targetAllowed(grant, name, args, run.workspaceRoot());
        } catch (RuntimeException unavailable) { return false; }
    }

    private static ToolErrorCode controlErrorCode(ExecutionControl.StopReason reason) {
        return reason == ExecutionControl.StopReason.CANCELLED
                ? ToolErrorCode.CANCELLED
                : reason == ExecutionControl.StopReason.DEADLINE_EXCEEDED
                ? ToolErrorCode.TIMEOUT
                : ToolErrorCode.RATE_LIMITED;
    }

    private static String controlMessage(ExecutionControl.StopReason reason) {
        return switch (reason) {
            case CANCELLED -> "任务已取消";
            case DEADLINE_EXCEEDED -> "任务已超过执行 deadline";
            case TOOL_BUDGET_EXCEEDED -> "任务已耗尽工具调用配额";
            case TENANT_QUOTA_EXCEEDED -> "租户 token 配额已耗尽";
            case NONE -> "";
        };
    }

    /**
     * 推送「需要用户批准」事件。
     *
     * <p>带上 {@code display}：exec_command 的审批卡片原本只显示工具名（「终端命令执行」），
     * 用户看不出这条命令要干什么，只能盲批。display 是工具自己给的人话说明
     * （见 {@code ExecCommandParams.displayText}），前端读不到时会退化成现在这样，不影响老客户端。</p>
     */
    private void emitPermissionAsk(String sessionId, String tool, String argumentsJson,
                                   String grantToken, long expiresAt) {
        if (eventCenter == null || StringUtils.isBlank(sessionId)
                || StringUtils.isBlank(tool)) {
            return;
        }
        String display = permissionDisplay(tool, argumentsJson);
        StringBuilder json = new StringBuilder("{\"tool\":\"").append(jsonEscape(tool)).append('"');
        if (!display.isBlank()) {
            json.append(",\"display\":\"").append(jsonEscape(display)).append('"');
        }
        if (StringUtils.isNotBlank(grantToken)) {
            json.append(",\"grantToken\":\"").append(jsonEscape(grantToken)).append('"');
            json.append(",\"expiresAt\":").append(expiresAt);
            json.append(",\"argumentsDigest\":\"")
                    .append(jsonEscape(SessionPermissionStore.argumentDigest(tool, argumentsJson)))
                    .append('"');
        }
        json.append('}');
        eventCenter.publish(sessionId, MessageConstants.SSE_PERMISSION_ASK, json.toString());
    }

    /** Desktop approvals identify one observation/action without copying typed secrets into the card. */
    static String permissionDisplay(String tool, String argumentsJson) {
        if (ToolConcurrencyPolicy.EXEC_TOOL.equals(tool)) {
            return ExecCommandParams.displayText(argumentsJson);
        }
        if (!"desktop_act".equals(tool)) {
            return "";
        }
        try {
            JsonNode args = ARGS_JSON.readTree(argumentsJson);
            if (args == null || !args.isObject()) return "桌面操作（参数无效）";
            String action = args.path("action").asText("");
            StringBuilder display = new StringBuilder("桌面操作 ");
            switch (action) {
                case "click", "double_click", "right_click" -> display.append(action)
                        .append(" · 位置 (").append(args.path("x").asText("?"))
                        .append(", ").append(args.path("y").asText("?")).append(')');
                case "type" -> {
                    String text = args.path("text").asText("");
                    display.append("输入文本 · ").append(text.codePointCount(0, text.length()))
                            .append(" 个字符");
                }
                case "key" -> display.append("按键 · ")
                        .append(StringUtils.abbreviate(args.path("key").asText("?"), 48));
                case "scroll" -> display.append("滚动 · ")
                        .append(args.path("amount").asText("?"))
                        .append(args.has("x") ? " · 位置 (" + args.path("x").asText("?")
                                + ", " + args.path("y").asText("?") + ")" : " · 窗口中心");
                case "focus" -> display.append("切换窗口 · ")
                        .append(StringUtils.abbreviate(args.path("targetWindowId").asText("?"), 48));
                default -> display.append("未知动作");
            }
            String observation = args.path("observationId").asText("");
            if (!observation.isBlank()) {
                display.append(" · 观察 ").append(StringUtils.abbreviate(observation, 96));
            }
            return display.toString();
        } catch (Exception ignored) {
            return "桌面操作（参数无效）";
        }
    }

    /** 最小 JSON 字符串转义：事件体是手拼的，字段值里有引号就会破坏整条事件。 */
    private static String jsonEscape(String raw) {
        return Objects.requireNonNullElse(raw, "")
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", " ")
                .replace("\r", " ");
    }

    private static String permissionAuditJson(String tool, String argumentsJson,
                                              String decision, String extraJsonFields) {
        // Persist an immutable binding to the authorized invocation without
        // copying command arguments, which can contain credentials or private data.
        Long actorUserId = OwnerContext.currentUserId();
        String actorField = actorUserId == null ? "" : "\"actorUserId\":" + actorUserId + ",";
        return "{\"tool\":\"" + jsonEscape(tool) + "\",\"decision\":\""
                + jsonEscape(decision) + "\"," + actorField + "\"argumentsDigest\":\""
                + SessionPermissionStore.argumentDigest(tool, argumentsJson) + "\","
                + (extraJsonFields == null ? "" : extraJsonFields) + "\"auditVersion\":1}";
    }

    private void emitUserQuestion(String sessionId, String json) {
        if (eventCenter == null || StringUtils.isBlank(sessionId)
                || StringUtils.isBlank(json)) {
            return;
        }
        eventCenter.publish(sessionId, MessageConstants.SSE_USER_QUESTION, json);
    }

    /**
     * 节点码用 {@link AgentStepNode} 而不是字符串：漏登记的 code 会退化成
     * 「未知 AgentStepNode code」WARN 并被当成非核心节点，轨迹页看不到 —— 线上就踩过
     * （{@code PERM_AUTO} / {@code PERM_GRANT} 一直是字面量，枚举里没有）。
     * 改成枚举参数后，少写一个登记直接编译不过。
     */
    private void recordNode(
            String sessionId, int turn, AgentStepNode node, String content, String status) {
        if (traceRecorder == null) {
            return;
        }
        traceRecorder.recordNode(sessionId, turn, node.name(), content, status, 0);
    }
}
