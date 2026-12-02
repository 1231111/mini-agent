package com.miniagent.config.cloud;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.miniagent.config.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 账号服务会员端点的 HTTP 客户端。
 *
 * <p>它与 {@link CloudAccountClient} 打同一个 base-url（账号服务），区别只有两点：
 * <ul>
 *   <li>常规会员端点接受客户机 {@code X-Agent-Token} 或服务间凭证；客户机令牌由
 *       账号服务验证并绑定本人，管理和计费端点另需各自独立服务凭证：</li>
 *   <li>调用方必须先把用户自己的 token 验掉，从中取出 userId 再传过去。
 *       {@code userId} 是调用方<b>担保</b>的，这是整个设计里最需要守住的边界，
 *       详见 app 侧 {@code MembershipController} 的说明。</li>
 * </ul>
 *
 * <h3>为什么不复用 RestClient 的自动反序列化</h3>
 *
 * <p>与 {@link CloudAccountClient} 同因：账号服务的业务失败是 <b>HTTP 200 + success:false</b>，
 * 直接 {@code body(SomeType.class)} 会把失败响应当成数据来解析，
 * 结果是"套餐不存在"变成一个 null 字段而不是一条错误。
 * 所以这里收 {@code byte[]} 自己解包。
 */
@Component
public class CloudMembershipClient {

    private static final Logger log = LoggerFactory.getLogger(CloudMembershipClient.class);

    private static final String HEADER_INTERNAL_KEY = "X-Account-Internal-Key";
    private static final String HEADER_AGENT_TOKEN = "X-Agent-Token";

    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String internalKey;
    /**
     * 本地用户表：用来取账号服务签发的客户机令牌。
     * 取不到（例如在异步上报线程上）时不带头，退回全局 internal-key。
     */
    @Autowired
    private UserRepository users;
    @Autowired private CloudAccountIdentity identities;
    @Value("${agent.auth.cloud.admin-key:}")
    private String adminKey = "";
    @Value("${agent.auth.cloud.billing-key:}")
    private String billingKey = "";
    private final RestClient client;

    public CloudMembershipClient(
            ObjectMapper objectMapper,
            @Value("${agent.auth.cloud.base-url:}") String baseUrl,
            @Value("${agent.auth.cloud.internal-key:}") String internalKey,
            @Value("${agent.auth.cloud.connect-timeout-ms:3000}") int connectTimeoutMs,
            @Value("${agent.auth.cloud.read-timeout-ms:10000}") int readTimeoutMs) {
        this.objectMapper = objectMapper;
        this.baseUrl = normalize(baseUrl);
        this.internalKey = internalKey == null ? "" : internalKey.trim();

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        this.client = RestClient.builder().requestFactory(factory).build();

        // 判断用归一化后的字段，不用构造函数参数：参数可能是 "  " 这种只有空白的值，
        // 那时 isEmpty() 为 false、normalize() 之后才是空 —— 会走进"已配置"分支，
        // 于是日志说已配好、实际运行时一调用就报未配置。两处结论必须来自同一个值。
        if (this.baseUrl.isEmpty()) {
            log.info("会员服务: 未配置（agent.auth.cloud.base-url 为空）—— 会员端点不可用");
        } else if (this.internalKey.isEmpty()) {
            log.info("会员服务: 已配 base-url，常规会员请求使用客户机令牌；"
                    + "服务间上报尚未配置 agent.auth.cloud.internal-key");
        } else {
            log.info("会员服务: {}（服务间密钥已配置）", this.baseUrl);
        }
    }

    private static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String v = raw.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    /** 服务间会员上报是否可用；客户机认证按每个请求单独判断。 */
    public boolean available() {
        return !baseUrl.isEmpty() && !internalKey.isEmpty();
    }

    /** A configured but broken account service must not look like desktop BYOK mode. */
    public boolean configured() { return !baseUrl.isEmpty(); }

    public EntitlementView entitlementForLocalUser(Long localUserId) {
        var identity = identities.resolve(localUserId);
        return call("GET", "/api/membership/entitlement?userId=" + identity.accountUserId(), null,
                new TypeReference<Envelope<EntitlementView>>() {}, identity.agentToken());
    }

    public void updateQuotaForLocalUser(Long localUserId, Long override) {
        // The caller already locks this same users row in shared-database mode.
        if (identities.sharedDatabase()) return;
        var identity = identities.resolve(localUserId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", identity.accountUserId());
        body.put("dailyTokenLimitOverride", override);
        // This is a trusted server administration call, never a device-token request.
        call("POST", "/api/membership/admin/user-quota", body,
                new TypeReference<Envelope<Object>>() {}, null);
    }

    public BudgetReceipt reserveBudget(Long localUserId,String requestId,long tokens) {
        var identity=identities.resolve(localUserId);
        return budgetCall("reserve",identity,requestId,Map.of("tokens",tokens));
    }

    public BudgetReceipt settleBudget(Long localUserId,String requestId,long actualTokens) {
        var identity=identities.resolve(localUserId);
        return budgetCall("settle",identity,requestId,Map.of("actualTokens",actualTokens));
    }

    public BudgetReceipt releaseBudget(Long localUserId,String requestId,boolean uncertain) {
        var identity=identities.resolve(localUserId);
        return budgetCall("release",identity,requestId,Map.of("uncertain",uncertain));
    }

    /** Retry against the immutable account owner saved before provider dispatch. */
    public BudgetReceipt settleBudgetForAccount(long accountUserId,String requestId,long actualTokens) {
        return budgetCall("settle",new CloudAccountIdentity.Identity(0,accountUserId,null),requestId,
                Map.of("actualTokens",actualTokens));
    }
    public BudgetReceipt releaseBudgetForAccount(long accountUserId,String requestId,boolean uncertain) {
        return budgetCall("release",new CloudAccountIdentity.Identity(0,accountUserId,null),requestId,
                Map.of("uncertain",uncertain));
    }

    private BudgetReceipt budgetCall(String operation,CloudAccountIdentity.Identity identity,
                                     String requestId,Map<String,Object> values) {
        Map<String,Object> body=new LinkedHashMap<>(values);
        body.put("userId",identity.accountUserId());body.put("requestId",requestId);
        return call("POST","/api/membership/token-budget/"+operation,body,
                new TypeReference<Envelope<BudgetReceipt>>() {},null);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BudgetReceipt(String requestId,String status,long reservedTokens,long actualTokens) {}

    public Object reconcileBudget(Long localUserId,String requestId,long actualTokens,
                                  String actor,String reason) {
        var identity=identities.resolve(localUserId);
        return call("POST","/api/membership/admin/token-budget/reconcile",Map.of(
                "userId",identity.accountUserId(),"requestId",requestId,"actualTokens",actualTokens,
                "actor",actor,"reason",reason),new TypeReference<Envelope<Object>>() {},null);
    }

    public List<BudgetReservationView> pendingBudgetReservations(Long localUserId) {
        var identity=identities.resolve(localUserId);
        return call("GET","/api/membership/admin/token-budget/pending?userId="+identity.accountUserId(),null,
                new TypeReference<Envelope<List<BudgetReservationView>>>() {},null);
    }

    public List<Object> budgetAudit(Long localUserId,String requestId) {
        var identity=identities.resolve(localUserId);
        return call("GET","/api/membership/admin/token-budget/audit?userId="+identity.accountUserId()
                +"&requestId="+java.net.URLEncoder.encode(requestId,StandardCharsets.UTF_8),null,
                new TypeReference<Envelope<List<Object>>>() {},null);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BudgetReservationView(Long userId,String requestId,String status,long reservedTokens,
            long actualTokens,java.time.LocalDate usageDay,java.time.LocalDateTime createdAt,long ageSeconds) {}

    // ==================== 对外的三个能力 ====================

    public List<PlanView> plans() {
        return call("GET", "/api/membership/plans", null, new TypeReference<Envelope<List<PlanView>>>() {
        });
    }

    /**
     * 额度判定。客户机在任务开始前调一次，判断还能不能继续。
     *
     * <p>账号服务不可达时抛 {@code CloudAccountException}，由调用方决定是放行还是拒绝 ——
     * 这里不做「失败即拒绝」的判断，那是业务策略不是传输层的职责。</p>
     */
    public EntitlementView entitlement(Long userId) {
        return call("GET", "/api/membership/entitlement?userId=" + userId, null,
                new TypeReference<Envelope<EntitlementView>>() {
                });
    }

    public MembershipView current(Long userId) {
        return call("GET", "/api/membership/current?userId=" + userId, null,
                new TypeReference<Envelope<MembershipView>>() {
                });
    }

    public OrderView createOrder(Long userId, String planCode) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", userId);
        body.put("planCode", planCode);
        return call("POST", "/api/membership/orders", body, new TypeReference<Envelope<OrderView>>() {
        });
    }

    /** Retrieve the authenticated user's pending checkouts so a page refresh can resume them. */
    public List<OrderView> pendingOrders(Long userId) {
        return call("GET", "/api/membership/orders?userId=" + userId, null,
                new TypeReference<Envelope<List<OrderView>>>() {});
    }

    public OrderView cancelOrder(Long userId, String orderNo) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", userId);
        body.put("orderNo", orderNo);
        return call("POST", "/api/membership/orders/cancel", body,
                new TypeReference<Envelope<OrderView>>() {});
    }

    /** Explicit mock checkout only; account service independently gates this endpoint by configuration. */
    public OrderView simulatePayment(Long userId, String orderNo) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", userId);
        body.put("orderNo", orderNo);
        return call("POST", "/api/membership/simulate-payment", body,
                new TypeReference<Envelope<OrderView>>() {});
    }

    /** 上报一次 LLM 调用。账号服务按云端用户、按天累加。 */
    public void reportUsage(long userId, long inputTokens, long outputTokens, int llmCalls) {
        reportUsage(null, userId, inputTokens, outputTokens, llmCalls);
    }

    /** Report one idempotent model-call usage event from the durable outbox. */
    public void reportUsage(String eventId, long userId, long inputTokens, long outputTokens, int llmCalls) {
        reportUsage(eventId,userId,inputTokens,outputTokens,llmCalls,false);
    }

    public void reportUsage(String eventId,long userId,long inputTokens,long outputTokens,int llmCalls,boolean budgeted) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (eventId != null && !eventId.isBlank()) body.put("eventId", eventId);
        body.put("userId", userId);
        body.put("inputTokens", inputTokens);
        body.put("outputTokens", outputTokens);
        body.put("llmCalls", llmCalls);
        body.put("budgeted",budgeted);
        call("POST", "/api/membership/usage", body, new TypeReference<Envelope<Void>>() {},null);
    }

    /**
     * 上报一次调用的明细（模型、首 token、耗时等）。
     *
     * <p>与 {@link #reportUsage} 的区别：那个是按天的汇总事件，只有输入/输出两个数；
     * 这个一行对应一次调用，账号服务按 {@code requestId} 幂等，重复上报不会重复计数。</p>
     *
     * <p>账号服务是独立部署的，这个方法在网络不可达时会抛 {@code CloudAccountException}；
     * 调用方必须自己决定是否吞掉 —— 记账失败不该让对话失败。</p>
     */
    public void reportCallUsage(Map<String, Object> body) {
        var identity=identities.resolve(((Number)body.get("userId")).longValue());
        Map<String,Object> cloudBody=new LinkedHashMap<>(body);
        cloudBody.put("userId",identity.accountUserId());
        call("POST", "/api/membership/usage/calls/record", cloudBody, new TypeReference<Envelope<Void>>() {},null);
    }

    /**
     * 当前用户的服务令牌；没有当前用户、或本地还没保存令牌时返回 null。
     *
     * <p>查的是本机 H2 的一行主键，代价可以忽略，因此不做缓存 ——
     * 缓存会让「重新登录后立刻生效」变成「最多 5 分钟后才生效」。</p>
     */
    private String currentAgentToken() {
        try {
            Long userId = com.miniagent.common.context.OwnerContext.currentUserId();
            if (userId == null) return null;
            return users.findById(userId)
                    .map(com.miniagent.config.entity.User::getCloudAgentToken)
                    .filter(token -> token != null && !token.isBlank())
                    .orElse(null);
        } catch (RuntimeException ignored) {
            // 取令牌失败不能阻断业务调用：退回全局密钥，服务端仍能认证。
            return null;
        }
    }

    // ==================== 传输与解包 ====================

    private <T> T call(String method, String path, Object body, TypeReference<Envelope<T>> type) {
        return call(method, path, body, type, currentAgentToken());
    }

    private <T> T call(String method, String path, Object body, TypeReference<Envelope<T>> type,
                       String agentToken) {
        if (baseUrl.isEmpty()) {
            throw new CloudAccountException(ErrorCode.AUTH_CLOUD_NOT_CONFIGURED,
                    "未配置云端账号服务（agent.auth.cloud.base-url）");
        }
        boolean administration = path.startsWith("/api/membership/admin/");
        boolean tokenBudget = path.startsWith("/api/membership/token-budget/");
        boolean usageWrite = "POST".equals(method)
                && (path.equals("/api/membership/usage") || path.startsWith("/api/membership/usage/"));
        boolean trustedUsage = path.equals("/api/membership/usage/calls/record")
                || (path.equals("/api/membership/usage") && body instanceof Map<?, ?> usage
                    && Boolean.TRUE.equals(usage.get("budgeted")));
        // A device token may authenticate only ordinary membership operations.
        // Never let it accompany, replace or downgrade a privileged service credential.
        String deviceToken = !administration && !tokenBudget && !usageWrite
                && path.startsWith("/api/membership/") && agentToken != null && !agentToken.isBlank()
                ? agentToken.trim() : null;
        if (administration && (adminKey == null || adminKey.isBlank()))
            throw new CloudAccountException(ErrorCode.MEMBER_INTERNAL_KEY_MISSING,
                    "未配置独立账号服务管理凭证");
        if ((tokenBudget || trustedUsage) && (billingKey == null || billingKey.isBlank()))
            throw new CloudAccountException(ErrorCode.MEMBER_INTERNAL_KEY_MISSING,
                    "未配置独立账号服务计费凭证");
        // Trusted usage still traverses the ordinary service authentication gate
        // at the account server, in addition to its independent billing check.
        if (!administration && !tokenBudget && deviceToken == null && internalKey.isEmpty())
            throw new CloudAccountException(ErrorCode.MEMBER_INTERNAL_KEY_MISSING,
                    usageWrite ? "未配置服务间凭证，用量上报不能使用客户机令牌"
                            : "未提供客户机令牌或服务间凭证，会员请求无法认证");

        byte[] raw;
        try {
            RestClient.RequestBodySpec spec = client.method(org.springframework.http.HttpMethod.valueOf(method))
                    .uri(baseUrl + path);
            if (!internalKey.isEmpty()) spec = spec.header(HEADER_INTERNAL_KEY, internalKey);
            if (administration) {
                spec=spec.header("X-Account-Admin-Key",adminKey);
            }
            if (tokenBudget || trustedUsage) {
                spec=spec.header("X-Account-Billing-Key",billingKey);
            }
            if (deviceToken != null) spec = spec.header(HEADER_AGENT_TOKEN, deviceToken);
            raw = ("POST".equals(method)
                    ? spec.contentType(MediaType.APPLICATION_JSON).body(body)
                    : spec)
                    .retrieve()
                    .body(byte[].class);
        } catch (ResourceAccessException e) {
            // 与 CloudAccountClient 同理：地址只进日志。这条 message 会经 ApiResponse 返回给
            // 登录态的普通用户，而账号服务的部署位置不是他们需要知道的信息。
            log.warn("会员服务不可达: baseUrl={} path={} cause={}", baseUrl, path, rootMessage(e));
            throw new CloudAccountException(ErrorCode.AUTH_CLOUD_UNREACHABLE,
                    "无法连接账号服务：" + rootMessage(e), e);
        } catch (RestClientResponseException e) {
            // 403 多半是密钥不一致；503 是账号服务那边没配 internal-key。
            // 两者在日志里必须能区分，否则排查会从"改本机配置"开始，方向就错了。
            log.warn("会员服务返回 HTTP {}: path={}", e.getStatusCode().value(), path);
            throw new CloudAccountException(ErrorCode.AUTH_CLOUD_REJECTED,
                    "账号服务返回 HTTP " + e.getStatusCode().value(), e);
        }

        String text = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        Envelope<T> envelope;
        try {
            envelope = objectMapper.readValue(text, type);
        } catch (Exception e) {
            throw new CloudAccountException(ErrorCode.AUTH_CLOUD_INVALID_RESPONSE,
                    "账号服务返回的不是合法 JSON", e);
        }
        if (envelope == null) {
            throw new CloudAccountException(ErrorCode.AUTH_CLOUD_INVALID_RESPONSE,
                    "账号服务返回了空响应");
        }
        if (!envelope.success()) {
            // 错误码原样透传（MEMBER.01.01 套餐不存在 等），映射不到才退回兜底码。
            ErrorCode mapped = ErrorCode.ofCode(envelope.code());
            throw new CloudAccountException(mapped != null ? mapped : ErrorCode.AUTH_CLOUD_REJECTED,
                    envelope.message());
        }
        return envelope.data();
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return (msg == null || msg.isBlank()) ? cur.getClass().getSimpleName() : msg;
    }

    /**
     * {@code ApiResponse} 的解包容器。
     *
     * <p>{@code ignoreUnknown} 不是可选项：账号服务以后往 {@code data} 里加字段
     * （比如"会员到期前 7 天提醒"），这里不该因为不认识就整条失败。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Envelope<T>(boolean success, String code, String message, T data) {
    }

    // ==================== 与账号服务对应的视图 ====================
    // 字段名必须与账号服务侧逐个对齐 —— 这些名字就是线上契约。

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PlanView(String code, String name, long dailyTokenLimit, int maxConcurrentTasks,
                           long priceCents, String currency, int durationDays) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    /**
     * 额度视图。{@code resetAt} 用字符串接收（ISO 日期），避免为这一处引 Jackson 的日期配置。
     * {@code remainingTokens} 为 -1 表示不限。
     */
    public record EntitlementView(boolean allowed, String planCode, long dailyLimitTokens,
                                  long usedTokens, long remainingTokens,
                                  String resetAt, String reason) {
    }

    public record MembershipView(String planCode, String planName, long dailyTokenLimit,
                                 int maxConcurrentTasks, LocalDateTime expireAt,
                                 String sourceOrderNo) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OrderView(Long orderId, String orderNo, Long userId, String planCode,
                            long amountCents, String currency, String status,
                            String channel, String channelTxnId, LocalDateTime paidAt,
                            LocalDateTime expiresAt) {
    }
}
