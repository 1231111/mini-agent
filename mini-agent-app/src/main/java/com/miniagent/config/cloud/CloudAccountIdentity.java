package com.miniagent.config.cloud;

import com.miniagent.common.ErrorCode;
import com.miniagent.config.entity.User;
import com.miniagent.config.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The only conversion from an authenticated local principal to account-service identity. */
@Component
public class CloudAccountIdentity {
    public record Identity(long localUserId, long accountUserId, String agentToken) {}
    private final UserRepository users;
    private final boolean sharedDatabase;

    public CloudAccountIdentity(UserRepository users,
                               @Value("${agent.auth.cloud.shared-database:false}") boolean sharedDatabase) {
        this.users = users;
        this.sharedDatabase = sharedDatabase;
    }

    public Identity resolve(Long localUserId) {
        User user = localUserId == null ? null : users.findById(localUserId).orElse(null);
        if (user == null || !user.isEnabled()) throw invalid();
        long accountUserId;
        try {
            accountUserId = sharedDatabase ? localUserId : Long.parseLong(user.getExternalId().trim());
        } catch (RuntimeException malformed) { throw invalid(); }
        if (accountUserId <= 0) throw invalid();
        return new Identity(localUserId, accountUserId, user.getCloudAgentToken());
    }

    public boolean sharedDatabase() { return sharedDatabase; }

    private static CloudAccountException invalid() {
        return new CloudAccountException(ErrorCode.AUTH_FORBIDDEN, "当前账号未关联有效的云端身份，请重新登录");
    }
}
