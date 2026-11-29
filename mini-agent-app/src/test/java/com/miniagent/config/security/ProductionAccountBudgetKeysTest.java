package com.miniagent.config.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.ArrayList;
import static org.assertj.core.api.Assertions.assertThat;

class ProductionAccountBudgetKeysTest {
    @Test void configuredAccountServiceRequiresIndependentStrongBillingAndAdminCredentials() {
        var environment = new MockEnvironment().withProperty("agent.auth.cloud.base-url", "https://accounts.example.org");
        var errors = errors(environment);
        assertThat(errors).hasSize(2);
        environment.withProperty("agent.auth.cloud.billing-key", "same-credential-12345678901234567890123456789")
                .withProperty("agent.auth.cloud.admin-key", "same-credential-12345678901234567890123456789");
        assertThat(errors(environment)).contains("account internal, billing and administrator credentials must be distinct");
        environment.withProperty("agent.auth.cloud.admin-key", "admin-credential-12345678901234567890123456789")
                .withProperty("agent.auth.cloud.internal-key", "internal-credential-12345678901234567890123456789");
        assertThat(errors(environment)).isEmpty();
        environment.withProperty("agent.auth.cloud.billing-key", "short");
        assertThat(errors(environment)).anyMatch(error -> error.contains("at least 32 bytes"));
    }
    private java.util.List<String> errors(MockEnvironment environment) {
        var validator = new ProductionReadinessValidator();
        ReflectionTestUtils.setField(validator, "environment", environment);
        var errors = new ArrayList<String>(); validator.validateAccountBudgetKeys(errors); return errors;
    }
}
