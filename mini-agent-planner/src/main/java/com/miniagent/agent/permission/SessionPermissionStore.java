package com.miniagent.agent.permission;

import com.miniagent.common.event.SessionEvictedEvent;
import com.miniagent.common.permission.ExecPolicy;
import com.miniagent.agent.tool.RegistrationIdentity;
import com.miniagent.common.context.OwnerContext;
import jakarta.annotation.PostConstruct;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.UUID;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * 按 sessionId 保存权限模式、Plan 批准状态、带参数摘要和过期时间的 Ask 授权、
 * 用户显式点选的「本会话始终允许」工具集合、待办确认策略，
 * 以及 exec_command 策略的会话级覆盖。
 */
@Component
public class SessionPermissionStore {

    /**
     * @param execPolicyOverride exec_command 策略的会话级覆盖。
     *        {@code null} 表示"跟随全局默认"（{@code agent.tools.exec-policy}）——
     *        刻意用 null 而不是预先填一个具体档位，
     *        否则全局默认改了、已有会话不会跟着变，排查起来很容易误判成"配置没生效"。
     */
    public record SessionPerm(
            PermissionMode mode,
            boolean planApproved,
            Set<String> askGrantedTools,
            Map<String, AskGrant> askGrants,
            ConfirmPolicy confirmPolicy,
            ExecPolicy execPolicyOverride,
            Set<String> alwaysAllowedTools
    ) {
        /** Compatibility constructor for callers compiled against the old set-only state. */
        public SessionPerm(
                PermissionMode mode,
                boolean planApproved,
                Set<String> askGrantedTools,
                ConfirmPolicy confirmPolicy,
                ExecPolicy execPolicyOverride) {
            this(mode, planApproved, askGrantedTools, Map.of(), confirmPolicy,
                    execPolicyOverride, Set.of());
        }

        /** Compatibility constructor for the pre-always state (askGrants, no always set). */
        public SessionPerm(
                PermissionMode mode,
                boolean planApproved,
                Set<String> askGrantedTools,
                Map<String, AskGrant> askGrants,
                ConfirmPolicy confirmPolicy,
                ExecPolicy execPolicyOverride) {
            this(mode, planApproved, askGrantedTools, askGrants, confirmPolicy,
                    execPolicyOverride, Set.of());
        }

        public SessionPerm {
            askGrantedTools = askGrantedTools == null
                    ? Set.of()
                    : Set.copyOf(askGrantedTools);
            askGrants = askGrants == null ? Map.of() : Map.copyOf(askGrants);
            alwaysAllowedTools = alwaysAllowedTools == null
                    ? Set.of()
                    : Set.copyOf(alwaysAllowedTools);
        }
    }

    private record Cached(SessionPerm permission, long version) {
    }

    private static final int MAX_CAS_ATTEMPTS = 5;
    private static final int MAX_PENDING_ASK_GRANTS = 4096;
    private static final int MAX_APPROVED_ASK_GRANTS = 4096;
    private static final long LEGACY_GRANT_TTL_MILLIS =
            TimeUnit.MINUTES.toMillis(5);

    private final ConcurrentHashMap<String, Cached> bySession =
            new ConcurrentHashMap<>();
    /** Local compatibility state; production shared approvals retain only a live original waiter. */
    private final ConcurrentHashMap<String, AskGrant> pendingAskGrants =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ApprovedAsk> approvedAskWaiters =
            new ConcurrentHashMap<>();
    private final SessionPermissionPersistence persistence;
    @Autowired(required = false)
    private SharedAskPersistence sharedAsks;
    @Autowired(required = false)
    private ToolRiskPolicy toolRisk = new ToolRiskPolicy();
    private static final long WAITER_LEASE_MILLIS = TimeUnit.SECONDS.toMillis(15);
    private final ConcurrentHashMap<String, String> sharedWaiters = new ConcurrentHashMap<>();
    private record StandingKey(String session, String tool, OwnerContext owner) { }
    private record PendingStanding(OwnerContext owner, long epoch) { }
    /** Local-mode approval and revocation use the same monitor as pending waiters. */
    private final Map<StandingKey, Long> localStandingEpochs = new HashMap<>();
    private final Map<StandingKey, RegistrationIdentity> localStanding = new HashMap<>();
    private final Map<String, PendingStanding> localPendingStanding = new HashMap<>();

    public record ApprovedAsk(AskGrant grant, boolean resumeAttached, boolean approved,
                              SharedAskPersistence.DecisionSource source) {
        public ApprovedAsk(AskGrant grant, boolean resumeAttached, boolean approved) {
            this(grant, resumeAttached, approved, SharedAskPersistence.DecisionSource.NONE);
        }
    }

    public SessionPermissionStore() {
        this(null);
    }

    @Autowired
    public SessionPermissionStore(
            @Autowired(required = false)
            SessionPermissionPersistence persistence) {
        this.persistence = persistence;
    }

    /** Explicit construction for replicas/tests; the existing constructors remain compatible. */
    public SessionPermissionStore(SessionPermissionPersistence permissions, SharedAskPersistence asks) {
        this.persistence = permissions;
        this.sharedAsks = asks;
    }

    @PostConstruct
    void bindToContext() {
        PermissionContext.bindStore(this);
    }

    private static SessionPerm defaults() {
        return new SessionPerm(
                PermissionMode.DEFAULT, false,
                Set.of(), Map.of(), ConfirmPolicy.DANGEROUS, null, Set.of());
    }

    public SessionPerm get(String sessionId) {
        return get(sessionId, OwnerContext.capture());
    }

    public SessionPerm get(String sessionId, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId)) {
            return defaults();
        }
        if (persistence == null) {
            return bySession.computeIfAbsent(
                    sessionId, sid -> new Cached(defaults(), 0L))
                    .permission();
        }
        SessionPermissionPersistence.State state =
                persistence.loadOrCreate(sessionId, owner);
        return cache(sessionId, state).permission();
    }

    private Cached cache(
            String sessionId, SessionPermissionPersistence.State state) {
        return bySession.compute(sessionId, (key, current) -> {
            if (current != null && current.version() == state.version()) {
                return current;
            }
            return new Cached(fromState(state), state.version());
        });
    }

    private SessionPerm fromState(SessionPermissionPersistence.State state) {
        ExecPolicy execPolicy = null;
        if (StringUtils.isNotBlank(state.execPolicyOverride())) {
            execPolicy = ExecPolicy.parse(state.execPolicyOverride());
            if (execPolicy == null) {
                throw new IllegalStateException(
                        "Invalid persisted exec policy: "
                                + state.execPolicyOverride());
            }
        }
        return new SessionPerm(
                PermissionMode.from(state.mode()),
                state.planApproved(),
                state.askGrantedTools(),
                state.askGrants(),
                ConfirmPolicy.from(state.confirmPolicy()),
                execPolicy,
                state.alwaysAllowedTools());
    }

    private SessionPermissionPersistence.State toState(
            SessionPerm permission, long version) {
        return new SessionPermissionPersistence.State(
                permission.mode().wireName(),
                permission.planApproved(),
                permission.askGrantedTools(),
                permission.askGrants(),
                permission.confirmPolicy().wireName(),
                Optional.ofNullable(permission.execPolicyOverride())
                        .map(ExecPolicy::wireName)
                        .orElse(null),
                permission.alwaysAllowedTools(),
                version);
    }

    private void update(
            String sessionId, UnaryOperator<SessionPerm> mutation) {
        update(sessionId, OwnerContext.capture(), mutation);
    }

    private void update(
            String sessionId, OwnerContext owner, UnaryOperator<SessionPerm> mutation) {
        if (persistence == null) {
            bySession.compute(sessionId, (key, current) -> {
                Cached base = current == null
                        ? new Cached(defaults(), 0L)
                        : current;
                SessionPerm next = mutation.apply(base.permission());
                return new Cached(next, base.version() + 1L);
            });
            return;
        }
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            SessionPermissionPersistence.State expected =
                    persistence.loadOrCreate(sessionId, owner);
            SessionPerm nextPermission = mutation.apply(fromState(expected));
            SessionPermissionPersistence.State next =
                    toState(nextPermission, expected.version() + 1L);
            if (persistence.compareAndSet(sessionId, expected, next, owner)) {
                cache(sessionId, next);
                return;
            }
        }
        throw new IllegalStateException(
                "Permission CAS conflict after " + MAX_CAS_ATTEMPTS
                        + " attempts for session " + sessionId);
    }

    public PermissionMode getMode(String sessionId) {
        return get(sessionId).mode();
    }

    public ConfirmPolicy getConfirmPolicy(String sessionId) {
        ConfirmPolicy p = get(sessionId).confirmPolicy();
        return p == null ? ConfirmPolicy.DANGEROUS : p;
    }

    public void setMode(String sessionId, PermissionMode mode) {
        if (StringUtils.isBlank(sessionId) || Objects.isNull(mode)) {
            return;
        }
        update(sessionId, old -> {
            Set<String> grants = old.askGrantedTools();
            boolean approved = mode == PermissionMode.PLAN
                    ? old.planApproved()
                    : true;
            if (mode == PermissionMode.PLAN
                    && old.mode() != PermissionMode.PLAN) {
                approved = false;
            }
            ConfirmPolicy policy = old.confirmPolicy() == null
                    ? ConfirmPolicy.DANGEROUS
                    : old.confirmPolicy();
            return new SessionPerm(
                    mode,
                    approved,
                    grants,
                    old.askGrants(),
                    policy,
                    old.execPolicyOverride(),
                    old.alwaysAllowedTools());
        });
    }

    public void setConfirmPolicy(String sessionId, ConfirmPolicy policy) {
        if (StringUtils.isBlank(sessionId) || Objects.isNull(policy)) {
            return;
        }
        update(sessionId, base -> {
            return new SessionPerm(
                    base.mode(), base.planApproved(), base.askGrantedTools(),
                    base.askGrants(), policy,
                    base.execPolicyOverride(), base.alwaysAllowedTools());
        });
    }

    /**
     * 设置 exec_command 策略的会话级覆盖。传 {@code null} 表示清除覆盖、改为跟随全局默认。
     *
     * <p>与 {@link #setMode} 里的 planApproved 处理不同：切换策略时**不动** askGrantedTools。
     * 理由是收紧档位（ALLOW→ASK）时，之前批准过的命令不该被"记忆"成永久放行 ——
     * 所以这里顺手把 exec_command 的 grant 撤掉。
     */
    public void setExecPolicyOverride(String sessionId, ExecPolicy policy) {
        if (StringUtils.isBlank(sessionId)) {
            return;
        }
        update(sessionId, base -> {
            Set<String> grants = new HashSet<>(base.askGrantedTools());
            Map<String, AskGrant> askGrants = new HashMap<>(base.askGrants());
            if (policy != ExecPolicy.ALLOW) {
                // 收紧：丢掉旧的 exec 批准，逼它重新问一次
                grants.remove(PermissionPolicy.EXEC_TOOL);
                askGrants.values().removeIf(g -> PermissionPolicy.EXEC_TOOL.equals(g.toolName()));
            }
            return new SessionPerm(
                    base.mode(), base.planApproved(), grants, askGrants,
                    base.confirmPolicy(), policy, base.alwaysAllowedTools());
        });
    }

    /** 会话级覆盖；{@code null} 表示跟随全局默认。 */
    public ExecPolicy getExecPolicyOverride(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            return null;
        }
        return get(sessionId).execPolicyOverride();
    }

    /** 用户批准 Plan：保持 plan 模式但打开放行写工具；或切回 default */
    public void approvePlan(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            return;
        }
        update(sessionId, old -> {
            PermissionMode mode = old.mode();
            Set<String> grants = old.askGrantedTools();
            ConfirmPolicy policy = old.confirmPolicy() == null
                    ? ConfirmPolicy.DANGEROUS
                    : old.confirmPolicy();
            if (mode != PermissionMode.PLAN) {
                mode = PermissionMode.DEFAULT;
            }
            return new SessionPerm(
                    mode,
                    true,
                    grants,
                    old.askGrants(),
                    policy,
                    old.execPolicyOverride(),
                    old.alwaysAllowedTools());
        });
    }

    public boolean isPlanApproved(String sessionId) {
        SessionPerm p = get(sessionId);
        if (p.mode() != PermissionMode.PLAN) {
            return true;
        }
        return p.planApproved();
    }

    public void grantAskTool(String sessionId, String toolName) {
        if (Objects.isNull(sessionId) || StringUtils.isBlank(toolName)) {
            return;
        }
        // Legacy callers do not provide an approval token or arguments. Keep
        // the old method source-compatible, but bind it to the only legacy
        // argument shape ({}) and a short TTL. The execution pipeline never
        // treats the old tool-name set as an authorization.
        String token = newToken();
        AskGrant grant = new AskGrant(token, toolName.trim(),
                argumentDigest(toolName.trim(), "{}"),
                System.currentTimeMillis() + LEGACY_GRANT_TTL_MILLIS);
        update(sessionId, old -> {
            Set<String> grants = new HashSet<>(old.askGrantedTools());
            grants.add(toolName.trim());
            Map<String, AskGrant> askGrants = new HashMap<>(old.askGrants());
            askGrants.put(token, grant);
            return new SessionPerm(
                    old.mode(),
                    old.planApproved(),
                    grants,
                    askGrants,
                    old.confirmPolicy(),
                    old.execPolicyOverride(),
                    old.alwaysAllowedTools());
        });
    }

    /**
     * Issues an opaque, short-lived token for the exact invocation shown to
     * the user. It remains pending until {@link #grantAskToken} is called.
     *
     * <p>Pending token 和它的 waiter 状态必须在同一把锁里建立。拆成两次独立 put 的话，
     * 执行线程可能正好落在两次 put 中间：{@code attachAskResume} 看不到 waiter，
     * 这次调用就被静默降级成「不等待」，用户点批准时也不存在可唤醒的调用点 ——
     * 表现正是「已经批了还在弹」。所以这里从查重、清理、限容到写入全部收进
     * {@code synchronized (approvedAskWaiters)}。</p>
     */
    public AskGrant issueAskGrant(String sessionId, String toolName,
                                  String arguments, long ttlMillis) {
        return issueAskGrant(sessionId, toolName, arguments, ttlMillis, null);
    }

    public AskGrant issueAskGrant(String sessionId, String toolName,
                                  String arguments, long ttlMillis, RegistrationIdentity identity) {
        return issueAskGrant(sessionId, toolName, arguments, ttlMillis, identity, OwnerContext.capture());
    }

    public AskGrant issueAskGrant(String sessionId, String toolName,
                                  String arguments, long ttlMillis, RegistrationIdentity identity, OwnerContext owner) {
        long now = System.currentTimeMillis();
        long ttl = Math.max(1_000L, ttlMillis);
        return issueAskGrantUntil(sessionId, toolName, arguments,
                now > Long.MAX_VALUE - ttl ? Long.MAX_VALUE : now + ttl, identity, owner);
    }

    /** Absolute upper bound, including deadlines shorter than the normal one-second TTL floor. */
    public AskGrant issueAskGrantUntil(String sessionId, String toolName,
                                      String arguments, long expiresAtEpochMillis) {
        return issueAskGrantUntil(sessionId, toolName, arguments, expiresAtEpochMillis, null);
    }

    public AskGrant issueAskGrantUntil(String sessionId, String toolName,
                                      String arguments, long expiresAtEpochMillis, RegistrationIdentity identity) {
        return issueAskGrantUntil(sessionId, toolName, arguments, expiresAtEpochMillis, identity, OwnerContext.capture());
    }

    public AskGrant issueAskGrantUntil(String sessionId, String toolName,
                                      String arguments, long expiresAtEpochMillis, RegistrationIdentity identity, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(toolName)) {
            return null;
        }
        String tool = toolName.trim();
        String digest = argumentDigest(tool, arguments);
        long now = System.currentTimeMillis();
        if (sharedAsks != null) {
            if (expiresAtEpochMillis <= now) return null;
            AskGrant grant = new AskGrant(newToken(), tool, digest, expiresAtEpochMillis, identity);
            if (!sharedAsks.insert(sessionId, new SharedAskPersistence.State(
                    grant, SharedAskPersistence.Status.PENDING, null, 0L, 0L), owner)) {
                throw new IllegalStateException("Unable to persist pending tool approval");
            }
            return grant;
        }
        String prefix = sessionId + "\u0000";
        synchronized (approvedAskWaiters) {
            if (expiresAtEpochMillis <= System.currentTimeMillis()) return null;
            // Reuse a still-pending approval for the same exact invocation. This
            // avoids an unbounded token stream while an SSE client is reconnecting.
            for (Map.Entry<String, AskGrant> entry : pendingAskGrants.entrySet()) {
                AskGrant existing = entry.getValue();
                if (entry.getKey().startsWith(prefix) && existing.toolName().equals(tool)
                        && existing.argumentsDigest().equals(digest)
                        && Objects.equals(existing.registrationIdentity(), identity)
                        && Objects.equals(Optional.ofNullable(localPendingStanding.get(entry.getKey()))
                                .map(PendingStanding::owner).orElse(null), owner)) {
                    if (!existing.expired(now) && existing.expiresAtEpochMillis() <= expiresAtEpochMillis)
                        return existing;
                    // A previously longer approval cannot remain usable past a tighter deadline.
                    pendingAskGrants.remove(entry.getKey(), existing);
                    approvedAskWaiters.remove(entry.getKey());
                    localPendingStanding.remove(entry.getKey());
                    approvedAskWaiters.notifyAll();
                }
            }
            purgeExpiredLocked(now);
            if (pendingAskGrants.size() >= MAX_PENDING_ASK_GRANTS) {
                // Capacity is a safety bound, not an authorization decision. Drop
                // one pending entry; the user can request it again and receive a
                // fresh token. 它的 waiter 必须一起丢：只丢 token 会让等待线程
                // 挂到 TTL 结束才醒，看起来像卡死。
                evictOnePendingLocked();
            }
            AskGrant grant = new AskGrant(
                    newToken(), tool, digest, expiresAtEpochMillis, identity);
            String key = pendingKey(sessionId, grant.token());
            approvedAskWaiters.put(key, new ApprovedAsk(grant, false, false));
            pendingAskGrants.put(key, grant);
            StandingKey standingKey = new StandingKey(sessionId, tool, owner);
            localPendingStanding.put(key, new PendingStanding(owner, localStandingEpochs.getOrDefault(standingKey, 0L)));
            return grant;
        }
    }

    /** Caller must hold the {@code approvedAskWaiters} monitor. */
    private void purgeExpiredLocked(long now) {
        for (Map.Entry<String, AskGrant> entry : pendingAskGrants.entrySet()) {
            if (!entry.getValue().expired(now)) {
                continue;
            }
            if (pendingAskGrants.remove(entry.getKey(), entry.getValue())) {
                approvedAskWaiters.remove(entry.getKey());
                localPendingStanding.remove(entry.getKey());
            }
        }
        // 已批准但还没被等待线程取走的 waiter 不能因为 pending 已被移除就清掉 ——
        // grantAskToken(requireResume) 正是「先移 pending、再留 approved waiter」。
        // 这里只回收彻底过期的那些，它们本来也只会让等待方拿到 empty。
        approvedAskWaiters.entrySet().removeIf(
                e -> e.getValue().grant().expired(now));
        localPendingStanding.keySet().removeIf(key -> !approvedAskWaiters.containsKey(key));
    }

    /** Caller must hold the {@code approvedAskWaiters} monitor. */
    private void evictOnePendingLocked() {
        var iterator = pendingAskGrants.keySet().iterator();
        if (!iterator.hasNext()) {
            return;
        }
        String victim = iterator.next();
        AskGrant evicted = pendingAskGrants.remove(victim);
        if (evicted != null) {
            approvedAskWaiters.remove(victim);
            localPendingStanding.remove(victim);
            approvedAskWaiters.notifyAll();
        }
    }

    /**
     * Bind a live AgentLoop wait point to the exact single-use grant.
     *
     * <p>只有「仍未批准、未过期、尚未被别的线程绑定」的 pending token 才能绑定。
     * 重复绑定直接失败，避免同一个 token 唤醒两条工具调用。</p>
     */
    public boolean attachAskResume(String sessionId, String token) {
        return attachAskResume(sessionId, token, OwnerContext.capture());
    }

    public boolean attachAskResume(String sessionId, String token, OwnerContext ownerContext) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(token)) {
            return false;
        }
        if (sharedAsks != null) {
            long now = System.currentTimeMillis();
            var state = sharedAsks.load(sessionId, token.trim(), ownerContext).orElse(null);
            if (state == null || state.status() != SharedAskPersistence.Status.PENDING
                    || state.grant().expired(now) || state.waiterToken() != null) return false;
            String owner = UUID.randomUUID().toString();
            if (!sharedAsks.compareAndSet(sessionId, state, state.next(state.status(), owner,
                    Math.min(state.grant().expiresAtEpochMillis(), now + WAITER_LEASE_MILLIS)), ownerContext)) return false;
            sharedWaiters.put(pendingKey(sessionId, token.trim()), owner);
            return true;
        }
        String key = pendingKey(sessionId, token.trim());
        long now = System.currentTimeMillis();
        synchronized (approvedAskWaiters) {
            ApprovedAsk waiting = approvedAskWaiters.get(key);
            if (waiting == null) {
                return false;
            }
            if (!Objects.equals(Optional.ofNullable(localPendingStanding.get(key)).map(PendingStanding::owner).orElse(null), ownerContext)) return false;
            if (waiting.grant().expired(now)) {
                pendingAskGrants.remove(key, waiting.grant());
                approvedAskWaiters.remove(key, waiting);
                approvedAskWaiters.notifyAll();
                return false;
            }
            // 已批准（pending 已被移走）或已被别的线程绑定：本次调用不参与等待，
            // 但绝不能清掉那条待批准状态 —— 那是另一次调用的、或即将被执行的状态。
            if (waiting.approved() || waiting.resumeAttached()
                    || !pendingAskGrants.containsKey(key)) {
                return false;
            }
            approvedAskWaiters.put(key, new ApprovedAsk(waiting.grant(), true, false));
            return true;
        }
    }

    /** 供管线自检/测试观察：该 token 当前是否有一条已绑定且未过期的等待调用。 */
    public boolean hasAttachedAskResume(String sessionId, String token) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(token)) {
            return false;
        }
        if (sharedAsks != null) {
            var state = sharedAsks.load(sessionId, token.trim(), OwnerContext.capture()).orElse(null);
            return state != null && state.status() == SharedAskPersistence.Status.PENDING
                    && state.live(System.currentTimeMillis());
        }
        ApprovedAsk waiting = approvedAskWaiters.get(pendingKey(sessionId, token.trim()));
        return waiting != null && waiting.resumeAttached()
                && !waiting.approved()
                && !waiting.grant().expired(System.currentTimeMillis());
    }

    /**
     * Wait for explicit approval; interruption is propagated so task cancellation remains effective.
     *
     * <p>返回 empty 的三种原因都必须是终态：等待窗口到期、token 过期、被拒绝/被清理。
     * 三种情况都要把 pending token 一起摘掉，否则 token 还能被后到的批准消费，
     * 于是用户在已经超时的弹窗上再点一次「批准」仍然返回成功。</p>
     */
    public Optional<AskGrant> awaitAskApproval(String sessionId, String token, long timeoutMillis)
            throws InterruptedException {
        return awaitAskApproval(sessionId, token, timeoutMillis, null);
    }

    /** Stop-aware wait used by both ReAct and directly bound DAG actions. */
    public Optional<AskGrant> awaitAskApproval(String sessionId, String token, long timeoutMillis,
                                             java.util.function.BooleanSupplier stopRequested)
            throws InterruptedException {
        return awaitAskApproval(sessionId, token, timeoutMillis, stopRequested, OwnerContext.capture());
    }

    public Optional<AskGrant> awaitAskApproval(String sessionId, String token, long timeoutMillis,
                                             java.util.function.BooleanSupplier stopRequested, OwnerContext ownerContext)
            throws InterruptedException {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(token)) {
            return Optional.empty();
        }
        if (sharedAsks != null) return awaitSharedApproval(sessionId, token.trim(), timeoutMillis, stopRequested, ownerContext);
        String key = pendingKey(sessionId, token.trim());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMillis));
        while (true) {
            // A stop predicate may perform a Redis read. Never call it while
            // holding the monitor shared by every session's approval waiters.
            boolean stop = false;
            if (stopRequested != null) {
                try {
                    stop = stopRequested.getAsBoolean();
                } catch (RuntimeException e) {
                    synchronized (approvedAskWaiters) {
                        ApprovedAsk waiting = approvedAskWaiters.get(key);
                        if (waiting != null) abandonLocked(key, waiting);
                    }
                    throw e;
                }
            }
            synchronized (approvedAskWaiters) {
                ApprovedAsk waiting = approvedAskWaiters.get(key);
                if (waiting == null) {
                    return Optional.empty();
                }
                if (!Objects.equals(Optional.ofNullable(localPendingStanding.get(key)).map(PendingStanding::owner).orElse(null), ownerContext)) return Optional.empty();
                if (stop) {
                    abandonLocked(key, waiting);
                    return Optional.empty();
                }
                long now = System.currentTimeMillis();
                if (waiting.grant().expired(now)) {
                    abandonLocked(key, waiting);
                    return Optional.empty();
                }
                if (waiting.approved()) {
                    approvedAskWaiters.remove(key, waiting);
                    localPendingStanding.remove(key);
                    return Optional.of(waiting.grant().withDecisionSource(waiting.source()));
                }
                long remain = deadline - System.nanoTime();
                if (remain <= 0L) {
                    abandonLocked(key, waiting);
                    return Optional.empty();
                }
                try {
                    long wait = stopRequested == null ? remain
                            : Math.min(remain, TimeUnit.MILLISECONDS.toNanos(100L));
                    TimeUnit.NANOSECONDS.timedWait(approvedAskWaiters, wait);
                } catch (InterruptedException e) {
                    // 取消/中断也是终态：不清理的话，用户稍后批准会命中一条
                    // 已经没有线程在等的 waiter，看起来像「批了没反应」。
                    abandonLocked(key, waiting);
                    throw e;
                }
            }
        }
    }

    /** Caller must hold the {@code approvedAskWaiters} monitor. */
    private void abandonLocked(String key, ApprovedAsk waiting) {
        pendingAskGrants.remove(key, waiting.grant());
        approvedAskWaiters.remove(key, waiting);
        localPendingStanding.remove(key);
        approvedAskWaiters.notifyAll();
    }

    /** Only the original live waiter may consume approval; no worker adopts another execution's token. */
    private Optional<AskGrant> awaitSharedApproval(String session, String token, long timeoutMillis,
                                                   java.util.function.BooleanSupplier stopRequested, OwnerContext ownerContext)
            throws InterruptedException {
        String key = pendingKey(session, token);
        String owner = sharedWaiters.get(key);
        if (owner == null) return Optional.empty();
        long budget = TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeoutMillis));
        long started = System.nanoTime();
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Approval wait interrupted");
                if ((stopRequested != null && stopRequested.getAsBoolean()) || System.nanoTime() - started >= budget) {
                    abandonShared(session, token, owner, ownerContext); return Optional.empty();
                }
                var state = sharedAsks.load(session, token, ownerContext).orElse(null);
                long now = System.currentTimeMillis();
                if (state == null || !owner.equals(state.waiterToken()) || !state.live(now)) {
                    abandonShared(session, token, owner, ownerContext); return Optional.empty();
                }
                if (state.status() == SharedAskPersistence.Status.APPROVED) {
                    if (state.decisionSource() == SharedAskPersistence.DecisionSource.NONE) return Optional.empty();
                    if (sharedAsks.compareAndSet(session, state, state.next(SharedAskPersistence.Status.CONSUMED, owner, 0), ownerContext)) {
                        return Optional.of(state.grant().withDecisionSource(state.decisionSource()));
                    }
                    continue;
                }
                if (state.status() != SharedAskPersistence.Status.PENDING) return Optional.empty();
                if (state.leaseUntilMillis() - now <= WAITER_LEASE_MILLIS / 2) {
                    if (!sharedAsks.compareAndSet(session, state, state.next(state.status(), owner,
                            Math.min(state.grant().expiresAtEpochMillis(), now + WAITER_LEASE_MILLIS)), ownerContext)) continue;
                }
                Thread.sleep(Math.min(100L, Math.max(1L,
                        TimeUnit.NANOSECONDS.toMillis(budget - (System.nanoTime() - started)))));
            }
        } catch (InterruptedException interrupted) {
            abandonShared(session, token, owner, ownerContext); throw interrupted;
        } catch (RuntimeException failedClosed) {
            try { abandonShared(session, token, owner, ownerContext); } catch (RuntimeException cleanupFailure) { failedClosed.addSuppressed(cleanupFailure); }
            throw failedClosed;
        } finally { sharedWaiters.remove(key, owner); }
    }

    private void abandonShared(String session, String token, String owner, OwnerContext ownerContext) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            var state = sharedAsks.load(session, token, ownerContext).orElse(null);
            if (state == null || !owner.equals(state.waiterToken())
                    || (state.status() != SharedAskPersistence.Status.PENDING && state.status() != SharedAskPersistence.Status.APPROVED)) return;
            if (sharedAsks.compareAndSet(session, state, state.next(SharedAskPersistence.Status.EXPIRED, owner, 0), ownerContext)) return;
        }
        throw new IllegalStateException("Unable to abandon tool approval after concurrent updates");
    }

    private Optional<AskGrant> decideShared(String session, String token, String expectedTool,
                                            boolean approve, boolean requireResume, OwnerContext ownerContext,
                                            SharedAskPersistence.DecisionSource source) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            var state = sharedAsks.load(session, token, ownerContext).orElse(null);
            long now = System.currentTimeMillis();
            if (state == null || state.status() != SharedAskPersistence.Status.PENDING || state.grant().expired(now)
                    || (StringUtils.isNotBlank(expectedTool) && !state.grant().toolName().equals(expectedTool.trim()))) return Optional.empty();
            // Shared approval never creates a reusable grant for a missing or restarted execution.
            // The compatibility non-resume API follows the same fail-closed rule in shared mode.
            if (approve && (!state.live(now) || state.grant().registrationIdentity() == null)) return Optional.empty();
            var decision = approve ? SharedAskPersistence.Status.APPROVED : SharedAskPersistence.Status.DENIED;
            if (sharedAsks.compareAndSet(session, state, state.next(decision, state.waiterToken(), state.leaseUntilMillis(),
                    approve ? source : SharedAskPersistence.DecisionSource.NONE), ownerContext)) {
                return Optional.of(state.grant());
            }
        }
        return Optional.empty();
    }

    /**
     * Rejects a pending invocation and wakes its live execution thread.
     *
     * <p>不要求 {@code resumeAttached}：没有等待线程时也要把 pending token 摘掉，
     * 否则这一次拒绝等于没拒绝 —— token 仍然可以被后到的批准消费。</p>
     */
    public boolean denyAskToken(String sessionId, String token, String expectedTool) {
        return denyAskToken(sessionId, token, expectedTool, OwnerContext.capture());
    }

    public boolean denyAskToken(String sessionId, String token, String expectedTool, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(token)) {
            return false;
        }
        if (sharedAsks != null) return decideShared(sessionId, token.trim(), expectedTool, false, false,
                owner, SharedAskPersistence.DecisionSource.NONE).isPresent();
        String key = pendingKey(sessionId, token.trim());
        long now = System.currentTimeMillis();
        synchronized (approvedAskWaiters) {
            AskGrant grant = pendingAskGrants.get(key);
            if (grant == null || grant.expired(now)) {
                pendingAskGrants.remove(key);
                approvedAskWaiters.remove(key);
                approvedAskWaiters.notifyAll();
                return false;
            }
            if (StringUtils.isNotBlank(expectedTool)
                    && !grant.toolName().equals(expectedTool.trim())) {
                return false;
            }
            if (!Objects.equals(Optional.ofNullable(localPendingStanding.get(key)).map(PendingStanding::owner).orElse(null), owner)) return false;
            if (!pendingAskGrants.remove(key, grant)) {
                return false;
            }
            approvedAskWaiters.remove(key);
            localPendingStanding.remove(key);
            approvedAskWaiters.notifyAll();
            return true;
        }
    }

    /**
     * Converts a pending token into an approved exact-argument grant. A token
     * is single-use; expired or cross-session tokens are rejected.
     */
    public Optional<AskGrant> grantAskToken(String sessionId, String token) {
        return grantAskToken(sessionId, token, null, false, OwnerContext.capture());
    }

    /** Same as {@link #grantAskToken(String, String)} with an optional UI tool consistency check. */
    public Optional<AskGrant> grantAskToken(String sessionId, String token,
                                            String expectedTool) {
        return grantAskToken(sessionId, token, expectedTool, false, OwnerContext.capture());
    }

    /** Approves only a token that is still bound to a live execution waiting point. */
    public Optional<AskGrant> grantAskTokenForResume(String sessionId, String token,
                                                      String expectedTool) {
        return grantAskToken(sessionId, token, expectedTool, true, OwnerContext.capture());
    }

    public Optional<AskGrant> grantAskTokenForResume(String sessionId, String token,
                                                      String expectedTool, OwnerContext owner) {
        return grantAskToken(sessionId, token, expectedTool, true, owner);
    }

    /**
     * 把本会话里所有仍在等待的审批点一次性放行，返回放行条数。
     *
     * <p>给「任务跑到一半，用户把自动编辑和自动确认都打开了」用。已经弹给用户的
     * permission_ask 是一个**已经发起**的等待点，它不会因为后续步骤改成全自动而消失 ——
     * 那个工具线程还阻塞在 {@link #awaitAskApproval} 里，前端弹窗也还亮着。
     * 不在这里放行的话，用户看到的仍然是「明明开了全自动，还卡在授权弹窗上」。</p>
     *
     * <p>放行只影响这些**已经存在的**等待点：摘掉 pending token，把 waiter 标成已批准，
     * 由原线程继续执行；不写持久化 grant，也不影响后续调用 —— 后续调用由
     * {@code PermissionPolicy.isFullAuto} 直接判定免批，根本不会再走到这里。</p>
     */
    public int releasePendingAsks(String sessionId) {
        return releasePendingAsks(sessionId, OwnerContext.capture());
    }

    public int releasePendingAsks(String sessionId, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId)) {
            return 0;
        }
        if (sharedAsks != null) {
            int released = 0;
            for (var state : sharedAsks.pending(sessionId, owner)) {
                if (!toolRisk.requiresHuman(state.grant().toolName()) && state.live(System.currentTimeMillis())
                        && decideShared(sessionId, state.grant().token(), state.grant().toolName(), true, true,
                        owner, SharedAskPersistence.DecisionSource.AUTO_RELEASE).isPresent()) released++;
            }
            return released;
        }
        String prefix = sessionId + "\u0000";
        long now = System.currentTimeMillis();
        int released = 0;
        synchronized (approvedAskWaiters) {
            for (Map.Entry<String, ApprovedAsk> entry
                    : new ArrayList<>(approvedAskWaiters.entrySet())) {
                String key = entry.getKey();
                if (!key.startsWith(prefix)) {
                    continue;
                }
                ApprovedAsk waiting = entry.getValue();
                if (!Objects.equals(Optional.ofNullable(localPendingStanding.get(key)).map(PendingStanding::owner).orElse(null), owner)) continue;
                if (waiting.grant().registrationIdentity() == null) continue;
                if (toolRisk.requiresHuman(waiting.grant().toolName())) continue;
                if (waiting.approved()) {
                    continue;
                }
                if (waiting.grant().expired(now)) {
                    abandonLocked(key, waiting);
                    continue;
                }
                pendingAskGrants.remove(key, waiting.grant());
                approvedAskWaiters.put(key,
                        new ApprovedAsk(waiting.grant(), waiting.resumeAttached(), true, SharedAskPersistence.DecisionSource.AUTO_RELEASE));
                released++;
            }
            if (released > 0) {
                approvedAskWaiters.notifyAll();
            }
        }
        return released;
    }

    private Optional<AskGrant> grantAskToken(String sessionId, String token,
                                              String expectedTool, boolean requireResume, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(token)) {
            return Optional.empty();
        }
        if (sharedAsks != null) return decideShared(sessionId, token.trim(), expectedTool, true, requireResume,
                owner, SharedAskPersistence.DecisionSource.HUMAN);
        String key = pendingKey(sessionId, token.trim());
        AskGrant approved;
        boolean persist;
        synchronized (approvedAskWaiters) {
            AskGrant candidate = pendingAskGrants.get(key);
            ApprovedAsk waiter = approvedAskWaiters.get(key);
            long now = System.currentTimeMillis();
            if (candidate == null || candidate.expired(now)) {
                // 过期/已消费的 token 顺手清干净，避免 waiter 残留到 TTL 之后。
                if (candidate != null) {
                    pendingAskGrants.remove(key, candidate);
                    approvedAskWaiters.remove(key);
                    approvedAskWaiters.notifyAll();
                }
                return Optional.empty();
            }
            if (StringUtils.isNotBlank(expectedTool)
                    && !candidate.toolName().equals(expectedTool.trim())) {
                return Optional.empty();
            }
            if (!Objects.equals(Optional.ofNullable(localPendingStanding.get(key)).map(PendingStanding::owner).orElse(null), owner)) return Optional.empty();
            if (candidate.registrationIdentity() == null) return Optional.empty();
            boolean attached = waiter != null && waiter.resumeAttached() && !waiter.approved();
            if (requireResume && !attached) {
                return Optional.empty();
            }
            // remove(key,value) prevents two concurrent approvals from both
            // converting the same pending token.
            if (!pendingAskGrants.remove(key, candidate)) {
                return Optional.empty();
            }
            approved = candidate;
            persist = !attached;
            if (attached) {
                // 原调用还活着：唤醒它、由它在原线程继续执行。
                // 这条路径刻意不写持久化 grant —— 一次点击只授权这一次执行，
                // 否则 token 被重放就等于该参数组合被永久放行。
                approvedAskWaiters.put(key, new ApprovedAsk(candidate, true, true, SharedAskPersistence.DecisionSource.HUMAN));
            } else {
                approvedAskWaiters.remove(key);
                localPendingStanding.remove(key);
            }
            approvedAskWaiters.notifyAll();
        }
        if (persist) {
            AskGrant pending = approved.withDecisionSource(SharedAskPersistence.DecisionSource.HUMAN);
            update(sessionId, owner, old -> {
                Set<String> names = new HashSet<>(old.askGrantedTools());
                names.add(pending.toolName());
                Map<String, AskGrant> persisted = new HashMap<>(old.askGrants());
                long now = System.currentTimeMillis();
                persisted.entrySet().removeIf(e -> e.getValue().expired(now));
                if (persisted.size() >= MAX_APPROVED_ASK_GRANTS) {
                    var iterator = persisted.keySet().iterator();
                    if (iterator.hasNext()) {
                        persisted.remove(iterator.next());
                    }
                }
                persisted.put(pending.token(), pending);
                return new SessionPerm(old.mode(), old.planApproved(), names, persisted,
                        old.confirmPolicy(), old.execPolicyOverride(),
                        old.alwaysAllowedTools());
            });
        }
        return Optional.of(approved);
    }

    /** Exact tool + argument authorization used by ToolPipeline. */
    public boolean isAskGranted(String sessionId, String toolName, String arguments) {
        return false; // An invocation without a server-owned registration identity cannot be authorized.
    }

    /** Locate a bound approval without consuming it; dispatch must subsequently consume it by CAS. */
    public Optional<AskGrant> findExecutableGrant(String sessionId, String toolName, String arguments,
                                                   RegistrationIdentity identity) {
        return findExecutableGrant(sessionId, toolName, arguments, identity, OwnerContext.capture());
    }

    public Optional<AskGrant> findExecutableGrant(String sessionId, String toolName, String arguments,
                                                   RegistrationIdentity identity, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(toolName) || identity == null) return Optional.empty();
        String digest = argumentDigest(toolName, arguments);
        long now = System.currentTimeMillis();
        return get(sessionId, owner).askGrants().values().stream()
                .filter(g -> !g.expired(now) && identity.equals(g.registrationIdentity())
                        && g.decisionSource() == SharedAskPersistence.DecisionSource.HUMAN
                        && g.toolName().equals(toolName.trim()) && g.argumentsDigest().equals(digest))
                .findFirst();
    }

    public boolean containsExecutableGrant(String sessionId, AskGrant grant) {
        return containsExecutableGrant(sessionId, grant, OwnerContext.capture());
    }

    public boolean containsExecutableGrant(String sessionId, AskGrant grant, OwnerContext owner) {
        return StringUtils.isNotBlank(sessionId) && grant != null && grant.registrationIdentity() != null
                && grant.decisionSource() == SharedAskPersistence.DecisionSource.HUMAN
                && !grant.expired(System.currentTimeMillis()) && grant.equals(get(sessionId, owner).askGrants().get(grant.token()));
    }

    /** Consume exactly the located approval using the session snapshot CAS. */
    public boolean consumeExecutableGrant(String sessionId, AskGrant grant) {
        return consumeExecutableGrant(sessionId, grant, OwnerContext.capture());
    }

    public boolean consumeExecutableGrant(String sessionId, AskGrant grant, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || grant == null || grant.registrationIdentity() == null
                || grant.decisionSource() != SharedAskPersistence.DecisionSource.HUMAN) return false;
        if (persistence == null) {
            var consumed = new java.util.concurrent.atomic.AtomicBoolean();
            bySession.computeIfPresent(sessionId, (key, cached) -> {
                SessionPerm current = cached.permission();
                if (grant.expired(System.currentTimeMillis()) || !grant.equals(current.askGrants().get(grant.token()))) return cached;
                consumed.set(true);
                return new Cached(withoutGrant(current, grant.token()), cached.version() + 1);
            });
            return consumed.get();
        }
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            SessionPermissionPersistence.State current = persistence.loadOrCreate(sessionId, owner);
            SessionPerm permission = fromState(current);
            if (grant.expired(System.currentTimeMillis()) || !grant.equals(permission.askGrants().get(grant.token()))) return false;
            SessionPermissionPersistence.State next = toState(withoutGrant(permission, grant.token()), current.version() + 1);
            if (persistence.compareAndSet(sessionId, current, next, owner)) { cache(sessionId, next); return true; }
        }
        throw new IllegalStateException("Unable to consume approval after concurrent updates");
    }

    private static SessionPerm withoutGrant(SessionPerm permission, String token) {
        Map<String, AskGrant> remaining = new HashMap<>(permission.askGrants());
        remaining.remove(token);
        return new SessionPerm(permission.mode(), permission.planApproved(), permission.askGrantedTools(), remaining,
                permission.confirmPolicy(), permission.execPolicyOverride(), permission.alwaysAllowedTools());
    }

    /** Optional token-aware form for API and audit callers. */
    public boolean isAskGranted(String sessionId, String toolName, String arguments,
                                String token) {
        return false;
    }

    public boolean isAskGranted(String sessionId, String toolName) {
        return false;
    }

    // ==================== 「始终允许」（会话级，按工具名） ====================

    /**
     * 该工具在<strong>本会话</strong>内是否被用户点过「始终允许」。
     * 作用域只到 sessionId，会话结束/被清空即失效。
     */
    public boolean isAlwaysAllowed(String sessionId, String toolName) {
        return false;
    }

    /** 返回当前「始终允许」列表（不可变快照）。 */
    public Set<String> alwaysAllowedTools(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            return Set.of();
        }
        return get(sessionId).alwaysAllowedTools();
    }

    /**
     * 把工具加入本会话的「始终允许」集合。走 {@link #update} 的 CAS 链路，
     * 不绕过版本号；重复添加幂等。
     */
    public void alwaysAllow(String sessionId, String tool) {
        throw new IllegalStateException("LEGACY_STANDING_GRANT_REAUTH_REQUIRED");
    }

    /** Human approval of the original waiting call and standing authority are one decision. */
    public Optional<AskGrant> grantAskTokenAndAlwaysAllowForResume(String sessionId, String token,
                                                                    String expectedTool, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(token) || StringUtils.isBlank(expectedTool)
                || !validOwner(owner) || toolRisk.requiresHuman(expectedTool)) return Optional.empty();
        String tool = expectedTool.trim();
        if (sharedAsks != null) return sharedAsks.approveWithStanding(sessionId, token.trim(), tool, owner);
        if (persistence != null) throw new IllegalStateException("ATOMIC_STANDING_APPROVAL_REQUIRED");
        String key = pendingKey(sessionId, token.trim());
        synchronized (approvedAskWaiters) {
            AskGrant grant = pendingAskGrants.get(key);
            ApprovedAsk waiting = approvedAskWaiters.get(key);
            PendingStanding binding = localPendingStanding.get(key);
            StandingKey standingKey = new StandingKey(sessionId, tool, owner);
            if (grant == null || waiting == null || binding == null || !waiting.resumeAttached() || waiting.approved()
                    || grant.expired(System.currentTimeMillis()) || grant.registrationIdentity() == null
                    || !tool.equals(grant.toolName()) || !owner.equals(binding.owner())
                    || binding.epoch() != localStandingEpochs.getOrDefault(standingKey, 0L)) return Optional.empty();
            localStanding.put(standingKey, grant.registrationIdentity());
            pendingAskGrants.remove(key, grant);
            approvedAskWaiters.put(key, new ApprovedAsk(grant, true, true, SharedAskPersistence.DecisionSource.HUMAN));
            approvedAskWaiters.notifyAll();
            return Optional.of(grant);
        }
    }

    public boolean isStandingAllowed(String sessionId, String tool, RegistrationIdentity identity, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(tool) || identity == null || !validOwner(owner)
                || toolRisk.requiresHuman(tool)) return false;
        if (sharedAsks != null) return sharedAsks.hasStanding(sessionId, tool.trim(), identity, owner);
        synchronized (approvedAskWaiters) {
            return identity.equals(localStanding.get(new StandingKey(sessionId, tool.trim(), owner)));
        }
    }

    public java.util.List<SharedAskPersistence.StandingGrant> standingGrants(String sessionId, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || !validOwner(owner)) return java.util.List.of();
        if (sharedAsks != null) return sharedAsks.standing(sessionId, owner);
        synchronized (approvedAskWaiters) {
            return localStanding.entrySet().stream().filter(entry -> entry.getKey().session().equals(sessionId)
                    && entry.getKey().owner().equals(owner))
                    .map(entry -> new SharedAskPersistence.StandingGrant(entry.getKey().tool(), entry.getValue())).toList();
        }
    }

    public boolean revokeAlwaysAllow(String sessionId, String tool, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(tool) || !validOwner(owner)) return false;
        String name = tool.trim();
        if (sharedAsks != null) {
            if (!sharedAsks.revokeStanding(sessionId, name, owner)) return false;
        } else {
            synchronized (approvedAskWaiters) {
                StandingKey key = new StandingKey(sessionId, name, owner);
                localStandingEpochs.merge(key, 1L, Math::addExact);
                localStanding.remove(key);
            }
        }
        revokeLegacyAlwaysAllow(sessionId, name, owner);
        return true;
    }

    private static boolean validOwner(OwnerContext owner) {
        return owner != null && owner.userId() != null && owner.userId() > 0 && StringUtils.isNotBlank(owner.tenantId());
    }

    /** 撤销本会话某工具的「始终允许」，之后该工具恢复逐次询问。 */
    public void revokeAlwaysAllow(String sessionId, String tool) {
        revokeLegacyAlwaysAllow(sessionId, tool, OwnerContext.capture());
    }

    private void revokeLegacyAlwaysAllow(String sessionId, String tool, OwnerContext owner) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(tool)) {
            return;
        }
        String name = tool.trim();
        update(sessionId, owner, old -> {
            Set<String> always = new HashSet<>(old.alwaysAllowedTools());
            always.remove(name);
            return new SessionPerm(
                    old.mode(), old.planApproved(), old.askGrantedTools(),
                    old.askGrants(), old.confirmPolicy(),
                    old.execPolicyOverride(), always);
        });
    }

    /** Digest shared with ToolPipeline and the approval audit path. */
    public static String argumentDigest(String toolName, String arguments) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            String canonical = Objects.requireNonNullElse(toolName, "").trim()
                    + "\n" + Objects.requireNonNullElse(arguments, "");
            return java.util.HexFormat.of().formatHex(
                    md.digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String newToken() {
        return UUID.randomUUID().toString() + UUID.randomUUID();
    }

    private static String pendingKey(String sessionId, String token) {
        return sessionId + "\u0000" + token;
    }

    /**
     * 权限状态视图。
     *
     * <p>返回<b>可变</b>的 LinkedHashMap 而不是 {@code Map.of(...)} ——
     * {@code Map.of} 不接受 null 值，而这里要往外传"没有覆盖"这个状态；
     * 同时调用方（controller）还要往里补"全局默认 / 最终生效"两档，
     * 只存会话态的 store 不该知道全局配置。
     */
    public Map<String, Object> toView(String sessionId) {
        SessionPerm p = get(sessionId);
        ConfirmPolicy policy = p.confirmPolicy() == null
                ? ConfirmPolicy.DANGEROUS : p.confirmPolicy();
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("success", true);
        view.put("sessionId", Optional.ofNullable(sessionId).orElse(""));
        view.put("mode", p.mode().wireName());
        view.put("label", p.mode().labelZh());
        view.put("planApproved", p.planApproved());
        view.put("planActive", p.mode() == PermissionMode.PLAN && !p.planApproved());
        view.put("askGrantedTools", Set.copyOf(p.askGrantedTools()));
        view.put("alwaysAllowedTools", Set.of());
        view.put("legacyAlwaysAllowedTools", Set.copyOf(p.alwaysAllowedTools()));
        view.put("legacyApprovalNotice", "旧授权未绑定当前工具版本，执行前需要重新确认。");
        long now = System.currentTimeMillis();
        view.put("askGrants", p.askGrants().values().stream()
                .filter(g -> !g.expired(now))
                .map(g -> Map.of(
                        "tool", g.toolName(),
                        "argumentsDigest", g.argumentsDigest(),
                        "status", g.registrationIdentity() == null ? "LEGACY_UNBOUND" : "BOUND",
                        "expiresAt", g.expiresAtEpochMillis()))
                .toList());
        view.put("confirmPolicy", policy.wireName());
        view.put("confirmPolicyLabel", policy.labelZh());
        // 空串 = 跟随全局默认，不是"策略为空"。前端据此显示"跟随全局"。
        view.put("execPolicyOverride",
                Optional.ofNullable(p.execPolicyOverride()).map(ExecPolicy::wireName).orElse(""));
        return view;
    }

    public void clear(String sessionId) {
        if (Objects.nonNull(sessionId)) {
            bySession.remove(sessionId);
            String prefix = sessionId + "\u0000";
            synchronized (approvedAskWaiters) {
                pendingAskGrants.keySet().removeIf(key -> key.startsWith(prefix));
                approvedAskWaiters.keySet().removeIf(key -> key.startsWith(prefix));
                localPendingStanding.keySet().removeIf(key -> key.startsWith(prefix));
                localStanding.keySet().removeIf(key -> key.session().equals(sessionId));
                localStandingEpochs.keySet().removeIf(key -> key.session().equals(sessionId));
                approvedAskWaiters.notifyAll();
            }
            sharedWaiters.keySet().removeIf(key -> key.startsWith(prefix));
        }
    }

    /**
     * 只丢进程内缓存的权限快照，保留持久化的那份。
     *
     * <p>用于「会话长期空闲」：权限里有用户明确点过「本会话一直允许」的授权集合，
     * 那不是缓存而是用户的意图。指针不能在这里删 —— 用户回来继续用同一个会话时
     * 被要求重新授权，属于功能退化。没有持久化实现时才退化成纯内存删（那份本来就是唯一副本）。</p>
     */
    public void forgetCached(String sessionId) {
        if (StringUtils.isNotBlank(sessionId)) {
            bySession.remove(sessionId);
        }
    }

    /**
     * 会话被删除或判定空闲时回收。
     *
     * <p>删除是不可逆的，连持久化授权一起丢；空闲只丢进程内快照。</p>
     */
    @EventListener
    public void onSessionEvicted(SessionEvictedEvent event) {
        if (event.isDeleted()) {
            clear(event.sessionId());
        } else {
            forgetCached(event.sessionId());
        }
    }
}
