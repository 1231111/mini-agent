package com.miniagent.application;

import com.miniagent.common.context.OwnerContext;

import com.miniagent.agent.context.SessionHistoryVectorStore;
import com.miniagent.agent.core.ContextCompressor;
import com.miniagent.agent.context.ContextLoader;
import com.miniagent.agent.context.LoadedContext;
import com.miniagent.agent.core.SessionEventCenter;
import com.miniagent.agent.core.GoalContinuationContext;
import jakarta.annotation.PostConstruct;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.TaskExecutionContext;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionProperties;
import com.miniagent.agent.core.ModelCallControl;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.task.TaskPlanFactory;
import com.miniagent.agent.trace.AgentStepNode;
import com.miniagent.agent.planner.PlanningLoop;
import com.miniagent.agent.planner.RecoveryBudget;
import com.miniagent.agent.planner.StateSnapshot;
import com.miniagent.memory.MemoryService;
import com.miniagent.memory.MemoryStore;
import com.miniagent.agent.todo.TaskTodoContext;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.memory.ChatMemoryConfig;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.config.service.DatabaseConversationStore;
import com.miniagent.web.dto.FileAttachment;
import com.miniagent.web.dto.FileRef;
import com.miniagent.web.dto.MediaRef;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.miniagent.agent.web.FileContentExtractor;
import com.miniagent.agent.web.SearchDateContext;
import com.miniagent.agent.desktop.DesktopInteractionService;
import com.miniagent.config.repository.ChatTaskRepository;
import com.miniagent.config.repository.UserRepository;
import com.miniagent.config.entity.ChatTask;
import com.miniagent.config.service.TaskRunService;
import com.miniagent.config.service.TaskRunLeaseRenewer;
import com.miniagent.agent.delegate.ClientMultiAgent;
import com.miniagent.agent.delegate.RoleContext;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.config.model.ModelClientFactory;
import com.miniagent.config.model.UserModelBinder;
import java.util.Objects;
import java.util.Optional;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import com.miniagent.common.ChatMessageTexts;
import com.miniagent.common.ChatRole;
import com.miniagent.common.ErrorCode;
import com.miniagent.common.MessageConstants;
import com.miniagent.common.RunStatus;
import com.miniagent.common.exception.BusinessException;
import org.apache.commons.lang3.StringUtils;


/**
 * 直接 Agent 模式：身份/记忆/信号拼 system prompt，Loop 只吃字符串 + 历史。
 * 记忆写入走 memory 工具 / 事件 / 回合结束巩固，不经过 Loader。
 */
@Service
@Slf4j
public class AgentChatApplicationService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.miniagent.agent.permission.SessionPermissionStore workspaceRepairPermissions;

    @Value("${web.search.time-zone:Asia/Shanghai}")
    private String searchTimeZone = "Asia/Shanghai";
    private Clock searchClock = Clock.systemUTC();

    @Value("${agent.multimodal.audio-max-bytes:36700160}")
    private long audioMaxBytes;
    @Value("${agent.multimodal.video-max-bytes:36700160}")
    private long videoMaxBytes;

    @Autowired
    private AgentLoop agentLoop;
    @Autowired
    @Qualifier("agentRunExecutor")
    private Executor agentRunExecutor;
    @Autowired
    private ExecutionProperties executionProperties;
    @Autowired
    private ExecutionControl executionControl;
    @Autowired
    private ClientMultiAgent clientMultiAgent;
    @Autowired
    private PlanningLoop planningLoop;
    @Autowired
    private ConversationTaskContinuationService taskContinuations;
    @Autowired
    private com.miniagent.agent.planner.TodoStateProjector todoProjector;
    /**
     * Durable continuation controller.  The controller is optional for library
     * profiles, but when present it is the only production path that registers
     * an unfinished DAG for a later wake-up.
     */
    @Autowired(required = false)
    private AutonomousGoalService autonomousGoalService;
    @Autowired(required = false)
    private com.miniagent.agent.planner.PlannerStateStore plannerStates;
    @Autowired
    private com.miniagent.agent.trace.TraceRecorder traceRecorder;

    @Autowired
    private ChatMemoryConfig.ChatMemoryProvider chatMemoryProvider;
    @Autowired
    private MemoryStore memoryStore;
    @Autowired
    private MemoryService memoryService;
    @Autowired
    private DatabaseConversationStore conversationStore;
    @Autowired
    private TaskPlanFactory taskPlanFactory;
    @Autowired
    private ContextLoader contextLoader;
    @Autowired
    private ContextCompressor contextCompressor;
    @Autowired
    private FileContentExtractor fileContentExtractor;
    @Autowired
    private ChatTaskRepository chatTaskRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired(required = false)
    /**
     * 额度来源改为云端用户级判定。租户级 token 额度已移除：额度只按会员套餐计算，
     * 由账号服务给出「今天还能不能用」，本地不再自己累计。
     */
    private com.miniagent.config.cloud.TokenEntitlementGate entitlementGate;
    @Autowired
    private SessionEventCenter eventCenter;
    @Autowired
    private TaskTodoStore taskTodoStore;
    @Autowired
    private BuiltinTools builtinTools;
    /**
     * 代码诊断待检查队列。与 {@code builtinTools.clearToolCache()} 同生命周期清空：
     * 新用户消息开始时，上一轮没来得及检查的文件不该再作为「刚改过」注入。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.miniagent.agent.coding.DiagnosticCollector diagnosticCollector;
    @Autowired
    private TaskRunService taskRunService;
    @Autowired(required = false)
    private TaskRunLeaseRenewer taskRunLeaseRenewer;
    @Autowired
    private ModelClientFactory modelClientFactory;
    /** 后台异步任务（记忆巩固）在新线程上跑，不继承 ThreadLocal，需要显式绑定用户模型。 */
    @Autowired
    private UserModelBinder userModelBinder;
    @Autowired
    private MultimodalMessageBuilder multimodalBuilder;
    @Autowired
    private ChatStreamingService streamingService;
    @Autowired(required = false)
    private SessionHistoryVectorStore sessionHistoryVectorStore;
    @Autowired(required = false)
    private DesktopInteractionService desktopInteractionService;
    @Autowired(required = false)
    private com.miniagent.memory.MemoryManager memoryManager;
    @Autowired
    private com.miniagent.agent.memory.writer.MemoryToolExecutionSink toolExecutionSink;
    @Autowired
    private ConversationWorkspaceService conversationWorkspaceService;
    @Autowired
    private ConversationProjectService conversationProjectService;

    private int maxIterations() {
        return executionProperties.getMaxIterations();
    }

    @PostConstruct
    private void init() {
        agentLoop.setTraceRecorder(traceRecorder);
        agentLoop.setEventCenter(eventCenter);
        agentLoop.setToolExecutionSink(toolExecutionSink);
        planningLoop.setTraceRecorder(traceRecorder);
        streamingService.getEventCenter().setOrphanedRunHandler((sessionId, runToken) -> {
            try {
                // The EventCenter invokes this only on the run-owning replica,
                // after its reconnect grace and distributed client-presence check.
                executionControl.cancel(sessionId, runToken);
                log.info("SSE clients disconnected; requested bounded cancellation: sessionId={}", sessionId);
            } catch (RuntimeException unavailable) {
                log.warn("SSE disconnect cancellation could not reach run control: sessionId={}", sessionId, unavailable);
            }
        });
    }

    // =========================================================================
    // 对话入口
    // =========================================================================

    public String chat(Long userId, String sessionId, String userMessage) {
        if (StringUtils.isBlank(userMessage)) {
            throw new BusinessException(ErrorCode.CHAT_MESSAGE_EMPTY);
        }
        String sid = (StringUtils.isBlank(sessionId))
                ? UUID.randomUUID().toString().substring(0, 8)
                : sessionId.trim();
        return executeAgentWithProgress(
                userId, sid, userMessage.trim(), userMessage.trim(), null,
                List.of(), List.of(), List.of(), null, null).answer();
    }

    /**
     * 无人值守续跑入口：{@link AutonomousGoalService} 拿到租约后调用。
     *
     * <p><b>为什么复用 {@code executeAgentWithProgress} 而不是新写一条链路</b>：续跑必须和用户
     * 亲手发消息走完全相同的路径 —— 租约（{@code TaskRunService}）、会话工作区
     * （{@code applySessionWorkspace}）、{@code OwnerContext}、权限闸门、上下文压缩、trace
     * 全部一致。任何"简化版执行"都会让续跑绕过其中某一道，而绕过的那道往往正是安全边界。</p>
     *
     * <p><b>唯一额外动作</b>：把 {@link GoalContinuationContext} 绑到当前线程。它不是提示词约束，
     * 而是由 {@code ToolPipeline} 在派发边界读取的硬白名单。续跑默认仅允许只读工具；
     * 受信任用户轮签发的短期任务授权可额外允许工作区修复和离线沙箱，每次派发仍重验实时权限。
     * 该上下文只能由受信任的调用方创建，模型文本无法构造。</p>
     *
     * <p>快照从 {@code plannerStates} 取最新一版，供 {@code AutonomousGoalService} 计算
     * progress hash 与终态；取不到时返回 {@code null}，由调用方按"无进展"处理。</p>
     */
    AutonomousGoalService.Outcome resumeGoal(GoalQueue.Goal goal) {
        if (Objects.isNull(goal)) {
            throw new IllegalArgumentException("goal 不能为空");
        }
        if (StringUtils.isBlank(goal.objective())) {
            return new AutonomousGoalService.Outcome(RunStatus.FAILURE, "GOAL_OBJECTIVE_MISSING", null);
        }
        var owner = userRepository.findById(goal.userId()).orElse(null);
        if (owner == null || !owner.isEnabled() || !goal.tenantId().equals(String.valueOf(owner.getTenantId()))) {
            return new AutonomousGoalService.Outcome(RunStatus.FAILURE, "GOAL_OWNER_CHANGED", null);
        }
        StateSnapshot current = plannerStates == null ? null : plannerStates.get(goal.sessionId()).orElse(null);
        if (current == null || !goal.executionId().equals(current.executionId())
                || contextLoader.currentTaskId(goal.sessionId()) != goal.taskId()
                || !goal.roundId().equals(Objects.toString(current.execution().get(RecoveryBudget.ROUND_ID), ""))) {
            return new AutonomousGoalService.Outcome(RunStatus.FAILURE, "STALE_GOAL_CONTINUATION", current);
        }
        // A queued claim may outlive the process that created it. Its last
        // persisted graph can have changed after registration, including an
        // in-flight effect whose outcome was never recorded.
        String blocked = unsafeContinuationReason(current);
        if (!blocked.isEmpty()) return new AutonomousGoalService.Outcome(RunStatus.FAILURE, blocked, current);
        try {
            conversationWorkspaceService.requirePinnedRoot(goal.sessionId(), goal.userId(), goal.workspaceRoot());
        } catch (RuntimeException changed) {
            return new AutonomousGoalService.Outcome(RunStatus.FAILURE, "GOAL_WORKSPACE_CHANGED", current);
        }
        var repairGrant = com.miniagent.agent.planner.WorkspaceRepairAuthority.read(current);
        if (repairGrant != null && !repairAuthorityCurrent(goal, repairGrant)) repairGrant = null;
        final var acceptedRepairGrant = repairGrant;
        try (var ignored = GoalContinuationContext.bind(new GoalContinuationContext.Continuation(
                goal.executionId(), goal.taskId(), goal.roundId(), goal.reason(), true, goal.workspaceRoot(),
                acceptedRepairGrant, acceptedRepairGrant == null ? null : () -> repairAuthorityCurrent(goal, acceptedRepairGrant),
                new com.miniagent.agent.execution.ActionJournal.GoalClaim(goal.id(), goal.leaseToken(), goal.sessionId(),
                        goal.userId(), goal.tenantId(), goal.taskId(), goal.executionId(), goal.roundId())))) {
            AgentResult result = executeAgentWithProgress(
                    goal.userId(), goal.sessionId(), goal.objective(), goal.objective(),
                    null, List.of(), List.of(), List.of(), null, null);
            StateSnapshot snapshot = Objects.isNull(plannerStates)
                    ? null : plannerStates.get(goal.sessionId()).orElse(null);
            return new AutonomousGoalService.Outcome(result.status(), result.reason(), snapshot);
        }
    }

    private static String unsafeContinuationReason(StateSnapshot snapshot) {
        if (snapshot.graph().nodes().stream().anyMatch(node ->
                node.status() == com.miniagent.agent.planner.TaskNodeStatus.OUTCOME_UNKNOWN
                        || node.status() == com.miniagent.agent.planner.TaskNodeStatus.RUNNING
                        || node.toolStatus() == com.miniagent.agent.tool.ToolStatus.UNKNOWN)) return "OUTCOME_UNKNOWN";
        String reason = com.miniagent.agent.planner.GoalContinuationPolicy.blockReason(snapshot);
        // Other classifications such as NEEDS_AUTHORIZED_ACTION must remain
        // available to the planner's normal read-only recovery decision.
        return "AWAITING_HUMAN".equals(reason) ? reason : "";
    }

    /** This live verifier runs again at each repair dispatch, including after hook rewrites. */
    private boolean repairAuthorityCurrent(GoalQueue.Goal goal,
            com.miniagent.agent.planner.WorkspaceRepairAuthority.Grant grant) {
        if (workspaceRepairPermissions == null || goal == null || grant == null) return false;
        try {
            var owner = userRepository.findById(goal.userId()).orElse(null);
            if (owner == null || !owner.isEnabled() || !goal.tenantId().equals(String.valueOf(owner.getTenantId()))) return false;
            StateSnapshot active = plannerStates.get(goal.sessionId()).orElse(null);
            if (active == null || !grant.equals(com.miniagent.agent.planner.WorkspaceRepairAuthority.read(active))
                    || contextLoader.currentTaskId(goal.sessionId()) != goal.taskId()) return false;
            var dispatch = com.miniagent.agent.core.ExecutionTurnContext.current();
            boolean currentDispatch = dispatch != null
                    && goal.sessionId().equals(dispatch.sessionId())
                    && active.executionId().equals(dispatch.executionId())
                    && Long.toString(active.planVersion()).equals(dispatch.planVersion())
                    && dispatch.isValid();
            // markRunning persists UNKNOWN before tool dispatch for crash recovery.
            // Only the live proposal owning that RUNNING marker may proceed; a
            // restart, another proposal, or an unresolved prior outcome may not.
            if (active.graph().nodes().stream().anyMatch(node ->
                    node.status() == com.miniagent.agent.planner.TaskNodeStatus.OUTCOME_UNKNOWN
                            || node.toolStatus() == com.miniagent.agent.tool.ToolStatus.UNKNOWN
                            && (node.status() != com.miniagent.agent.planner.TaskNodeStatus.RUNNING
                                || !currentDispatch || !dispatch.bindsNode(node.id())))) return false;
            var root = conversationWorkspaceService.requirePinnedRoot(goal.sessionId(), goal.userId(), goal.workspaceRoot());
            var live = workspaceRepairPermissions.get(goal.sessionId(),
                    new OwnerContext(owner.getId(), String.valueOf(owner.getTenantId())));
            return com.miniagent.agent.planner.WorkspaceRepairAuthority.validRuntime(grant, goal.userId(), goal.tenantId(),
                    goal.sessionId(), active.sessionId(), goal.executionId(), goal.taskId(), goal.roundId(), root,
                    live.mode(), live.confirmPolicy(), live.planApproved(), System.currentTimeMillis());
        } catch (RuntimeException unavailable) { return false; }
    }

    /**
     * 把一轮对话（用户消息 + 助手回答）持久化到 DatabaseConversationStore，
     * 供下次 {@link ChatMemoryConfig.ChatMemoryProvider} 重建滑动窗口历史。
     * 会话不存在时先创建（首次提问即建会话）。失败不影响主流程。
     */
    private void persistTurn(Long userId, String sessionId, String userMessage, String answer,
                             List<String> userImagePaths, List<ChatMessage> agentMessages) {
        try {
            if (!conversationStore.exists(sessionId)) {
                conversationStore.create(userId, sessionId, userMessage);
            }
            if (Objects.nonNull(userImagePaths) && !userImagePaths.isEmpty()) {
                conversationStore.addMessageWithImages(sessionId, ChatRole.USER.getValue(), userMessage, userImagePaths);
            } else {
                conversationStore.addMessage(sessionId, ChatRole.USER.getValue(), userMessage);
            }
            conversationStore.addAssistantMessageWithToolHistory(sessionId, answer, agentMessages);
            if (sessionHistoryVectorStore != null && sessionHistoryVectorStore.isEnabled()) {
                sessionHistoryVectorStore.upsertTurn(sessionId, userMessage, answer);
            }
        } catch (Exception e) {
            log.warn("持久化会话历史失败: sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    /**
     * 把会话绑定的工作目录装到当前线程。
     *
     * <p>只设 ThreadLocal，不碰 {@code RunScope}：{@code AgentLoop} 派发工具前会
     * {@code RunScope.capture()}，捕获到的就是这里的值，随后在工具线程上
     * {@code bind()} 还原。这条链路意味着<b>必须在这里设、在 {@code finally} 里清</b> ——
     * 线程是复用的，漏清会让下一个会话在别人的目录里干活。</p>
     *
     * <p>默认使用已认证用户的工作区。无人值守续跑再次核对登记目录，拒绝静默切换项目。</p>
     */
    private void applySessionWorkspace(Long userId, String sessionId) {
        {
            var continuation = GoalContinuationContext.current();
            var root = continuation != null && continuation.unattended()
                    ? conversationWorkspaceService.requirePinnedRoot(sessionId, userId, continuation.workspaceRoot())
                    : conversationWorkspaceService.effectiveRoot(sessionId, userId);
            WorkspaceContext.setRootOverride(root);
            WorkspaceContext.setSessionOverride(sessionId);
            log.info("会话工作目录生效: session={}, path={}", sessionId, root);
        }
    }

    private record PreparedRun(Long tenantId, String projectId, TaskRunService.RunHandle handle, Instant requestedAt) {}

    private PreparedRun prepareRun(Long userId, String sessionId) {
        Instant requestedAt = searchClock.instant();
        Long tenantId = userRepository.findById(userId)
                .filter(com.miniagent.config.entity.User::isEnabled)
                .map(com.miniagent.config.entity.User::getTenantId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AUTH_SESSION_INVALID));
        if (entitlementGate != null && entitlementGate.rejectionReason(userId) != null) {
            throw new TenantQuotaExceededException();
        }
        String projectId = conversationProjectService.resolveAuthorized(
                userId, String.valueOf(tenantId), sessionId);
        TaskRunService.StartResult start = taskRunService.tryStart(userId, sessionId);
        if (!start.accepted()) {
            throw new IllegalStateException(start.error());
        }
        return new PreparedRun(tenantId, projectId, start.handle(), requestedAt);
    }

    private AgentResult executeAgentWithProgress(
            Long userId,
            String sessionId,
            String userMessage,
            String displayMessage,
            SseEmitter progressEmitter,
            List<String> imageDataUrls,
            List<MediaRef> mediaRefs,
            List<FileRef> fileRefs,
            PreparedRun acceptedRun,
            String streamToken) {
        return executeAgentWithProgress(userId, sessionId, userMessage, displayMessage, progressEmitter,
                imageDataUrls, mediaRefs, fileRefs, acceptedRun, streamToken, null);
    }

    private AgentResult executeAgentWithProgress(Long userId, String sessionId, String userMessage,
            String displayMessage, SseEmitter progressEmitter, List<String> imageDataUrls,
            List<MediaRef> mediaRefs, List<FileRef> fileRefs, PreparedRun acceptedRun, String streamToken,
            ConversationTaskContinuationService.Binding continuationBinding) {
        PreparedRun prepared = acceptedRun == null ? prepareRun(userId, sessionId) : acceptedRun;
        Long tenantId = prepared.tenantId();
        String authorizedProjectId = prepared.projectId();
        TaskRunService.RunHandle run = prepared.handle();
        OwnerContext owner = new OwnerContext(userId, String.valueOf(tenantId));
        boolean executionStarted = false;
        boolean workerOpenAttempted = false;
        AutoCloseable leaseRenewal = null;
        AgentResult result = null;
        RunStatus terminalStatus = RunStatus.FAILURE;
        String terminalDetail = "Task worker interrupted before completion";
        RuntimeException failure = null;
        GoalContinuationContext.Continuation continuation = GoalContinuationContext.current();
        boolean backgroundContinuation = continuation != null && continuation.unattended();
        String recoveryRoundId = backgroundContinuation
                ? continuation.recoveryRoundId()
                : "user:" + Objects.requireNonNullElse(run.fencingToken(), UUID.randomUUID().toString());
        if (StringUtils.isBlank(recoveryRoundId)) {
            // A persisted goal must always carry a round id.  Treat a malformed
            // continuation as a new, fenced request instead of silently sharing
            // the previous request's recovery allowance.
            recoveryRoundId = "user:" + UUID.randomUUID();
            backgroundContinuation = false;
        }

        long[] taskId = {0L};
        try (var ignoredOwner = OwnerContext.bind(owner);
             var ignoredRun = TaskExecutionContext.bindRun(run.fencingToken());
             var ignoredDate = SearchDateContext.bind(SearchDateContext.fromRequest(
                     displayMessage, prepared.requestedAt(), SearchDateContext.resolveZone(searchTimeZone)));
             var ignoredRecoveryRound = RecoveryBudget.bindRound(recoveryRoundId, !backgroundContinuation)) {
            if (!backgroundContinuation && autonomousGoalService != null) {
                // Failure to revoke old claims or a still unresolved admission
                // blocks this turn before the first tool can be dispatched.
                autonomousGoalService.userRequest(userId, sessionId);
            }
            leaseRenewal = taskRunLeaseRenewer == null
                    ? null : taskRunLeaseRenewer.start(run);
            OwnerContext.setCurrentProjectId(authorizedProjectId);
            if (!taskRunService.renewSessionLock(sessionId, run.fencingToken())) {
                throw new IllegalStateException("Task run lease is no longer owned");
            }
            executionControl.start(sessionId, tenantId, userId, run.fencingToken());
            executionStarted = true;
            if (executionControl.isCancelled(sessionId, run.fencingToken())) {
                terminalStatus = RunStatus.CANCELED;
                terminalDetail = "Cancelled before worker start";
                result = new AgentResult("任务已取消。", RunStatus.CANCELED, "CANCELLED", 0L);
            } else {
                // Route changes only detach SSE clients; explicit controls own cancellation.
                streamingService.markRunning(sessionId);
                workerOpenAttempted = true;
                clientMultiAgent.open(sessionId);
                memoryStore.loadFromDisk();
                try {
                    memoryService.promoteUserBlob();
                } catch (Exception e) {
                    log.debug("用户画像晋升跳过: {}", e.getMessage());
                }
                applySessionWorkspace(userId, sessionId);
                AgentResult agentResult = doExecuteAgent(
                        userId,
                        sessionId,
                        run,
                        userMessage,
                        displayMessage,
                        progressEmitter,
                        imageDataUrls,
                        mediaRefs,
                        fileRefs,
                        taskId,
                        streamToken, continuationBinding);
                taskId[0] = agentResult.taskId();
                result = agentResult;
                String answer = agentResult.answer();
                if (executionControl.isCancelled(sessionId, run.fencingToken()) || agentResult.status() == RunStatus.CANCELED) {
                    terminalStatus = RunStatus.CANCELED;
                    terminalDetail = "Cancelled by user";
                    recordEvent(
                            sessionId,
                            Long.toString(taskId[0]),
                            com.miniagent.memory.model.AgentEvent.EventType.TASK_FAIL,
                            "executor",
                            Map.of("reason", "cancelled"),
                            com.miniagent.memory.model.AgentEvent.EventStatus.FAILED);
                    result = new AgentResult(answer, RunStatus.CANCELED, "CANCELLED", taskId[0], agentResult.executionId());
                } else if (agentResult.status() == RunStatus.WAITING) {
                    terminalStatus = RunStatus.WAITING;
                    terminalDetail = agentResult.reason();
                } else if (agentResult.status() != RunStatus.SUCCESS) {
                    String reason = agentResult.reason();
                    terminalStatus = RunStatus.FAILURE;
                    terminalDetail = "任务未达成目标: " + reason;
                    recordEvent(sessionId, Long.toString(taskId[0]),
                            com.miniagent.memory.model.AgentEvent.EventType.TASK_FAIL,
                            "executor", Map.of("reason", reason),
                            com.miniagent.memory.model.AgentEvent.EventStatus.FAILED);
                    log.warn("任务未达成目标，标记为失败: session={}, reason={}", sessionId, reason);
                } else {
                    terminalStatus = RunStatus.SUCCESS;
                    terminalDetail = null;
                    recordEvent(sessionId, Long.toString(taskId[0]), com.miniagent.memory.model.AgentEvent.EventType.TASK_COMPLETE,
                        "executor", Map.of("answer", truncate(answer, 500)),
                        com.miniagent.memory.model.AgentEvent.EventStatus.SUCCESS);
                }
            }
        } catch (RuntimeException e) {
            failure = e;
            log.error("Agent run failed before completion: sessionId={}, userId={}, runId={}, taskId={}",
                    sessionId, userId, run.runId(), taskId[0], e);
            boolean cancelled = false;
            if (executionStarted) {
                try {
                    // isCancelled observes the local flag before querying Redis.
                    // A confirmed local cancel still wins during a Redis outage;
                    // an unavailable remote status must not skip terminal cleanup.
                    cancelled = executionControl.isCancelled(sessionId, run.fencingToken());
                } catch (RuntimeException controlFailure) {
                    if (controlFailure != e) e.addSuppressed(controlFailure);
                    log.warn("任务失败后无法查询取消状态，按执行失败收口: session={}, runId={}",
                            sessionId, run.runId(), controlFailure);
                }
            }
            if (cancelled) {
                terminalStatus = RunStatus.CANCELED;
                terminalDetail = "Cancelled by user";
            } else {
                terminalStatus = RunStatus.FAILURE;
                terminalDetail = exceptionDetail(e);
            }

            // doExecuteAgent may persist a planner snapshot before the model,
            // transport, or tool layer throws.  Preserve that identity so the
            // terminally failed user run can still enter the durable continuation
            // queue; without this fallback an exception would silently discard
            // the only resumable DAG.
            if (result == null && plannerStates != null) {
                try {
                    String executionId = traceRecorder == null ? null : traceRecorder.currentExecutionId();
                    StateSnapshot current = plannerStates.get(sessionId).orElse(null);
                    if (current != null && (StringUtils.isBlank(executionId)
                            || executionId.equals(current.executionId()))) {
                        result = new AgentResult("任务执行中断，已保留当前进度。", terminalStatus,
                                terminalDetail, taskId[0], current.executionId());
                    }
                } catch (RuntimeException snapshotFailure) {
                    log.warn("异常收口时无法读取 planner 快照: session={}", sessionId, snapshotFailure);
                }
            }

            // 记录任务失败事件
            recordEvent(sessionId, Long.toString(taskId[0]), com.miniagent.memory.model.AgentEvent.EventType.TASK_FAIL,
                "executor", Map.of("error", exceptionDetail(e)),
                com.miniagent.memory.model.AgentEvent.EventStatus.FAILED);
        } finally {
            // Keep the admission lease while native/session cleanup can still
            // affect this session. A replacement must not start between the
            // result and the old worker's releaseFor/close/markIdle calls.
            if (desktopInteractionService != null) {
                try { desktopInteractionService.releaseFor(userId, owner.tenantId(), sessionId); }
                catch (RuntimeException e) { log.warn("释放桌面输入失败: session={}", sessionId, e); }
            }
            try {
                if (workerOpenAttempted) {
                    clientMultiAgent.close(sessionId);
                }
            } catch (RuntimeException e) {
                log.warn("关闭会话 worker 失败: session={}", sessionId, e);
            }
            // For SSE runs the outer wrapper retains its channel reservation
            // until it publishes the terminal event. Synchronous runs have no
            // outer wrapper, so finish their session flag before unlocking.
            if (progressEmitter == null) {
                try { streamingService.markIdle(sessionId); }
                catch (RuntimeException e) { log.warn("清理同步任务状态失败: session={}", sessionId, e); }
            }
            // close waits for an in-flight tick. Cancellation discovered during
            // cleanup or that tick must still override the selected loop result.
            stopLeaseRenewal(leaseRenewal);
            if (executionStarted && terminalStatus != RunStatus.CANCELED) {
                try {
                    if (executionControl.isCancelled(sessionId, run.fencingToken())) {
                        terminalStatus = RunStatus.CANCELED;
                        terminalDetail = "Cancelled before worker cleanup completed";
                        if (result != null) result = new AgentResult(result.answer(), RunStatus.CANCELED,
                                "CANCELLED", result.taskId(), result.executionId());
                    }
                } catch (RuntimeException controlFailure) {
                    if (failure != null) {
                        if (failure != controlFailure) failure.addSuppressed(controlFailure);
                    } else {
                        failure = controlFailure;
                        terminalStatus = RunStatus.FAILURE;
                        terminalDetail = exceptionDetail(controlFailure);
                    }
                }
            }
            try {
                executionControl.finish(sessionId, run.fencingToken());
            } catch (RuntimeException e) {
                log.warn("释放执行控制状态失败: session={}", sessionId, e);
            } finally {
                TaskTodoContext.clear();
                // Always clear thread-local overrides before any further I/O.
                WorkspaceContext.clearRootOverride();
                WorkspaceContext.clearSessionOverride();
            }
            // The persisted terminal transition also releases lock/quota. It is
            // deliberately last, after every session-scoped cleanup above.
            try (var ignoredRun = TaskExecutionContext.bindRun(run.fencingToken())) {
                switch (terminalStatus) {
                    case SUCCESS -> taskRunService.markCompleted(run);
                    case WAITING -> taskRunService.markWaiting(run, terminalDetail);
                    case CANCELED -> taskRunService.markCancelled(run, terminalDetail);
                    default -> taskRunService.markFailed(run, terminalDetail);
                }
            } catch (RuntimeException terminalFailure) {
                if (failure == null) failure = terminalFailure;
                else if (failure != terminalFailure) failure.addSuppressed(terminalFailure);
            }

            // Register only user-owned runs.  A background worker already owns a
            // queue lease and finishes that exact row in AutonomousGoalService;
            // registering it here would race the lease and could resurrect a
            // superseded goal.  The execution id match prevents a direct-mode run
            // from registering a stale DAG snapshot left by an earlier task.
            if (!backgroundContinuation) {
                recordAutonomousOutcome(userId, tenantId, sessionId, taskId[0], result,
                        terminalStatus, terminalDetail);
            }

            // 巩固走后台，避免挡住 SSE end（PERM_ASK 批准后续跑会等流结束）
            if (memoryManager != null) {
                final String consolidateSid = sessionId;
                final Long consolidateUserId = userId;
                try { CompletableFuture.runAsync(() -> {
                    // 异步线程不继承 ThreadLocal：显式绑定归属与该用户配置的模型，
                    // 否则巩固的 LLM 提炼会回退到全局 Bean（全局 key 失效即稳定 401）。
                    try (var ignoredOwner = OwnerContext.bind(owner);
                         var ignoredProject = bindProject(authorizedProjectId);
                         var ignoredModel = userModelBinder.bindModel(consolidateUserId)) {
                        memoryManager.consolidate(owner.tenantId(), consolidateSid);
                    } catch (Exception e) {
                        log.debug("记忆巩固失败: {}", e.getMessage());
                    }
                }); } catch (RuntimeException schedulingFailure) {
                    log.debug("记忆巩固调度失败: {}", schedulingFailure.getMessage());
                }
            }
        }
        if (failure != null) throw failure;
        return result;
    }

    private void recordAutonomousOutcome(Long userId, Long tenantId, String sessionId,
                                         long fallbackTaskId, AgentResult result,
                                         RunStatus terminalStatus, String terminalDetail) {
        if (autonomousGoalService == null || plannerStates == null || result == null
                || StringUtils.isBlank(result.executionId())) return;
        try {
            StateSnapshot snapshot = plannerStates.get(sessionId)
                    .filter(candidate -> result.executionId().equals(candidate.executionId()))
                    .orElse(null);
            if (snapshot == null || snapshot.goal() == null || snapshot.graph().isEmpty()) return;
            String roundId = Objects.toString(snapshot.execution().get(RecoveryBudget.ROUND_ID), "");
            if (StringUtils.isBlank(roundId)) return;
            String workspace = Objects.toString(snapshot.environment().get(com.miniagent.agent.planner.PlannerStateStore.ENV_WORKSPACE_ROOT), "");
            long taskId = result.taskId() > 0 ? result.taskId() : fallbackTaskId;
            autonomousGoalService.recordUserOutcome(userId, String.valueOf(tenantId), sessionId,
                    taskId, roundId, workspace, terminalStatus,
                    StringUtils.defaultIfBlank(result.reason(), terminalDetail), snapshot);
        } catch (RuntimeException registrationFailure) {
            // The queue is a continuation aid, never the source of truth for the
            // just-completed run.  Keep the terminal task result while exposing a
            // durable warning for operations to repair/replay the registration.
            log.error("记录未完成目标续跑失败: session={}, executionId={}", sessionId,
                    result.executionId(), registrationFailure);
        }
    }

    private static void stopLeaseRenewal(AutoCloseable renewal) {
        if (renewal == null) return;
        try {
            renewal.close();
        } catch (Exception e) {
            log.warn("停止任务运行锁续租失败", e);
        }
    }

    public void cancel(Long userId, String sessionId) {
        RuntimeException cancellationFailure = null;
        // An unattended continuation may be QUEUED or CLAIMED before it owns a
        // TaskRun lease. Revoke that durable authority as well as stopping any
        // currently running TaskRun; otherwise the queue can dispatch it later.
        if (autonomousGoalService != null) {
            try {
                autonomousGoalService.cancel(userId, sessionId);
            } catch (RuntimeException failure) {
                cancellationFailure = failure;
            }
        }
        try {
            requestExecutionStop(sessionId, false);
        } catch (RuntimeException failure) {
            if (cancellationFailure == null) cancellationFailure = failure;
            else if (failure != cancellationFailure) cancellationFailure.addSuppressed(failure);
        }
        if (cancellationFailure != null) throw cancellationFailure;
    }

    public void pause(String sessionId) {
        requestExecutionStop(sessionId, true);
    }

    private void requestExecutionStop(String sessionId, boolean pause) {
        if (StringUtils.isBlank(sessionId)) {
            throw new IllegalArgumentException("sessionId required");
        }
        RuntimeException controlFailure = null;
        try {
            taskRunService.activeRunToken(sessionId).ifPresent(token -> {
                if (pause) executionControl.pause(sessionId, token);
                else executionControl.cancel(sessionId, token);
            });
        } catch (RuntimeException failure) {
            controlFailure = failure;
            throw failure;
        } finally {
            if (desktopInteractionService != null) {
                try { desktopInteractionService.revokeSession(sessionId); }
                catch (RuntimeException cleanupFailure) {
                    if (controlFailure == null) throw cleanupFailure;
                    if (controlFailure != cleanupFailure) controlFailure.addSuppressed(cleanupFailure);
                }
            }
        }
    }

    public void resume(String sessionId) {
        if (StringUtils.isBlank(sessionId)) throw new IllegalArgumentException("sessionId required");
        taskRunService.activeRunToken(sessionId).ifPresent(token -> executionControl.resume(sessionId, token));
    }

    public boolean isPauseRequested(String sessionId) {
        return taskRunService.activeRunToken(sessionId)
                .map(token -> executionControl.isPauseRequested(sessionId, token)).orElse(false);
    }

    public boolean isPausedAtCheckpoint(String sessionId) {
        return taskRunService.activeRunToken(sessionId)
                .map(token -> executionControl.isPausedAtCheckpoint(sessionId, token)).orElse(false);
    }

    private void recordEvent(String sessionId, String taskId,
                             com.miniagent.memory.model.AgentEvent.EventType eventType,
                             String actor, Map<String, Object> payload,
                             com.miniagent.memory.model.AgentEvent.EventStatus status) {
        if (memoryManager == null) {
            return;
        }
        try {
            com.miniagent.memory.model.AgentEvent event = new com.miniagent.memory.model.AgentEvent();
            event.setTenantId(OwnerContext.effectiveTenantId());
            event.setSessionId(sessionId);
            event.setTaskId(taskId);
            event.setEventType(eventType);
            event.setActor(actor);
            event.setPayload(payload);
            event.setStatus(status);
            memoryManager.recordEvent(event);
        } catch (Exception e) {
            log.debug("事件记录失败: {}", e.getMessage());
        }
    }

    private OwnerContext.Scope bindProject(String projectId) {
        String previous = OwnerContext.currentProjectId();
        OwnerContext.setCurrentProjectId(projectId);
        return () -> OwnerContext.setCurrentProjectId(previous);
    }

    private String truncate(String s, int maxLen) {
        return com.miniagent.common.StringUtils.truncate(s, maxLen);
    }

    /**
     * 一次 agent 执行的结果。
     *
     * <p>默认循环与规划器共用显式终态，持久任务、轨迹及 SSE 不从答复文本推断成功。</p>
     */
    record AgentResult(String answer, RunStatus status, String reason, long taskId, String executionId) {
        AgentResult(String answer, RunStatus status, String reason, long taskId) {
            this(answer, status, reason, taskId, "");
        }
    }

    static RunStatus loopStatus(AgentLoop.LoopOutcome outcome) {
        if (outcome == null) return RunStatus.FAILURE;
        if (outcome.cancelled()) return RunStatus.CANCELED;
        if (outcome.awaitingHuman()) return RunStatus.WAITING;
        return outcome.successful() ? RunStatus.SUCCESS : RunStatus.FAILURE;
    }

    static RunStatus planningStatus(PlanningLoop.RunOutcome outcome) {
        if (outcome == null) return RunStatus.FAILURE;
        if ("CANCELLED".equals(outcome.reason()) || "CANCELED".equals(outcome.reason()))
            return RunStatus.CANCELED;
        if (AgentLoop.DEADLINE_EXCEEDED.equals(outcome.reason())
                || AgentLoop.RESOURCE_QUOTA_EXCEEDED.equals(outcome.reason())
                || "RESOURCE_QUOTA_EXCEEDED".equals(outcome.reason())
                || "TOOL_BUDGET_EXCEEDED".equals(outcome.reason())
                || "TENANT_QUOTA_EXCEEDED".equals(outcome.reason()))
            return RunStatus.FAILURE;
        return switch (outcome.outcome()) {
            case COMPLETED -> RunStatus.SUCCESS;
            case BLOCKED_ON_HUMAN -> RunStatus.WAITING;
            case UNFINISHED, FAILED -> RunStatus.FAILURE;
        };
    }

    private static String exceptionDetail(Exception error) {
        return Objects.requireNonNullElse(error.getMessage(), error.getClass().getSimpleName());
    }

    /**
     * 结局是否意味着"没达成目标"（必须记为失败）。
     *
     * <p>抽成独立方法是为了让这条不变式能被单测锁住：它决定任务状态与完成率口径，
     * 一旦有人把 UNFINISHED 当成正常结束，"没做完也报成功"就会悄悄回来。
     * {@code BLOCKED_ON_HUMAN} 不算失败 —— 它在等人，既不是完成也不是失败。</p>
     */
    static boolean meansUnfinished(PlanningLoop.RunOutcome outcome) {
        return outcome != null
                && (outcome.outcome() == PlanningLoop.Outcome.UNFINISHED
                || outcome.outcome() == PlanningLoop.Outcome.FAILED);
    }

    static void captureTaskId(long[] taskIdHolder, long taskId) {
        taskIdHolder[0] = taskId;
    }

    private AgentResult doExecuteAgent(
            Long userId,
            String sessionId,
            TaskRunService.RunHandle run,
            String userMessage,
            String displayMessage,
            SseEmitter progressEmitter,
            List<String> imageDataUrls,
            List<MediaRef> mediaRefs,
            List<FileRef> fileRefs,
            long[] taskId,
            String streamToken, ConversationTaskContinuationService.Binding continuationBinding) {
        List<String> images = Optional.ofNullable(imageDataUrls).orElseGet(List::of).stream()
                .filter(StringUtils::isNotBlank).toList();
        List<MediaRef> media = Optional.ofNullable(mediaRefs).orElseGet(List::of).stream()
                .filter(r -> Objects.nonNull(r) && StringUtils.isNotBlank(r.getFilePath()))
                .toList();
        List<FileRef> uploadedFiles = Optional.ofNullable(fileRefs).orElseGet(List::of).stream()
                .filter(r -> Objects.nonNull(r) && StringUtils.isNotBlank(r.getFilePath()))
                .toList();
        boolean hasImage = !images.isEmpty();
        boolean hasAv = !media.isEmpty();
        boolean hasMedia = hasImage || hasAv;
        RunStatus runStatus = RunStatus.SUCCESS;

        contextCompressor.setCurrentSession(sessionId);
        builtinTools.clearToolCache(sessionId);
        if (Objects.nonNull(diagnosticCollector)) {
            diagnosticCollector.clear();
        }

        if (Objects.nonNull(traceRecorder)) {
            traceRecorder.ensureExecution(sessionId, userMessage);
        }
        try {
        ModelClientFactory.ResolvedModels models = hasMedia
                ? modelClientFactory.resolveForMultimodal(userId)
                : modelClientFactory.resolve(userId);
        ChatModel effectiveChat = models.chat();
        log.info("本轮模型: userId={}, preset={}, model={}, multimodal={}",
                userId, models.settings().presetId(), models.settings().modelName(), hasMedia);

        ChatMemory memory = chatMemoryProvider.get(sessionId);
        List<ChatMessage> memMsgs = memory.messages();
        // 本轮策略路由同时判断 direct/DAG 与是否属于当前活动任务。
        TaskPlan taskPlan = taskPlanFactory.build(userMessage);
        // 权限必须在拼上下文之前绑定：system prompt 的确认口径、todo 块的执行原则
        // 都要读当前会话的「模式 + 确认策略」。晚绑一步，全自动会话拿到的仍是默认值，
        // 于是闸门已经放开、提示词还在要求模型向用户讨确认。
        PermissionContext.setSession(sessionId);
        List<String> savedImagePaths = hasImage ? multimodalBuilder.saveImagesToDisk(sessionId, images) : new ArrayList<>();
        List<String> savedMediaPaths = hasAv ? multimodalBuilder.copyMediaToConversation(userId, sessionId, media) : List.of();
        List<String> savedFilePaths = multimodalBuilder.referenceFilesForConversation(userId, uploadedFiles);
        List<String> memoryMediaPaths = new ArrayList<>(savedImagePaths);
        memoryMediaPaths.addAll(savedMediaPaths);
        List<String> allSavedPaths = new ArrayList<>(memoryMediaPaths);
        allSavedPaths.addAll(savedFilePaths);
        UserMessage multimodalMsg = hasMedia
                ? multimodalBuilder.buildMultimodalUserMessage(userId, userMessage, images, savedImagePaths, media, savedMediaPaths)
                : null;
        String displayQuestion = MultimodalMessageBuilder.buildDisplayQuestion(
                Objects.requireNonNullElse(displayMessage, ""), images.size(), media.size());
        List<ChatMessage> routingHistory = ChatMessageTexts.textOnlyHistory(memMsgs);
        com.miniagent.agent.planner.PlanningRoute planningRoute;
        try (TaskExecutionContext.Scope routingTaskScope = TaskExecutionContext.bind(
                contextLoader.currentTaskId(sessionId))) {
            if (GoalContinuationContext.active()) {
                var continuation = GoalContinuationContext.current();
                StateSnapshot active = plannerStates.get(sessionId).orElseThrow(
                        () -> new IllegalStateException("原任务已不存在，请刷新任务状态。"));
                if (!continuation.executionId().equals(active.executionId())
                        || contextLoader.currentTaskId(sessionId) != continuation.taskId()
                        || continuation.unattended() && !continuation.recoveryRoundId().equals(
                                Objects.toString(active.execution().get(RecoveryBudget.ROUND_ID), "")))
                    throw new IllegalStateException("原任务身份已变化，拒绝继续其他任务。 ");
                if (continuation.unattended()) {
                    String blocked = unsafeContinuationReason(active);
                    if (!blocked.isEmpty()) {
                        throw new IllegalStateException("GOAL_CONTINUATION_BLOCKED: " + blocked);
                    }
                }
                planningRoute = com.miniagent.agent.planner.PlanningRoute.resume("control", continuation.wakeupReason());
            } else {
                planningRoute = planningLoop.selectRoute(
                        effectiveChat, taskPlan, sessionId, userMessage, multimodalMsg, routingHistory);
            }
        }
        LoadedContext loaded = contextLoader.load(sessionId, userMessage, hasMedia, memMsgs,
                planningRoute == null ? null : planningRoute.taskBoundary());
        captureTaskId(taskId, loaded.taskId());
        try (TaskExecutionContext.Scope taskScope = TaskExecutionContext.bind(loaded.taskId())) {
        // 记录的 taskId 与本轮 LoadedContext 一致，并由 RunScope 传播到工具线程。
        recordEvent(sessionId, Long.toString(loaded.taskId()),
                com.miniagent.memory.model.AgentEvent.EventType.TASK_START,
                continuationBinding == null ? "user" : "control",
                Map.of("question", truncate(userMessage, 500)), null);
        // 任务级隔离不在这里做.曾经的做法是在换任务时往会话里落一条 system 边界标记，
        // 下一轮重建历史时只取标记之后的消息 —— 那是拿「跨轮追问答不出来」换「不污染」，方向错了。
        // 现在：对话历史整段保留（追问要看得见上文），任务级状态（规划图、压缩摘要）
        // 按 loaded.scopeKey() 隔离，换任务后天然读不到旧状态。边界判定见 TaskScopeRegistry。
        // 历史一律文本化：旧轮 image_url 会让文本端点直接 400
        List<ChatMessage> history = ChatMessageTexts.textOnlyHistory(loaded.history());

        String firstLine = StringUtils.isNotBlank(userMessage)
                ? userMessage.split("[\r\n]", 2)[0]
                : (hasMedia ? MessageConstants.CHAT_IMAGE_ANALYSIS : MessageConstants.CHAT_DEFAULT_SESSION);
        BuiltinTools.setCurrentTaskName(firstLine);
        TaskTodoContext.set(sessionId);
        // 不在路由决策前回放上轮清单：新一轮可能是同会话中的另一个 direct 任务。
        // DAG 路由会由 Planner 在确认本轮 executionId 后发布权威快照；普通任务
        // 则只展示本轮真实产生的状态，避免把旧 DAG 绑到新答复上。
        String systemPrompt = loaded.systemPrompt();

        final boolean streaming = Objects.nonNull(progressEmitter);
        // 工具执行过程不再推给前端：对话区只有模型自己的话与最终答案。
        // 工具名/参数/结果原文（内部 errorCode、文件路径）留在日志与 agent_trace_steps。
        // 前端也没有 progress 的消费点了，这里不 publish 就不会进 EventStream。
        com.miniagent.agent.core.AgentStreamSink streamSink = !streaming ? null
                : new com.miniagent.agent.core.AgentStreamSink() {
            @Override public void onThinking(String delta) {
                eventCenter.publish(sessionId, "thinking", delta, streamToken);
            }
            @Override public void onAnswerToken(String delta) {
                eventCenter.publish(sessionId, "token", delta, streamToken);
            }
            @Override public void onAnswerReset() {
                eventCenter.publish(sessionId, "seal", "", streamToken);
            }
            @Override public void onSubGoal(String text, int done, int total) {
                eventCenter.publish(sessionId, "subgoal",
                        Map.of("text", Objects.requireNonNullElse(text, ""), "done", done, "total", total), streamToken);
            }
            @Override public void onContext(int used, int limit) {
                eventCenter.publish(sessionId, "context",
                        "{\"used\":" + used + ",\"limit\":" + limit + "}", streamToken);
            }
        };

        AgentLoop.setCurrentSession(sessionId);
        com.miniagent.agent.core.TokenUsageTracker.setCurrentUserId(userId);
        // 连窗口一起绑定：循环按"配置上限 vs 模型厂商窗口"的较小值决定何时压缩。
        // 不带窗口时，128k 的模型也会按 512k 估算，压缩永远不触发 → 上游 400 → 误报成网络故障。
        com.miniagent.common.model.EffectiveModelContext.set(
                effectiveChat, models.streaming(), models.settings().contextWindowTokens(), models.sendThinking());
        String answer;
        List<ChatMessage> agentMessages = List.of();
        String endReason = "SUCCESS";
        boolean planApprovalRequired = false;
        boolean dagInvoked = false;
        String progressExecutionId = traceRecorder == null ? null : traceRecorder.currentExecutionId();
        try {
            String executionId = Objects.nonNull(traceRecorder)
                    ? traceRecorder.currentExecutionId() : null;
            if (planningRoute == null || !planningRoute.resolved() || planningRoute.useDag()) {
                dagInvoked = true;
                PlanningLoop.RunOutcome outcome = planningLoop.runWithOutcome(
                        effectiveChat, systemPrompt, userMessage, multimodalMsg,
                        history, taskPlan, sessionId, run.fencingToken(), executionId,
                        streamSink, planningRoute);
                answer = outcome.answer();
                agentMessages = outcome.agentMessages();
                endReason = outcome.reason();
                planApprovalRequired = "PLAN_APPROVAL_REQUIRED".equals(outcome.reason());
                if (planApprovalRequired && progressEmitter != null) {
                    eventCenter.publish(sessionId, "plan_approval",
                            Map.of("required", true, "reason", outcome.reason()), streamToken);
                }
                runStatus = planningStatus(outcome);
            } else {
                AgentLoop.LoopOutcome outcome = hasMedia
                        ? agentLoop.runWithMultimodalOutcome(effectiveChat, systemPrompt, multimodalMsg,
                                history, maxIterations(), taskPlan, streamSink)
                        : agentLoop.runOutcome(effectiveChat, systemPrompt, userMessage, history,
                                maxIterations(), taskPlan, streamSink);
                answer = outcome == null ? "" : outcome.text();
                agentMessages = outcome == null ? List.of() : outcome.messages();
                endReason = outcome == null ? "MISSING_LOOP_OUTCOME"
                        : StringUtils.defaultIfBlank(outcome.endReason(), "UNKNOWN_LOOP_OUTCOME");
                runStatus = loopStatus(outcome);
            }
            if (executionControl.isCancelled(sessionId)) {
                runStatus = RunStatus.CANCELED;
                endReason = "CANCELLED";
            }
        } catch (ModelCallControl.StoppedException stopped) {
            // Routing and compilation run outside AgentLoop, but must share its
            // persisted terminal status and SSE contract when a model wait stops.
            boolean cancelled = stopped.reason() == ExecutionControl.StopReason.CANCELLED;
            runStatus = cancelled ? RunStatus.CANCELED : RunStatus.FAILURE;
            endReason = stopped.reason() == ExecutionControl.StopReason.NONE
                    ? "EXECUTION_STOPPED" : stopped.reason().name();
            answer = switch (stopped.reason()) {
                case CANCELLED -> "任务已取消。";
                case DEADLINE_EXCEEDED -> "任务已达到执行时限，已停止后续操作。已取得的进度已保留。";
                case TOOL_BUDGET_EXCEEDED -> "任务已达到工具调用上限，已停止后续操作。";
                case TENANT_QUOTA_EXCEEDED -> "任务已达到可用配额，已停止后续操作。";
                default -> "任务已停止，尚未完成。";
            };
        } finally {
            PermissionContext.clear();
            AgentLoop.clearCurrentModels();
            AgentLoop.clearCurrentSession();
        }

        // A resumed DAG retains its original execution identity while this reply
        // has a new trace identity. Review APIs must address the DAG, not the turn.
        if (dagInvoked && plannerStates != null) {
            try {
                progressExecutionId = plannerStates.get(sessionId)
                        .map(com.miniagent.agent.planner.StateSnapshot::executionId)
                        .filter(StringUtils::isNotBlank).orElse(progressExecutionId);
            } catch (RuntimeException projectionFailure) {
                log.warn("Cannot resolve task progress execution identity session={}", sessionId, projectionFailure);
            }
        }

        // A blank `end` event is rendered as a successful completion by the chat UI.
        // Preserve a visible, persisted assistant response instead of silently ending
        // the turn with an empty bubble. A waiting/approval turn is handled separately.
        if (StringUtils.isBlank(answer)
                && runStatus != RunStatus.WAITING
                && runStatus != RunStatus.CANCELED
                && !planApprovalRequired) {
            answer = ensureFinalAnswer(answer);
            runStatus = RunStatus.FAILURE;
            endReason = "EMPTY_FINAL_ANSWER";
            log.warn("Agent 返回空最终答复，已写入兜底提示并标记未完成: session={}", sessionId);
        }

        if (continuationBinding == null && hasMedia) {
            memory.add(multimodalMsg);
        } else if (continuationBinding == null) {
            memory.add(UserMessage.from(userMessage));
        }
        if (runStatus == RunStatus.FAILURE) {
            answer = com.miniagent.agent.core.UserFacingFailure.summarize(answer,
                    AgentLoop.OUTCOME_UNKNOWN.equals(endReason)
                            ? "操作结果尚未确认，已停止自动重试。请先核验实际状态。"
                            : "本次任务未完成，请查看执行日志中的失败步骤。");
        }
        TaskProgressSnapshot progress = TaskProgressSnapshot.capture(
                progressExecutionId, loaded.taskId(), runStatus.name(), endReason,
                taskTodoStore == null ? List.of() : taskTodoStore.get(sessionId),
                taskTodoStore == null ? null : taskTodoStore.progressContext(sessionId));
        if (continuationBinding != null) {
            // The inner executor has released its model ThreadLocals. Restore the
            // exact originating model context while encoding opaque tool reasoning.
            try (var model = com.miniagent.common.model.EffectiveModelContext.bind(
                    effectiveChat, models.streaming(), models.settings().contextWindowTokens(), models.sendThinking())) {
                taskContinuations.complete(continuationBinding, answer, progress, agentMessages);
            }
            // Replace the cached waiting answer as well as the durable answer;
            // confirmation is not a new user turn in either history representation.
            List<ChatMessage> previous = new ArrayList<>(memory.messages());
            for (int i = previous.size() - 1; i >= 0; i--) {
                if (previous.get(i) instanceof AiMessage ai
                        && Objects.equals(ai.text(), continuationBinding.expectedAnswer())) {
                    previous.set(i, AiMessage.from(answer));
                    memory.clear(); previous.forEach(memory::add);
                    break;
                }
            }
            return new AgentResult(answer, runStatus, endReason, loaded.taskId(), progressExecutionId);
        }
        memory.add(AiMessage.from(answer));

        ChatTask task = new ChatTask();
        task.setUserId(userId);
        task.setSessionId(sessionId);
        task.setQuestion(displayQuestion);
        task.setAnswer(answer);
        task.setTaskProgressJson(progress.toJson());
        if (!allSavedPaths.isEmpty()) {
            task.setImages(String.join(",", allSavedPaths));
        }
        chatTaskRepository.save(task);
        persistTurn(userId, sessionId,
                StringUtils.isNotBlank(userMessage) ? userMessage : displayQuestion,
                answer,
                memoryMediaPaths.isEmpty() ? null : memoryMediaPaths,
                agentMessages);
        return new AgentResult(answer, runStatus, endReason, loaded.taskId(),
                Objects.requireNonNullElse(progressExecutionId, ""));
        }
        } catch (Exception e) {
            runStatus = RunStatus.FAILURE;
            if (Objects.nonNull(traceRecorder)) {
                traceRecorder.recordError(sessionId, 0, e.getMessage());
            }
            throw e;
        } finally {
            // 权限上下文在这里提前绑定过，任何在进入内层 try 之前抛出的异常都要清掉，
            // 否则线程复用时会带着上一个会话的模式去找下一个会话要授权。
            PermissionContext.clear();
            com.miniagent.agent.core.TokenUsageTracker.clearCurrentUserId();
            com.miniagent.common.model.EffectiveModelContext.clear();
            if (Objects.nonNull(traceRecorder) && traceRecorder.isActive()) {
                traceRecorder.endExecution(runStatus.name());
            }
        }
    }

    static String ensureFinalAnswer(String answer) {
        return StringUtils.isNotBlank(answer)
                ? answer
                : "任务已结束，但智能体没有生成最终回复。请查看右侧任务详情中的执行记录和已生成文件。";
    }

    // =========================================================================
    // SSE 流式对话
    // =========================================================================

    /**
     * 统一多模态 SSE 入口：文字 + 图片 + 已上传音视频。
     */
    public SseEmitter chatStreamMultimodal(Long userId, String sessionId, String userMessage,
                                           String displayMessage,
                                           List<String> imageDataUrls, List<FileAttachment> files,
                                           List<MediaRef> mediaRefs, List<FileRef> fileRefs,
                                           String role) {
        List<FileAttachment> fileAttachments =
            Optional.ofNullable(files).orElseGet(List::of).stream()
                .filter(f -> Objects.nonNull(f) && StringUtils.isNotBlank(f.getBase64()))
                .toList();
        if (!fileAttachments.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            if (StringUtils.isNotBlank(userMessage)) {
                sb.append(userMessage);
            }
            for (var file : fileAttachments) {
                String extracted = fileContentExtractor.extract(file.getFilename(), file.getMimeType(), file.getBase64());
                sb.append("\n\n--- 文件: ").append(file.getFilename()).append(" ---\n");
                sb.append(extracted);
                sb.append("\n--- 文件结束 ---");
            }
            userMessage = sb.toString();
        }

        List<String> images = Optional.ofNullable(imageDataUrls).orElseGet(List::of).stream()
                .filter(StringUtils::isNotBlank).toList();
        List<MediaRef> media = Optional.ofNullable(mediaRefs).orElseGet(List::of).stream()
                .filter(r -> Objects.nonNull(r) && StringUtils.isNotBlank(r.getFilePath()))
                .toList();
        List<FileRef> uploadedFiles = Optional.ofNullable(fileRefs).orElseGet(List::of).stream()
                .filter(r -> Objects.nonNull(r) && StringUtils.isNotBlank(r.getFilePath()))
                .toList();
        if (StringUtils.isBlank(userMessage) && images.isEmpty() && media.isEmpty()
                && uploadedFiles.isEmpty()) {
            return streamingService.createErrorEmitter("error", MessageConstants.CHAT_MULTIMODAL_EMPTY);
        }

        String sid = StringUtils.isBlank(sessionId)
                ? UUID.randomUUID().toString().substring(0, 8)
                : sessionId.trim();
        final String finalSid = sid;
        final String finalUserMessage = userMessage;
        final String finalDisplayMessage = Objects.requireNonNullElse(displayMessage, "");
        final String finalRole = role;
        final List<String> finalImages = images;
        final List<MediaRef> finalMedia = media;
        final List<FileRef> finalFileRefs = uploadedFiles;

        // The distributed task lock must be acquired before opening/broadcasting
        // a channel. A losing replica must not replace the accepted run's stream.
        final PreparedRun prepared;
        try {
            prepared = prepareRun(userId, finalSid);
        } catch (Exception e) {
            if (e instanceof TenantQuotaExceededException quotaExceeded) {
                // This decision happens before an emitter is opened; let MVC map it
                // to HTTP 429 + Retry-After instead of returning a successful SSE 200.
                throw quotaExceeded;
            }
            return streamingService.createErrorEmitter("error", exceptionDetail(e));
        }
        final ChatStreamingService.StreamStart stream;
        try {
            stream = streamingService.tryCreateStreamForAcceptedRun(finalSid,
                    Optional.ofNullable(finalUserMessage).orElse(""), userId);
        } catch (Exception e) {
            taskRunService.markFailed(prepared.handle(), exceptionDetail(e));
            executionControl.finish(finalSid, prepared.handle().fencingToken());
            return streamingService.createErrorEmitter("error", exceptionDetail(e));
        }
        if (!stream.accepted()) {
            taskRunService.markFailed(prepared.handle(), "SSE channel already reserved");
            executionControl.finish(finalSid, prepared.handle().fencingToken());
            return stream.emitter();
        }
        return dispatchAcceptedStream(userId, finalSid, finalUserMessage, finalDisplayMessage,
                finalImages, finalMedia, finalFileRefs, finalRole, prepared, stream, null, null);
    }

    /** A control action against a fenced DAG, never a synthetic chat message. */
    public SseEmitter confirmAndContinue(Long userId, String sessionId, int todoId,
                                        String executionId, long version) {
        return confirmAndContinue(userId, sessionId, todoId, executionId, version, null, null);
    }

    public SseEmitter confirmAndContinue(Long userId, String sessionId, int todoId,
                                        String executionId, long version, String nodeId, Long planVersion) {
        if (todoId <= 0 || StringUtils.isBlank(executionId) || version < 0)
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "任务确认参数不完整。");
        if ((nodeId != null || planVersion != null)
                && (StringUtils.isBlank(nodeId) || planVersion == null || planVersion <= 0))
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "节点 ID 和计划版本必须同时提供。");
        PreparedRun prepared;
        try { prepared = prepareRun(userId, sessionId); }
        catch (IllegalStateException busy) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, "任务正在运行，请勿重复确认。", busy);
        }
        ChatStreamingService.StreamStart stream = null;
        try (var owner = OwnerContext.bind(new OwnerContext(userId, String.valueOf(prepared.tenantId())));
             var run = TaskExecutionContext.bindRun(prepared.handle().fencingToken())) {
            StateSnapshot snapshot = plannerStates.get(sessionId).orElseThrow(() ->
                    new IllegalStateException("原任务已不存在，请刷新任务状态。"));
            if (!executionId.equals(snapshot.executionId())) {
                log.warn("任务确认拒绝 reason=STALE_EXECUTION session={} requestedExecution={} currentExecution={} requestedVersion={} currentVersion={}",
                        sessionId, executionId, snapshot.executionId(), version, snapshot.version());
                throw new IllegalStateException("原任务执行已变化，请刷新任务卡后重新确认。");
            }
            if (snapshot.version() != version) {
                log.warn("任务确认拒绝 reason=STALE_VERSION session={} execution={} requestedVersion={} currentVersion={}",
                        sessionId, executionId, version, snapshot.version());
                throw new IllegalStateException("任务状态版本已变化，请刷新任务卡后重新确认。");
            }
            if (nodeId != null && (snapshot.planVersion() != planVersion
                    || !nodeId.equals(todoProjector.nodeIdFor(snapshot.graph(), todoId)))) {
                log.warn("任务确认拒绝 reason=STALE_NODE session={} execution={} todo={} requestedNode={} requestedPlan={} currentNode={} currentPlan={}",
                        sessionId, executionId, todoId, nodeId, planVersion,
                        todoProjector.nodeIdFor(snapshot.graph(), todoId), snapshot.planVersion());
                throw new IllegalStateException("待确认步骤或计划已变化，请查看最新步骤后重新确认。");
            }
            var binding = taskContinuations.prepare(userId, sessionId, executionId);
            if (binding == null || binding.taskId() != contextLoader.currentTaskId(sessionId))
                throw new IllegalStateException("原任务卡与当前执行不匹配，请刷新任务状态。");
            var graph = todoProjector.confirmByTodoId(snapshot.graph(), todoId);
            if (graph == snapshot.graph())
                throw new IllegalStateException("该步骤已被确认或不在等待确认状态。");
            stream = streamingService.tryCreateStreamForAcceptedRun(sessionId, "", userId);
            if (!stream.accepted()) throw new IllegalStateException("该会话已有任务在运行。");
            if (!taskRunService.renewSessionLock(sessionId, prepared.handle().fencingToken()))
                throw new IllegalStateException("任务启动租约已失效，请重新确认。");
            Map<String, Object> execution = new LinkedHashMap<>(snapshot.execution());
            Object waitValue = execution.get(PlanningLoop.EXECUTION_HUMAN_WAIT);
            if (waitValue instanceof Map<?, ?> wait && wait.get("taskIds") instanceof List<?> waiting) {
                String confirmedNode = todoProjector.nodeIdFor(snapshot.graph(), todoId);
                List<?> remaining = waiting.stream().filter(node -> !confirmedNode.equals(node)).toList();
                if (remaining.isEmpty()) {
                    execution.remove(PlanningLoop.EXECUTION_HUMAN_WAIT);
                    execution.remove("recoveryBudgetBlocked");
                } else {
                    Map<String, Object> remainingWait = new LinkedHashMap<>();
                    wait.forEach((key, value) -> remainingWait.put(key.toString(), value));
                    remainingWait.put("taskIds", remaining);
                    execution.put(PlanningLoop.EXECUTION_HUMAN_WAIT, remainingWait);
                }
            }
            StateSnapshot confirmed = plannerStates.commit(sessionId, version,
                    snapshot.withGraph(graph).withExecution(execution));
            todoProjector.project(sessionId, confirmed);
            return dispatchAcceptedStream(userId, sessionId, snapshot.goal().objective(), binding.question(),
                    List.of(), List.of(), List.of(), null, prepared, stream, binding, snapshot);
        } catch (RuntimeException rejected) {
            taskRunService.markFailed(prepared.handle(), "CONFIRM_CONTINUATION_REJECTED");
            executionControl.finish(sessionId, prepared.handle().fencingToken());
            if (stream != null && stream.accepted()) {
                streamingService.getEventCenter().error(sessionId, exceptionDetail(rejected), stream.runToken());
                streamingService.markIdle(sessionId);
            }
            if (rejected instanceof org.springframework.web.server.ResponseStatusException) throw rejected;
            if (rejected instanceof com.miniagent.agent.planner.PlannerStateStore.VersionConflictException) {
                log.warn("任务确认拒绝 reason=CAS_CONFLICT session={} execution={} requestedVersion={}",
                        sessionId, executionId, version);
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT, "确认期间任务状态已变化，请刷新任务卡后重新确认。", rejected);
            }
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, exceptionDetail(rejected), rejected);
        }
    }

    /** Shared admitted-run worker lifecycle for both chat requests and typed controls. */
    private SseEmitter dispatchAcceptedStream(Long userId, String finalSid, String finalUserMessage,
            String finalDisplayMessage, List<String> finalImages, List<MediaRef> finalMedia,
            List<FileRef> finalFileRefs, String finalRole, PreparedRun prepared,
            ChatStreamingService.StreamStart stream, ConversationTaskContinuationService.Binding binding,
            StateSnapshot beforeConfirmation) {
        SseEmitter emitter = stream.emitter();

        try {
        CompletableFuture.runAsync(() -> {
            try (var continuation = GoalContinuationContext.bind(binding == null ? null
                    : new GoalContinuationContext.Continuation(binding.executionId(), binding.taskId(),
                            "user:" + prepared.handle().fencingToken(), "NODE_CONFIRMED", false))) {
                if (StringUtils.isNotBlank(finalRole)) {
                    RoleContext.setRole(finalRole);
                }
                AgentResult result = executeAgentWithProgress(
                        userId, finalSid, finalUserMessage, finalDisplayMessage,
                        emitter, finalImages, finalMedia,
                        finalFileRefs, prepared, stream.runToken(), binding);
                streamingService.markCompleting(finalSid);
                streamingService.getEventCenter().publish(finalSid, "task_outcome",
                        Map.of("status", result.status().name(), "reason", result.reason(),
                                "executionId", result.executionId(), "taskId", result.taskId()), stream.runToken());
                if (result.status() == RunStatus.FAILURE) {
                    streamingService.getEventCenter().error(finalSid, result.answer(), stream.runToken());
                } else {
                    streamingService.getEventCenter().complete(finalSid, result.answer(), stream.runToken());
                }
            } catch (Exception e) {
                restoreUndispatchedConfirmation(finalSid, beforeConfirmation);
                streamingService.markCompleting(finalSid);
                log.error("Agent SSE worker failed: sessionId={}, runId={}, runToken={}",
                        finalSid, prepared.handle().runId(), stream.runToken(), e);
                streamingService.getEventCenter().error(finalSid,
                        MessageConstants.CHAT_PROCESSING_ERROR + exceptionDetail(e), stream.runToken());
            } finally {
                try {
                    streamingService.markIdle(finalSid);
                } finally {
                    RoleContext.clear();
                }
            }
        }, agentRunExecutor);
        } catch (RuntimeException e) {
            restoreUndispatchedConfirmation(finalSid, beforeConfirmation);
            try {
                taskRunService.markFailed(prepared.handle(), exceptionDetail(e));
            } catch (RuntimeException terminalError) {
                e.addSuppressed(terminalError);
                log.error("Agent worker was rejected and run terminalization failed: session={}", finalSid, terminalError);
            }
            try {
                streamingService.markCompleting(finalSid);
                streamingService.getEventCenter().error(finalSid, exceptionDetail(e), stream.runToken());
            } catch (RuntimeException notificationError) {
                e.addSuppressed(notificationError);
                log.error("Agent worker rejection could not be sent to SSE client: session={}", finalSid, notificationError);
            } finally {
                try {
                    executionControl.finish(finalSid, prepared.handle().fencingToken());
                } finally {
                    streamingService.markIdle(finalSid);
                }
            }
        }

        return emitter;
    }

    /** Undo only our confirmation if the executor never advanced its graph. */
    private void restoreUndispatchedConfirmation(String sessionId, StateSnapshot before) {
        if (before == null) return;
        try {
            StateSnapshot current = plannerStates.get(sessionId).orElse(null);
            if (current == null || !before.executionId().equals(current.executionId())
                    || current.version() != before.version() + 1) return;
            StateSnapshot restored = plannerStates.commit(sessionId, current.version(),
                    current.withGraph(before.graph()).withExecution(before.execution()));
            todoProjector.project(sessionId, restored);
        } catch (RuntimeException concurrentChange) {
            log.warn("无法恢复尚未派发的确认状态，请读取最新任务状态: session={}", sessionId, concurrentChange);
        }
    }
}
