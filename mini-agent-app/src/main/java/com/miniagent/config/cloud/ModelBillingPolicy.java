package com.miniagent.config.cloud;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Model billing is independent from the account service used for login. */
@Component
public final class ModelBillingPolicy {
    private final String mode;

    public ModelBillingPolicy(@Value("${agent.quota.billing-mode:account}") String mode) {
        if (!"account".equals(mode) && !"byok".equals(mode)) {
            throw new IllegalArgumentException("agent.quota.billing-mode must be account or byok");
        }
        this.mode = mode;
    }

    public boolean accountMetered() { return "account".equals(mode); }
    public String mode() { return mode; }
    public static ModelBillingPolicy accountDefault() { return new ModelBillingPolicy("account"); }
}
