package com.miniagent.config.cloud;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Task admission rechecks the account authority. Configured-account failures reject new work;
 * each provider attempt is independently reserved by {@link CloudModelTokenBudget}.
 */
@Component
public class TokenEntitlementGate {

    private static final Logger log = LoggerFactory.getLogger(TokenEntitlementGate.class);

    private final ObjectProvider<CloudMembershipClient> clients;
    private final AtomicLong failedQueryCount = new AtomicLong();

    public TokenEntitlementGate(ObjectProvider<CloudMembershipClient> clients) {
        this.clients = clients;
    }

    /**
     * @return null 表示允许发起任务；非 null 是可以直接展示给用户的拒绝原因
     */
    public String rejectionReason(Long userId) {
        if (userId == null) return null;
        CloudMembershipClient client = clients.getIfAvailable();
        // 桌面形态默认不配云端账号服务：没有额度体系，直接放行。
        if (client == null || !client.configured()) return null;

        String reason;
        try {
            CloudMembershipClient.EntitlementView view = client.entitlementForLocalUser(userId);
            reason = view == null ? "暂时无法确认 Token 额度，请稍后重试" : view.allowed() ? null : safeReason(view);
        } catch (RuntimeException unreachable) {
            long count = failedQueryCount.incrementAndGet();
            // 只在前几次和每 100 次打 warn：账号服务长期不可达会持续失败，
            // 每次都打会把日志刷满。
            if (count <= 3 || count % 100 == 0) {
                log.warn("额度查询失败，拒绝新的模型调用（累计 {} 次）: {}", count, unreachable.getMessage());
            }
            return "暂时无法确认 Token 额度，请稍后重试";
        }

        return reason;
    }

    /** 额度变化后（例如用户刚充值）主动失效，让下一次任务立刻用新状态判定。 */
    public void invalidate(Long userId) { /* No cache: the next admission always rechecks. */ }

    public long failedQueryCount() { return failedQueryCount.get(); }
    /** Compatibility name retained for existing metrics clients; these failures now reject work. */
    @Deprecated public long failOpenCount() { return failedQueryCount.get(); }

    private static String safeReason(CloudMembershipClient.EntitlementView view) {
        String reason = view.reason();
        if (reason != null && !reason.isBlank()) return reason;
        // 服务端没给文案时的兜底：至少说明是哪条额度、什么时候恢复，别让用户只看到「失败」。
        return "今日 token 额度已用完（" + view.usedTokens() + " / " + view.dailyLimitTokens()
                + "），" + (view.resetAt() == null ? "次日" : view.resetAt()) + " 后恢复。";
    }
}
