package com.miniagent.web;

import com.miniagent.common.ApiResponse;
import com.miniagent.config.cloud.CloudMembershipClient;
import com.miniagent.config.cloud.ModelBillingPolicy;
import com.miniagent.config.security.CurrentUser;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 当前用户的每日额度视图。身份来自签名会话，不接受外部传 userId。
 *
 * <p>数据源是账号服务 —— 本地不再保存用户日用量，只保留账号服务给出的结论。
 * 额度只按会员套餐计算，没有租户级额度。</p>
 */
@RestController
@RequestMapping(value = "/api/me", produces = MediaType.APPLICATION_JSON_VALUE)
public class UserTokenQuotaController {

    @Autowired private CurrentUser currentUser;
    @Autowired private ObjectProvider<CloudMembershipClient> clients;
    @Autowired private ModelBillingPolicy billingPolicy = ModelBillingPolicy.accountDefault();

    @GetMapping("/token-quota")
    public ApiResponse<Map<String, Object>> tokenQuota() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!billingPolicy.accountMetered()) {
            out.put("availableTokens", null);
            out.put("available", true);
            out.put("usedTokens", 0L);
            out.put("dailyLimitTokens", null);
            out.put("reservedTokens", 0L);
            out.put("source", "byok");
            out.put("message", "使用自带模型 API Key，模型费用由模型提供商直接结算");
            return ApiResponse.ok(out);
        }
        CloudMembershipClient client = clients.getIfAvailable();
        if (client == null || !client.configured()) {
            // 桌面形态没有配置账号服务：没有额度体系，界面按「不限」展示。
            out.put("availableTokens", null);
            out.put("available",true);
            out.put("usedTokens",0L);
            out.put("dailyLimitTokens",0L);
            out.put("reservedTokens",0L);
            out.put("source", "none");
            return ApiResponse.ok(out);
        }
        try {
            CloudMembershipClient.EntitlementView view = client.entitlementForLocalUser(currentUser.userId());
            // remainingTokens 为 -1 表示不限；前端用 null 区分「不限」和「0 剩余」。
            out.put("availableTokens", view.remainingTokens() < 0 ? null : view.remainingTokens());
            out.put("dailyLimitTokens", view.dailyLimitTokens());
            out.put("usedTokens", view.usedTokens());
            out.put("reservedTokens",view.dailyLimitTokens()>0?Math.max(0,
                    view.dailyLimitTokens()-view.usedTokens()-Math.max(0,view.remainingTokens())):0L);
            out.put("available",true);
            out.put("resetAt", view.resetAt());
            out.put("source", "account");
        } catch (RuntimeException unreachable) {
            // Unavailable authority is distinct from both zero quota and unlimited desktop use.
            out.put("availableTokens", 0L);
            out.put("available", false);
            out.put("message", "暂时无法确认 Token 额度，请稍后重试");
            out.put("source", "unreachable");
        }
        return ApiResponse.ok(out);
    }
}
