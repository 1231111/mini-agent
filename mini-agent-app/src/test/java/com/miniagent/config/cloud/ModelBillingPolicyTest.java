package com.miniagent.config.cloud;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class ModelBillingPolicyTest {
    @Test
    void serviceDefaultsToAccountBillingAndRejectsUnknownModes() {
        new ApplicationContextRunner().withUserConfiguration(ModelBillingPolicy.class).run(context ->
                assertThat(context.getBean(ModelBillingPolicy.class).accountMetered()).isTrue());
        new ApplicationContextRunner().withUserConfiguration(ModelBillingPolicy.class)
                .withPropertyValues("agent.quota.billing-mode=unexpected").run(context ->
                        assertThat(context.getStartupFailure()).hasRootCauseMessage(
                                "agent.quota.billing-mode must be account or byok"));
    }

    @Test
    void explicitByokIsIndependentOfAccountLoginConfiguration() {
        new ApplicationContextRunner().withUserConfiguration(ModelBillingPolicy.class)
                .withPropertyValues("agent.quota.billing-mode=byok",
                        "agent.auth.cloud.base-url=https://accounts.example.test")
                .run(context -> assertThat(context.getBean(ModelBillingPolicy.class).accountMetered()).isFalse());
    }

    @Test
    void packagedDesktopDefaultsToByokAndAnExplicitDeploymentMaySelectAccount() throws Exception {
        var environment = new MockEnvironment();
        var loader = new YamlPropertySourceLoader();
        for (var source : loader.load("base", new ClassPathResource("application.yml")))
            environment.getPropertySources().addLast(source);
        for (var source : loader.load("desktop", new ClassPathResource("application-desktop.yml")))
            environment.getPropertySources().addFirst(source);
        assertThat(environment.getProperty("agent.quota.billing-mode")).isEqualTo("byok");
        environment.setProperty("AGENT_MODEL_BILLING_MODE", "account");
        assertThat(environment.getProperty("agent.quota.billing-mode")).isEqualTo("account");
    }
}
