package com.miniagent.config.service;

import com.miniagent.agent.planner.SessionLock;
import com.miniagent.config.entity.AgentTaskRun;
import com.miniagent.config.repository.AgentTaskRunRepository;
import com.miniagent.replica.RedisTaskConcurrency;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.miniagent.config.cloud.TokenEntitlementGate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.Optional;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Duration;

@Service
public class TaskRunService implements SessionLock {

    private static final Logger log = LoggerFactory.getLogger(TaskRunService.class);

    @Autowired
    private AgentTaskRunRepository repository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired(required = false)
    private RedisTaskConcurrency taskConcurrency;
    @Autowired(required = false)
    private TaskAdmissionGuard admissionGuard;
    @Autowired
    private TokenEntitlementGate entitlementGate;
    @Autowired(required = false)
    private UserTokenQuotaService userTokenQuota;
    @Autowired(required = false)
    private TaskRunMetrics taskRunMetrics;
    @Value("${agent.concurrency.max-tasks-per-user:2}")
    private int maxPerUserConfig;
    private int maxPerUser = 2;
    @Value("${agent.replica.run-lock-ttl-seconds:7200}")
    private long runLockTtlSeconds = 7200L;
    @Value("${agent.task-run.orphan-reap-page-size:100}")
    private int orphanReapPageSize = 100;
    @Value("${agent.task-run.orphan-reap-max-pages:4}")
    private int orphanReapMaxPages = 4;
    /** Keyset cursor advances past live runs as well as recovered ones, so a busy first page cannot starve later runs. */
    private long orphanScanAfterId;
    /** 仅 local 模式：本机用户正在运行的任务数 */
    private final ConcurrentHashMap<Long, AtomicInteger> localRunningCount = new ConcurrentHashMap<>();
    /** 仅 local 模式：会话 → fencing token。 */
    private final ConcurrentHashMap<String, String> localSessionLocks = new ConcurrentHashMap<>();

    public record RunHandle(
            Long runId,
            Long userId,
            String sessionId,
            String fencingToken) {
    }

    public record StartResult(RunHandle handle, String error) {
        public boolean accepted() {
            return handle != null;
        }

        static StartResult accepted(RunHandle handle) {
            return new StartResult(handle, null);
        }

        static StartResult rejected(String error) {
            return new StartResult(null, error);
        }
    }

    @PostConstruct
    private void initMaxPerUser() {
        this.maxPerUser = Math.max(1, maxPerUserConfig);
    }

    @PostConstruct
    @Scheduled(fixedDelayString = "${agent.task-run.orphan-reap-ms:30000}")
    public synchronized void recoverOrphanedRuns() {
        int pageSize = Math.max(1, Math.min(500, orphanReapPageSize));
        int maximumPages = Math.max(1, Math.min(20, orphanReapMaxPages));
        int recovered = 0;
        for (int page = 0; page < maximumPages; page++) {
            List<AgentTaskRun> running;
            try {
                running = repository.findStatusAfter(AgentTaskRun.Status.RUNNING,
                        orphanScanAfterId, PageRequest.of(0, pageSize));
            } catch (RuntimeException unavailable) {
                log.warn("Orphan task-run scan deferred afterId={}", orphanScanAfterId, unavailable);
                return;
            }
            if (running.isEmpty()) {
                orphanScanAfterId = 0;
                break;
            }
            for (AgentTaskRun run : running) {
                // Advance even when the lease is live/unknown or a write fails. A later sweep retries it.
                orphanScanAfterId = run.getId();
                try {
                    if (orphanLeaseState(run.getSessionId()) != RedisTaskConcurrency.SessionLeaseState.ABSENT)
                        continue;
                    LocalDateTime now = LocalDateTime.now();
                    int updated = repository.finishIfRunning(run.getId(), AgentTaskRun.Status.RUNNING,
                            AgentTaskRun.Status.INTERRUPTED, now, "Execution lease expired; previous run interrupted");
                    recovered += updated;
                    if (updated == 1) recordTerminalMetric(AgentTaskRun.Status.INTERRUPTED, run.getStartedAt(), now);
                } catch (RuntimeException unavailable) {
                    // Never infer a lost lease from an unavailable authority store or database.
                    log.warn("Orphan task-run recovery deferred runId={} session={}", run.getId(), run.getSessionId(), unavailable);
                }
            }
            if (running.size() < pageSize) {
                orphanScanAfterId = 0;
                break;
            }
        }
        if (recovered > 0) {
            log.warn("Recovered {} orphaned RUNNING task(s) as INTERRUPTED", recovered);
        }
    }

    private RedisTaskConcurrency.SessionLeaseState orphanLeaseState(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return RedisTaskConcurrency.SessionLeaseState.UNKNOWN;
        if (taskConcurrency != null) return taskConcurrency.inspectSessionLease(sessionId);
        return localSessionLocks.containsKey(sessionId)
                ? RedisTaskConcurrency.SessionLeaseState.PRESENT : RedisTaskConcurrency.SessionLeaseState.ABSENT;
    }

    public StartResult tryStart(Long userId, String sessionId) {
        if (userId == null) {
            return StartResult.rejected("Not authenticated");
        }
        if (sessionId != null && isRunning(sessionId)) {
            return StartResult.rejected("该会话已有任务在运行");
        }
        int maxPerUser = userTokenQuota == null ? this.maxPerUser
                : Math.max(1, userTokenQuota.effectiveConcurrentLimit(userId, this.maxPerUser));
        String fencingToken = UUID.randomUUID().toString().replace("-", "");

        if (taskConcurrency != null) {
            RunHandle admission = new RunHandle(null, userId, sessionId, fencingToken);
            try {
                if (!taskConcurrency.tryLockSession(sessionId, fencingToken)) {
                    return StartResult.rejected("该会话已有任务在运行");
                }
                if (!taskConcurrency.tryOccupyUserQuota(
                        userId, sessionId, fencingToken, maxPerUser)) {
                    releaseRedisResources(admission);
                    return StartResult.rejected(
                            "并发任务过多（每用户最多 " + maxPerUser + " 个），请等待当前任务完成");
                }
                String activityRejection = activityRejection(userId, sessionId);
                if (activityRejection != null) {
                    releaseRedisResources(admission);
                    return StartResult.rejected(activityRejection);
                }
                // Admission/status RPCs may return after their lease expired and
                // a replacement was admitted. Validate after those reads before
                // recovering any persisted RUNNING row.
                if (!taskConcurrency.renewSessionLock(sessionId, fencingToken)) {
                    releaseRedisResources(admission);
                    return StartResult.rejected("任务启动租约已失效，请重试");
                }
                interruptPreviousRun(sessionId, "Distributed run lease expired");
                AgentTaskRun run = saveRunning(userId, sessionId);
                return StartResult.accepted(new RunHandle(
                        run.getId(), userId, sessionId, fencingToken));
            } catch (Exception e) {
                // A Redis command can time out after its write succeeded. Clean
                // both token-owned resources even when acquisition was unconfirmed.
                releaseRedisResources(admission);
                log.warn("Task admission failed: user={} session={}", userId, sessionId, e);
                return StartResult.rejected("无法启动任务: " + e.getMessage());
            }
        }

        if (sessionId != null
                && localSessionLocks.putIfAbsent(sessionId, fencingToken) != null) {
            return StartResult.rejected("该会话已有任务在运行");
        }

        AtomicInteger counter = localRunningCount.computeIfAbsent(userId, k -> new AtomicInteger(0));
        while (true) {
            int cur = counter.get();
            if (cur >= maxPerUser) {
                if (sessionId != null) {
                    localSessionLocks.remove(sessionId, fencingToken);
                }
                return StartResult.rejected(
                        "并发任务过多（每用户最多 " + maxPerUser + " 个），请等待当前任务完成");
            }
            if (counter.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        try {
            String activityRejection = activityRejection(userId, sessionId);
            if (activityRejection != null) {
                releaseResources(new RunHandle(null, userId, sessionId, fencingToken));
                return StartResult.rejected(activityRejection);
            }
            // The local token is the live-worker authority. A terminal DB write
            // may have failed after its owner released the token; repair that
            // stale row only after this admission owns both lock and quota.
            if (sessionId != null) {
                interruptPreviousRun(sessionId,
                        "Local run ownership lost; previous worker ended without a terminal state");
            }
            AgentTaskRun run = saveRunning(userId, sessionId);
            return StartResult.accepted(new RunHandle(
                    run.getId(), userId, sessionId, fencingToken));
        } catch (Exception e) {
            counter.decrementAndGet();
            if (sessionId != null) {
                localSessionLocks.remove(sessionId, fencingToken);
            }
            return StartResult.rejected("无法启动任务: " + e.getMessage());
        }
    }

    private String activityRejection(Long userId, String sessionId) {
        if (admissionGuard == null) return null;
        TaskAdmissionGuard.Decision decision;
        try { decision = admissionGuard.check(userId, sessionId); }
        catch (RuntimeException unavailable) { decision = TaskAdmissionGuard.Decision.UNAVAILABLE; }
        if (decision == TaskAdmissionGuard.Decision.ALLOW) return null;
        if (decision == TaskAdmissionGuard.Decision.QUOTA_EXCEEDED) {
            // guard 已经判定超额，这里再取一次文案；gate 有 5 分钟缓存，不会重复打账号服务。
            String reason = entitlementGate == null ? null : entitlementGate.rejectionReason(userId);
            return reason != null ? reason : "今日 token 额度已用完，请明天再试";
        }
        return decision == TaskAdmissionGuard.Decision.BUSY
                ? "上一轮工具操作尚未结束，请稍后重试"
                : "暂时无法确认上一轮执行状态，请稍后重试";
    }

    /**
     * Planner 长任务外环续期会话锁。
     * @return false 表示锁已丢（另一实例可能接手），调用方应中止
     */
    public boolean renewSessionLock(String sessionId, String fencingToken) {
        if (sessionId == null) {
            return true;
        }
        if (fencingToken == null || fencingToken.isBlank()) {
            return false;
        }
        if (taskConcurrency != null) {
            return taskConcurrency.renewSessionLock(sessionId, fencingToken);
        }
        return fencingToken.equals(localSessionLocks.get(sessionId));
    }

    private AgentTaskRun saveRunning(Long userId, String sessionId) {
        AgentTaskRun run = new AgentTaskRun();
        run.setUserId(userId);
        run.setSessionId(sessionId);
        run.setStatus(AgentTaskRun.Status.RUNNING);
        AgentTaskRun saved = repository.save(run);
        recordStartedMetric();
        return saved;
    }

    private void interruptPreviousRun(String sessionId, String reason) {
        repository.findFirstBySessionIdAndStatusOrderByStartedAtDesc(
                        sessionId, AgentTaskRun.Status.RUNNING)
                .ifPresent(run -> {
                    // Its owner may have committed completion after our query.
                    // Compare the persisted status rather than saving a stale entity.
                    LocalDateTime finishedAt = LocalDateTime.now();
                    int updated = repository.finishIfRunning(run.getId(), AgentTaskRun.Status.RUNNING,
                            AgentTaskRun.Status.INTERRUPTED, finishedAt, reason);
                    if (updated == 1)
                        recordTerminalMetric(AgentTaskRun.Status.INTERRUPTED, run.getStartedAt(), finishedAt);
                });
    }

    public void markCompleted(RunHandle run) {
        finish(run, AgentTaskRun.Status.COMPLETED, null);
    }

    public void markFailed(RunHandle run, String error) {
        finish(run, AgentTaskRun.Status.FAILED, error);
    }

    public void markCancelled(RunHandle run, String reason) {
        finish(run, AgentTaskRun.Status.CANCELLED, reason);
    }

    /** This worker has yielded to a human; a later turn may resume the goal. */
    public void markWaiting(RunHandle run, String reason) {
        finish(run, AgentTaskRun.Status.WAITING, reason);
    }

    private void finish(RunHandle run, AgentTaskRun.Status status, String error) {
        if (run == null) {
            return;
        }
        try {
            TransactionTemplate terminalTransaction = new TransactionTemplate(
                    Objects.requireNonNull(transactionManager, "Task terminal transaction manager is required"));
            terminalTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            TerminalTransition transition = terminalTransaction.execute(
                    ignored -> persistTerminal(run, status, error));
            if (transition != null) {
                // execute() returns after commit, so metrics never count a terminal
                // update that was rolled back or lost to a competing CAS.
                recordTerminalMetric(transition.status(), transition.startedAt(), transition.finishedAt());
            }
        } finally {
            // The template includes begin, commit and rollback in this try:
            // failures at any of those stages must release the ended worker.
            releaseResources(run);
        }
    }

    private record TerminalTransition(AgentTaskRun.Status status,
                                      LocalDateTime startedAt, LocalDateTime finishedAt) {}

    private TerminalTransition persistTerminal(RunHandle run, AgentTaskRun.Status status, String error) {
        String detail = error == null || error.length() <= 900
                ? error : error.substring(0, 900);
        AgentTaskRun active = run.runId() == null ? null : repository.findById(run.runId())
                .filter(row -> row.getStatus() == AgentTaskRun.Status.RUNNING).orElse(null);
        LocalDateTime finishedAt = LocalDateTime.now();
        int updated = repository.finishIfRunning(
                run.runId(), AgentTaskRun.Status.RUNNING, status, finishedAt, detail);
        if (updated == 0) {
            log.warn("Ignored stale terminal transition runId={} session={} status={}",
                    run.runId(), run.sessionId(), status);
            return null;
        }
        return new TerminalTransition(status, active == null ? null : active.getStartedAt(), finishedAt);
    }

    private void recordStartedMetric() {
        if (taskRunMetrics == null) return;
        try {
            taskRunMetrics.started();
        } catch (RuntimeException failure) {
            log.warn("Could not record task-run start metric", failure);
        }
    }

    private void recordTerminalMetric(AgentTaskRun.Status status,
                                     LocalDateTime startedAt, LocalDateTime finishedAt) {
        if (taskRunMetrics == null) return;
        try {
            taskRunMetrics.terminal(status, startedAt, finishedAt);
        } catch (RuntimeException failure) {
            log.warn("Could not record task-run terminal metric status={}", status, failure);
        }
    }

    private void releaseResources(RunHandle run) {
        if (taskConcurrency != null) {
            releaseRedisResources(run);
            return;
        }
        boolean owned = run.sessionId() == null
                || localSessionLocks.remove(run.sessionId(), run.fencingToken());
        if (owned && run.userId() != null) {
            AtomicInteger c = localRunningCount.get(run.userId());
            if (c != null) {
                c.updateAndGet(v -> Math.max(0, v - 1));
            }
        }
    }

    /** Redis expiry is the final fallback; cleanup must not roll back the DB terminal state. */
    private void releaseRedisResources(RunHandle run) {
        if (run.sessionId() != null) {
            try {
                taskConcurrency.unlockSession(run.sessionId(), run.fencingToken());
            } catch (RuntimeException e) {
                log.warn("Failed to release task session lock; lease will expire: runId={} session={}",
                        run.runId(), run.sessionId(), e);
            }
        }
        if (run.userId() != null) {
            try {
                taskConcurrency.releaseUserQuota(run.userId(), run.sessionId(), run.fencingToken());
            } catch (RuntimeException e) {
                log.warn("Failed to release task user quota; lease will expire: runId={} session={} user={}",
                        run.runId(), run.sessionId(), run.userId(), e);
            }
        }
    }

    public boolean isRunning(String sessionId) {
        if (taskConcurrency != null) {
            return taskConcurrency.isSessionLocked(sessionId);
        }
        return sessionId != null && localSessionLocks.containsKey(sessionId);
    }

    /**
     * Returns the fencing token of the run currently owning a session.
     *
     * <p>Cancellation and other execution signals must be scoped to this
     * token.  In Redis mode the durable lock is authoritative across replicas;
     * in local mode the compare-and-remove map is authoritative.</p>
     */
    public Optional<String> activeRunToken(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        if (taskConcurrency != null) {
            return taskConcurrency.currentSessionToken(sessionId);
        }
        return Optional.ofNullable(localSessionLocks.get(sessionId))
                .filter(token -> !token.isBlank());
    }

    /** Lifetime used by the run-lock renewer in Redis and local configurations. */
    public long runLockTtlMillis() {
        if (taskConcurrency != null) return taskConcurrency.runLockTtlMillis();
        return Duration.ofSeconds(Math.max(1L, runLockTtlSeconds)).toMillis();
    }
}
