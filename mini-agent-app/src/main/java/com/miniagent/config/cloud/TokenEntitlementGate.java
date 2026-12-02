package com.miniagent.config.cloud;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import com.miniagent.common.ErrorCode;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Task admission rechecks the account authority. Configured-account failures reject new work;
 * each provider attempt is independently reserved by {@link CloudModelTokenBudget}.
 */
@Component
public class TokenEntitlementGate {

    private static final Logger log = LoggerFactory.getLogger(TokenEntitlementGate.class);

    private final ObjectProvider<CloudMembershipClient> clients;
    private final ModelBillingPolicy billing;
    private final AtomicLong failedQueryCount = new AtomicLong();
    @Value("${agent.quota.zone-id:Asia/Shanghai}")
    private String quotaZoneId = "Asia/Shanghai";

    public TokenEntitlementGate(ObjectProvider<CloudMembershipClient> clients) {
        this(clients, ModelBillingPolicy.accountDefault());
    }

    @Autowired
    public TokenEntitlementGate(ObjectProvider<CloudMembershipClient> clients, ModelBillingPolicy billing) {
        this.clients = clients;
        this.billing = billing;
    }

    /** A lookup failure is not proof that the daily quota has been exhausted. */
    public record Decision(String code, String message, int httpStatus, Long retryAfterSeconds) {
        public boolean allowed() { return httpStatus == 200; }
        public static Decision allow() { return new Decision("ALLOWED", null, 200, null); }
    }

    /**
     * @return null 表示允许发起任务；非 null 是可以直接展示给用户的拒绝原因
     */
    public String rejectionReason(Long userId) {
        return admission(userId).message();
    }

    public Decision admission(Long userId) {
        if (userId == null || !billing.accountMetered()) return Decision.allow();
        CloudMembershipClient client = clients.getIfAvailable();
        // 桌面形态默认不配云端账号服务：没有额度体系，直接放行。
        if (client == null || !client.configured()) return Decision.allow();

        try {
            CloudMembershipClient.EntitlementView view = client.entitlementForLocalUser(userId);
            if (view == null) return unavailable();
            if (view.allowed()) return Decision.allow();
            return new Decision("TOKEN_QUOTA_EXCEEDED", safeReason(view), 429, retryAt(view.resetAt()));
        } catch (RuntimeException unreachable) {
            long count = failedQueryCount.incrementAndGet();
            // 只在前几次和每 100 次打 warn：账号服务长期不可达会持续失败，
            // 每次都打会把日志刷满。
            if (count <= 3 || count % 100 == 0) {
                log.warn("额度查询失败，拒绝新的模型调用（累计 {} 次）: type={} code={}", count,
                        unreachable.getClass().getSimpleName(), unreachable instanceof CloudAccountException cloud
                                ? cloud.errorCode().getCode() : "UNKNOWN");
            }
            if (unreachable instanceof CloudAccountException cloud) {
                if (cloud.errorCode() == ErrorCode.MEMBER_INTERNAL_KEY_MISSING
                        || cloud.errorCode() == ErrorCode.AUTH_CLOUD_NOT_CONFIGURED) {
                    return new Decision("TOKEN_QUOTA_CONFIGURATION_ERROR",
                            "模型计费服务尚未配置完成，请联系管理员检查计费方式和服务凭证", 503, null);
                }
                if (cloud.errorCode() == ErrorCode.AUTH_SESSION_INVALID
                        || cloud.errorCode() == ErrorCode.AUTH_FORBIDDEN
                        || cloud.getCause() instanceof org.springframework.web.client.RestClientResponseException response
                            && response.getStatusCode().value() == 401) {
                    return new Decision("TOKEN_QUOTA_AUTHENTICATION_REQUIRED",
                            "云端账号认证已失效，请重新登录后重试", 401, null);
                }
            }
            return unavailable();
        }
    }

    private static Decision unavailable() {
        return new Decision("TOKEN_QUOTA_UNAVAILABLE", "暂时无法确认 Token 额度，请稍后重试", 503, 5L);
    }

    private Long retryAt(String resetAt) {
        try {
            ZoneId zone = ZoneId.of(quotaZoneId);
            long seconds = Duration.between(ZonedDateTime.now(zone),
                    LocalDate.parse(resetAt).atStartOfDay(zone)).getSeconds();
            return seconds > 0 ? seconds : null;
        } catch (RuntimeException invalidReset) {
            // Do not invent a midnight deadline for an unknown or stale reset.
            return null;
        }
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
