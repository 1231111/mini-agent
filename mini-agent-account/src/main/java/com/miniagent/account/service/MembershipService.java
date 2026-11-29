package com.miniagent.account.service;

import com.miniagent.account.entity.MembershipOrder;
import com.miniagent.account.entity.MembershipPlan;
import com.miniagent.account.entity.MembershipSubscription;
import com.miniagent.account.entity.Tenant;
import com.miniagent.account.entity.User;
import com.miniagent.account.entity.MembershipUsageEvent;
import com.miniagent.account.repository.MembershipOrderRepository;
import com.miniagent.account.repository.MembershipPlanRepository;
import com.miniagent.account.repository.MembershipSubscriptionRepository;
import com.miniagent.account.repository.MembershipUsageEventRepository;
import com.miniagent.account.repository.UsageSum;
import com.miniagent.account.repository.TenantRepository;
import com.miniagent.account.repository.UserRepository;
import com.miniagent.common.ErrorCode;
import com.miniagent.common.exception.BusinessException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 会员等级与充值。
 *
 * <p>配置账号服务的执行实例通过 {@link TokenBudgetLedgerService} 在每次模型调用前预占，
 * 响应后按实际用量结算；套餐和管理员覆盖值共同决定用户每日额度。
 *
 * <h3>用量明细</h3>
 *
 * <p>本服务不读 agent 的 {@code tenant_daily_usage}。门户上的「今日已用」来自
 * {@code membership_usage_events}：客户机每次 LLM 调用上报一行，不按天合并。
 */
@Service
public class MembershipService {

    private static final Logger log = LoggerFactory.getLogger(MembershipService.class);

    /** 注册时自动建立的套餐。它是"新用户默认额度"的唯一来源，见 AccountAuthService.createPersonalTenant 的说明。 */
    public static final String FREE_PLAN_CODE = "free";

    /** 门户明细最多往前看的天数，含今天。 */
    private static final int USAGE_HISTORY_DAYS = 31;

    /** 明细表最多返回的行数。今天的合计另算，不受这个上限影响。 */
    private static final int USAGE_DETAIL_LIMIT = 100;

    @Autowired
    private MembershipPlanRepository plans;
    @Autowired
    private MembershipSubscriptionRepository subscriptions;
    @Autowired
    private MembershipOrderRepository orders;
    @Autowired
    private TenantRepository tenants;
    @Autowired
    private UserRepository users;
    @Autowired
    private MembershipUsageEventRepository usageEvents;
    @Autowired
    private com.miniagent.account.repository.UserDailyUsageRepository dailyUsage;

    @Autowired(required = false)
    private TokenBudgetLedgerService tokenBudgets;

    /** 与客户机配额日切同一时区，避免「云端的今天」和「本机的今天」差一天。 */
    @Value("${agent.quota.zone-id:Asia/Shanghai}")
    private String quotaZoneId;

    @Value("${agent.account.membership.pending-order-ttl-minutes:15}")
    private long pendingOrderTtlMinutes = 15L;

    private ZoneId quotaZone = ZoneId.of("Asia/Shanghai");

    @PostConstruct
    void initZone() {
        quotaZone = ZoneId.of(quotaZoneId);
    }

    /**
     * 会员视图。给调用方渲染"我的会员"用。
     *
     * <p>{@code dailyTokenLimit} 的单位与 {@code tenants.daily_token_limit} 完全一致 ——
     * 中间不做任何换算。有换算就有两套单位，就会出现"界面显示 100 万、实际只给 1 万"
     * 这种要靠对数才能发现的问题。
     */
    public record MembershipView(String planCode, String planName, long dailyTokenLimit,
                                 int maxConcurrentTasks, LocalDateTime expireAt,
                                 String sourceOrderNo) {
    }

    /** 一次上报。 */
    public record UsageEventView(LocalDateTime reportedAt, String planCode, long inputTokens,
                                 long outputTokens, long totalTokens) {
        static UsageEventView of(MembershipUsageEvent row) {
            long total = row.getInputTokens() + row.getOutputTokens();
            return new UsageEventView(row.getReportedAt(), row.getPlanCode(),
                    row.getInputTokens(), row.getOutputTokens(), total);
        }
    }

    public record UsageView(LocalDate date, long dailyTokenLimit, long inputTokens,
                            long outputTokens, long totalTokens, int llmCalls,
                            List<UsageEventView> events) {
    }

    /** 可售套餐视图。刻意不直接序列化实体 —— 实体以后加了成本价之类的字段会静默泄露。 */
    public record PlanView(String code, String name, long dailyTokenLimit, int maxConcurrentTasks,
                           long priceCents, String currency, int durationDays) {
        static PlanView of(MembershipPlan plan) {
            return new PlanView(plan.getCode(), plan.getName(), plan.getDailyTokenLimit(),
                    plan.getMaxConcurrentTasks(), plan.getPriceCents(), plan.getCurrency(),
                    plan.getDurationDays());
        }
    }

    /** A durably expired order must remain expired even though the caller receives a domain error. */
    private static final class ExpiredOrderException extends BusinessException {
        private ExpiredOrderException(String message) {
            super(ErrorCode.MEMBER_ORDER_STATE_INVALID, message);
        }
    }

    /** 注册时调用，把新用户放进 free 档并落一条订阅。 */
    @Transactional
    public MembershipSubscription startFreeSubscription(Long userId, Long tenantId) {
        MembershipPlan free = plans.findByCode(FREE_PLAN_CODE)
                .orElseThrow(() -> new IllegalStateException(
                        "membership_plans 里没有 '" + FREE_PLAN_CODE + "' 套餐，无法确定新用户的默认额度。"
                                + "这条记录由 db/migration/V2__membership.sql 插入；"
                                + "缺失说明迁移没跑，或者有人把它删了。"));
        // 这里刻意不检查 plan.isEnabled()：free 是系统保留套餐，"下架"的含义是
        // "不能再新买"，而注册不是买。若把两者混起来，运营一旦下架 free，
        // 全部新用户注册会直接失败 —— 一个后台操作引爆注册入口。
        return applyPlan(userId, tenantId, free, null);
    }

    /** 当前生效的订阅。正常情况注册时就会建一条，返回空说明数据被外部改动过。 */
    @Transactional
    public Optional<MembershipView> current(Long userId) {
        subscriptions.expireActiveSubscriptions(userId, MembershipSubscription.Status.ACTIVE,
                MembershipSubscription.Status.EXPIRED, LocalDateTime.now(quotaZone));
        return subscriptions
                .findFirstByUserIdAndStatusOrderByIdDesc(userId, MembershipSubscription.Status.ACTIVE)
                .map(sub -> {
                    MembershipPlan plan = plans.findByCode(sub.getPlanCode())
                            .orElseThrow(() -> new IllegalStateException(
                                    "订阅 " + sub.getId() + " 引用的套餐 '" + sub.getPlanCode() + "' 不存在。"
                                            + "套餐只应下架（enabled=false），不应被删除。"));
                    return new MembershipView(plan.getCode(), plan.getName(),
                            plan.getDailyTokenLimit(), plan.getMaxConcurrentTasks(),
                            sub.getExpireAt(), sub.getSourceOrderNo());
                });
    }

    @Transactional(readOnly = true)
    public List<PlanView> sellablePlans() {
        return plans.findByEnabledTrueOrderByPriceCentsAsc().stream().map(PlanView::of).toList();
    }

    @Transactional(readOnly = true)
    public List<MembershipOrder> ordersOf(Long userId) {
        return orders.findByUserIdOrderByIdDesc(userId);
    }

    /**
     * 记一次 LLM 调用。一次调用一行。{@code userId} 是云端用户 id。
     * 日切用 {@code agent.quota.zone-id}，默认 Asia/Shanghai。
     */
    @Transactional
    public void recordUsage(Long userId, long inputTokens, long outputTokens, int llmCalls) {
        if (userId == null || !users.existsById(userId)) {
            throw new BusinessException(ErrorCode.MEMBER_USER_NOT_FOUND, "用户不存在");
        }
        long input = Math.max(0, inputTokens);
        long output = Math.max(0, outputTokens);
        if (input == 0 && output == 0 && llmCalls <= 0) {
            return;
        }
        String planCode = current(userId).map(MembershipView::planCode).orElse("");
        if (planCode.length() > 32) {
            planCode = planCode.substring(0, 32);
        }
        MembershipUsageEvent row = new MembershipUsageEvent();
        row.setUserId(userId);
        row.setPlanCode(planCode);
        row.setInputTokens(input);
        row.setOutputTokens(output);
        row.setReportedAt(LocalDateTime.now(quotaZone));
        usageEvents.save(row);
    }

    /**
     * 额度判定视图。
     *
     * @param allowed        是否还能发起新任务
     * @param dailyLimitTokens 每日上限；0 表示不限
     * @param usedTokens     今日已用（输入 + 输出）
     * @param remainingTokens 剩余量；不限时为 -1
     * @param resetAt        额度重置日（次日零点，按 {@code quotaZone}）
     * @param reason         不允许时的可展示原因；允许时为空串
     */
    public record EntitlementView(boolean allowed, String planCode, long dailyLimitTokens,
                                  long usedTokens, long remainingTokens,
                                  LocalDate resetAt, String reason) {
    }

    /**
     * 判断该用户今天还能否发起新任务。
     *
     * <p>已用量取两处较大值：{@code user_daily_usage}（明细累加，新表）与
     * {@code membership_usage_events}（历史上报，旧表）。过渡期里两套数据可能一方有、一方没有，
     * 取大的那个更保守 —— 宁可提前拦，也不要因为统计口径切换而让实际超额。</p>
     *
     * <p>权威额度包含已用量和调用中的预占，账务服务通过用户行锁与调用预占串行。</p>
     */
    @Transactional
    public EntitlementView entitlementOf(Long userId) {
        LocalDate today = LocalDate.now(quotaZone);
        // 只查一次：limit 和 planCode 来自同一个订阅视图，查两次会多一次数据库往返。
        MembershipView membership = current(userId).orElse(null);
        long limit = membership == null ? 0L : membership.dailyTokenLimit();
        String planCode = membership == null ? "" : membership.planCode();

        long fromDetails = dailyUsage.tokensOn(userId, today);
        UsageSum legacy = usageEvents.sumBetween(userId,
                today.atStartOfDay(), today.plusDays(1).atStartOfDay());
        long fromEvents = legacy == null ? 0 : legacy.inputTokens() + legacy.outputTokens();
        long used = Math.max(fromDetails, fromEvents);
        long reserved = 0;
        if (tokenBudgets != null) {
            var balance = tokenBudgets.balance(userId);
            limit = balance.limitTokens();
            used = balance.usedTokens();
            reserved = balance.reservedTokens();
        }

        LocalDate resetAt = today.plusDays(1);
        if (limit <= 0) {
            return new EntitlementView(true, planCode, 0, used, -1, resetAt, "");
        }
        boolean allowed = used < limit && reserved < limit - used;
        long remaining = Math.max(0, limit - used - reserved);
        return new EntitlementView(allowed, planCode, limit, used, remaining, resetAt,
                allowed ? "" : "今日 token 额度已用完（" + used + " / " + limit + "），"
                        + resetAt + " 后恢复。");
    }

    /**
     * 今天的合计，以及含今天在内最近 {@value #USAGE_HISTORY_DAYS} 天的每次上报。
     * 明细最多 {@value #USAGE_DETAIL_LIMIT} 条，新的在前。
     */
    @Transactional(readOnly = true)
    public UsageView usageOf(Long userId) {
        LocalDate today = LocalDate.now(quotaZone);
        LocalDateTime start = today.atStartOfDay();
        LocalDateTime end = today.plusDays(1).atStartOfDay();
        LocalDateTime from = today.minusDays(USAGE_HISTORY_DAYS - 1L).atStartOfDay();
        UsageSum sum = usageEvents.sumBetween(userId, start, end);
        long input = sum == null ? 0 : sum.inputTokens();
        long output = sum == null ? 0 : sum.outputTokens();
        long calls = sum == null ? 0 : sum.llmCalls();
        List<UsageEventView> events = usageEvents
                .findByUserIdAndReportedAtGreaterThanEqualOrderByIdDesc(
                        userId, from, PageRequest.of(0, USAGE_DETAIL_LIMIT))
                .stream()
                .map(UsageEventView::of)
                .toList();
        long limit = current(userId).map(MembershipView::dailyTokenLimit).orElse(0L);
        int shownCalls = calls > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) calls;
        return new UsageView(today, limit, input, output, input + output, shownCalls, events);
    }

    /**
     * 下单。只落一条 PENDING 订单，不碰配额 —— 配额由支付回调触发。
     *
     * <p>金额在<b>下单时从套餐表抄一份</b>存进订单，之后不再跟套餐表联动。
     * 这样运营改价不会改变已下单未支付的订单金额（改价前后各有一笔，对账时能看清），
     * 也不会让"我下单时看到的是 39 元"这句话失去依据。
     */
    @Transactional
    public MembershipOrder createOrder(Long userId, String planCode) {
        MembershipPlan plan = plans.findByCode(planCode)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_PLAN_NOT_FOUND,
                        "套餐「" + planCode + "」不存在"));
        if (!plan.isEnabled()) {
            throw new BusinessException(ErrorCode.MEMBER_PLAN_DISABLED,
                    "套餐「" + plan.getName() + "」已下架");
        }
        if (!users.existsById(userId)) {
            throw new BusinessException(ErrorCode.MEMBER_USER_NOT_FOUND, "用户 " + userId + " 不存在");
        }

        MembershipOrder order = new MembershipOrder();
        order.setOrderNo(generateOrderNo());
        order.setUserId(userId);
        order.setPlanCode(plan.getCode());
        order.setAmountCents(plan.getPriceCents());
        order.setCurrency(plan.getCurrency());
        order.setStatus(MembershipOrder.Status.PENDING);
        order.setExpiresAt(LocalDateTime.now(quotaZone).plusMinutes(Math.max(1L, pendingOrderTtlMinutes)));
        MembershipOrder saved = orders.save(order);
        log.info("会员下单 orderNo={} userId={} plan={} amountCents={}",
                saved.getOrderNo(), userId, plan.getCode(), plan.getPriceCents());
        return saved;
    }

    /** Return recent pending orders after durably expiring any stale orders for this owner. */
    @Transactional
    public List<MembershipOrder> pendingOrdersOf(Long userId) {
        if (userId == null || !users.existsById(userId)) {
            throw new BusinessException(ErrorCode.MEMBER_USER_NOT_FOUND, "用户不存在");
        }
        LocalDateTime now = LocalDateTime.now(quotaZone);
        orders.expirePendingOrdersForUser(userId, now,
                MembershipOrder.Status.PENDING, MembershipOrder.Status.EXPIRED);
        return orders.findTop20ByUserIdAndStatusOrderByIdDesc(userId, MembershipOrder.Status.PENDING);
    }

    /** Cancel an owner's pending order; ownership mismatches intentionally look like not found. */
    @Transactional(noRollbackFor = ExpiredOrderException.class)
    public MembershipOrder cancelOrder(Long userId, String orderNo) {
        if (userId == null || orderNo == null || orderNo.isBlank()) {
            throw new BusinessException(ErrorCode.MEMBER_ORDER_NOT_FOUND, "订单不存在");
        }
        MembershipOrder order = orders.findByOrderNoForUpdate(orderNo)
                .filter(candidate -> userId != null && userId.equals(candidate.getUserId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_ORDER_NOT_FOUND, "订单不存在"));
        LocalDateTime now = LocalDateTime.now(quotaZone);
        if (order.getStatus() == MembershipOrder.Status.PENDING
                && (order.getExpiresAt() == null || !order.getExpiresAt().isAfter(now))) {
            order.setStatus(MembershipOrder.Status.EXPIRED);
            orders.save(order);
            throw new ExpiredOrderException("订单已过期，不能取消");
        }
        if (order.getStatus() != MembershipOrder.Status.PENDING) {
            throw new BusinessException(ErrorCode.MEMBER_ORDER_STATE_INVALID,
                    "订单当前状态是 " + order.getStatus() + "，不能取消");
        }
        order.setStatus(MembershipOrder.Status.CANCELED);
        return orders.save(order);
    }

    /**
     * Demo-only settlement. The web entry point is separately disabled by default and the
     * production readiness validator refuses to start with it enabled.
     */
    @Transactional(noRollbackFor = ExpiredOrderException.class)
    public MembershipOrder simulatePayment(Long userId, String orderNo) {
        if (userId == null || orderNo == null || orderNo.isBlank()) {
            throw new BusinessException(ErrorCode.MEMBER_ORDER_NOT_FOUND, "订单不存在");
        }
        MembershipOrder order = orders.findByOrderNoForUpdate(orderNo)
                .filter(candidate -> userId != null && userId.equals(candidate.getUserId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_ORDER_NOT_FOUND, "订单不存在"));
        LocalDateTime now = LocalDateTime.now(quotaZone);
        if (order.getStatus() == MembershipOrder.Status.PENDING
                && (order.getExpiresAt() == null || !order.getExpiresAt().isAfter(now))) {
            order.setStatus(MembershipOrder.Status.EXPIRED);
            orders.save(order);
            throw new ExpiredOrderException("订单已过期，不能确认支付");
        }
        return markPaid(orderNo, "SIMULATED", "SIMULATED-" + orderNo);
    }

    /** Periodically expire timed-out checkout rows even if their owners never revisit checkout. */
    @Scheduled(fixedDelayString = "${agent.account.membership.expire-sweep-ms:60000}")
    @Transactional
    public int expirePendingOrders() {
        return orders.expirePendingOrders(LocalDateTime.now(quotaZone),
                MembershipOrder.Status.PENDING, MembershipOrder.Status.EXPIRED);
    }

    /**
     * 标记订单已支付并让订阅生效。
     *
     * <p><b>幂等是必须的，不是优化。</b>支付渠道普遍会重复投递同一个成功回调 ——
     * 失败重试、多实例广播、人工补投都会造成重复。重复投递若不幂等，
     * 后果是同一笔钱开了两次会员，或者更糟：第二次把第一次的订阅置成 SUPERSEDED
     * 又建一条新的，账面上多出一个周期。
     *
     * <p>并发也要挡住：两条线程同时处理同一单时，都读到 PENDING 就会都去开订阅。
     * 所以这里用 {@code findByOrderNoForUpdate} 把同一单串行化 —— 拿不到锁的那条
     * 会在前一条提交后重新读到 PAID 走幂等分支。
     */
    @Transactional(noRollbackFor = ExpiredOrderException.class)
    public MembershipOrder markPaid(String orderNo, String channel, String channelTxnId) {
        MembershipOrder order = orders.findByOrderNoForUpdate(orderNo)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_ORDER_NOT_FOUND,
                        "订单「" + orderNo + "」不存在"));

        if (order.getStatus() == MembershipOrder.Status.PAID) {
            log.info("重复的支付回调，按幂等成功返回 orderNo={} channel={} txnId={}",
                    orderNo, channel, channelTxnId);
            return order;
        }
        if (order.getStatus() != MembershipOrder.Status.PENDING) {
            throw new BusinessException(ErrorCode.MEMBER_ORDER_STATE_INVALID,
                    "订单「" + orderNo + "」当前状态是 " + order.getStatus() + "，不能标记为已支付");
        }

        if (order.getExpiresAt() == null || !order.getExpiresAt().isAfter(LocalDateTime.now(quotaZone))) {
            order.setStatus(MembershipOrder.Status.EXPIRED);
            orders.save(order);
            throw new ExpiredOrderException("订单「" + orderNo + "」已过期，不能再确认支付");
        }

        MembershipPlan plan = plans.findByCode(order.getPlanCode())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_PLAN_NOT_FOUND,
                        "订单「" + orderNo + "」引用的套餐「" + order.getPlanCode() + "」不存在"));
        User user = users.findById(order.getUserId())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_USER_NOT_FOUND,
                        "订单「" + orderNo + "」引用的用户 " + order.getUserId() + " 不存在"));

        order.setStatus(MembershipOrder.Status.PAID);
        order.setChannel(channel);
        order.setChannelTxnId(channelTxnId);
        order.setPaidAt(LocalDateTime.now());

        applyPlan(order.getUserId(), user.getTenantId(), plan, orderNo);
        return order;
    }

    /**
     * 让一个套餐真正生效：把旧订阅收起、落新订阅、写入配额上限。
     *
     * <p>旧订阅置为 {@code SUPERSEDED} 而不是删除：升级与续费的历史是账单的依据，
     * 删掉之后"这个人上个月买过什么"就再也查不出来了，而对账恰恰是几个月后的事。
     *
     * <p><b>调用方必须已在事务内</b>：这里先锁住 tenant 行，再完成订阅切换和
     * 兼容字段写入，避免并发订单让订阅状态出现竞争。
     */
    @Transactional
    public MembershipSubscription applyPlan(Long userId, Long tenantId, MembershipPlan plan,
                                           String sourceOrderNo) {
        LocalDateTime now = LocalDateTime.now(quotaZone);

        /*
         * The tenant row is the serialization point for all plan changes belonging
         * to that tenant.  It must be locked before reading ACTIVE subscriptions:
         * otherwise two concurrent transactions can both observe the same old
         * subscription, both mark it SUPERSEDED, and both insert a new ACTIVE row.
         * Keeping the lock for the whole transaction also makes the quota write and
         * the subscription transition one atomic state change to agent callers.
         */
        Tenant tenant = tenants.findByIdForUpdate(tenantId)
                .orElseThrow(() -> new IllegalStateException(
                        "租户 " + tenantId + " 不存在，无法写入配额上限（用户 " + userId + "）"));

        subscriptions.expireActiveSubscriptions(userId, MembershipSubscription.Status.ACTIVE,
                MembershipSubscription.Status.EXPIRED, now);
        MembershipSubscription current = subscriptions
                .findFirstByUserIdAndStatusOrderByIdDesc(userId, MembershipSubscription.Status.ACTIVE)
                .orElse(null);
        List<MembershipSubscription> active = subscriptions
                .findByUserIdAndStatus(userId, MembershipSubscription.Status.ACTIVE);
        LocalDateTime effectiveStart = now;
        if (current != null && current.getExpireAt() != null && current.getExpireAt().isAfter(effectiveStart)) {
            effectiveStart = current.getExpireAt();
        }
        for (MembershipSubscription old : active) {
            if (old.getExpireAt() != null && old.getExpireAt().isAfter(effectiveStart)) {
                effectiveStart = old.getExpireAt();
            }
            old.setStatus(MembershipSubscription.Status.SUPERSEDED);
        }

        MembershipSubscription sub = new MembershipSubscription();
        sub.setUserId(userId);
        sub.setTenantId(tenantId);
        sub.setPlanCode(plan.getCode());
        sub.setStatus(MembershipSubscription.Status.ACTIVE);
        sub.setStartedAt(now);
        // durationDays <= 0 表示永久（free 档是这种）。用 null 而不是 now+100年：
        // 后者会在任何按时间排序或比较的地方表现成一个很像真实日期的值，
        // 以后排查"这个会员到底什么时候到期"时要先搞清楚 2126 年是什么意思。
        sub.setExpireAt(plan.getDurationDays() <= 0 ? null
                : effectiveStart.plusDays(plan.getDurationDays()));
        sub.setSourceOrderNo(sourceOrderNo);
        subscriptions.save(sub);

        // Membership is a per-user entitlement. Never overwrite the tenant-wide shared quota.
        User entitledUser = users.findByIdForUpdate(userId)
                .orElseThrow(() -> new IllegalStateException("用户 " + userId + " 不存在，无法写入会员权益"));
        entitledUser.setMembershipDailyTokenLimit(plan.getDailyTokenLimit());
        entitledUser.setMembershipMaxConcurrentTasks(plan.getMaxConcurrentTasks());
        entitledUser.setMembershipExpiresAt(sub.getExpireAt());
        users.save(entitledUser);

        log.info("会员生效 userId={} tenantId={} plan={} planTokenReference={} expireAt={} 替换掉的旧订阅={} 条",
                userId, tenantId, plan.getCode(), plan.getDailyTokenLimit(), sub.getExpireAt(), active.size());
        return sub;
    }

    /**
     * 单号：{@code MA} + 时间戳 + 6 位随机。
     *
     * <p>时间前缀是为了人工按日期检索（对账时最常做的事），随机后缀是为了避免
     * 同一毫秒内的多单撞号。真正的唯一性由 {@code uk_membership_orders_order_no} 兜底 ——
     * 这个方法的输出不需要做到数学上唯一，它只需让碰撞在实践中不发生，
     * 而万一发生了，唯一索引会让它变成一次明确的插入失败，而不是两笔订单互相覆盖。
     */
    private static String generateOrderNo() {
        String ts = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(LocalDateTime.now());
        int rand = ThreadLocalRandom.current().nextInt(1_000_000);
        return String.format("MA%s%06d", ts, rand);
    }
}
