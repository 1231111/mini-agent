package com.miniagent.config.security;

import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.sandbox.SandboxRuntimeProbe;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductionReadinessApplicationContextTest {

    private static final String BOUNDARY_ERROR = "production file execution boundary unavailable: "
            + "a non-bypassable capability dispatcher and fenced writer are required before production startup";

    @Test
    void productionContextRejectsStartupEvenWhenOtherReadinessSettingsAreValid() {
        try (AnnotationConfigApplicationContext context = context("prod", validProductionSettings())) {
            assertThatThrownBy(context::refresh)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("Production readiness validation failed: " + BOUNDARY_ERROR);
            assertThat(context.isActive()).isFalse();
        }
    }

    @Test
    void strictFlagCannotReplaceTheMissingBoundary() {
        Map<String, Object> settings = validProductionSettings();
        settings.put("agent.effects.file-verification-required", false);
        try (AnnotationConfigApplicationContext context = context("prod", settings)) {
            assertThatThrownBy(context::refresh)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("durable file-effect observation must be required in production")
                    .hasStackTraceContaining(BOUNDARY_ERROR);
            assertThat(context.isActive()).isFalse();
        }
    }

    @Test
    void devContextDoesNotCreateProductionValidator() {
        assertNonProductionProfileStarts("dev");
    }

    @Test
    void desktopContextDoesNotCreateProductionValidator() {
        assertNonProductionProfileStarts("desktop");
    }

    private static void assertNonProductionProfileStarts(String profile) {
        // Deliberately omit production settings: a successful refresh demonstrates
        // that the profiled validator was not instantiated or invoked.
        try (AnnotationConfigApplicationContext context = context(profile, Map.of())) {
            context.refresh();
            assertThat(context.isActive()).isTrue();
            assertThat(context.getBeansOfType(ProductionReadinessValidator.class)).isEmpty();
        }
    }

    private static AnnotationConfigApplicationContext context(String profile, Map<String, Object> settings) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);
        environment.getPropertySources().addFirst(new MapPropertySource("readiness-test", settings));
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        SandboxProperties sandbox = new SandboxProperties();
        context.getBeanFactory().registerSingleton("sandboxProperties", sandbox);
        context.getBeanFactory().registerSingleton("sandboxRuntimeProbe", new SandboxRuntimeProbe(sandbox, null));
        context.register(ProductionReadinessValidator.class);
        return context;
    }

    private static Map<String, Object> validProductionSettings() {
        Map<String, Object> settings = new HashMap<>();
        settings.put("DB_URL", "jdbc:mysql://db.example.test/agent?sslMode=VERIFY_IDENTITY");
        settings.put("DB_USERNAME", "agent_service");
        settings.put("DB_PASSWORD", "database-secret-0123456789-abcdefghijklmnopqrstuvwxyz");
        settings.put("REDIS_PASSWORD", "redis-secret-0123456789-abcdefghijklmnopqrstuvwxyz");
        settings.put("LLM_API_KEY", "test-model-key");
        settings.put("LLM_BASE_URL", "https://model.example.test/v1");
        settings.put("ALLOWED_ORIGINS", "https://app.example.test");
        settings.put("MODEL_CONFIG_ENCRYPTION_KEY", Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        settings.put("agent.auth.jwt-secret", "jwt-secret-0123456789-abcdefghijklmnopqrstuvwxyz");
        settings.put("ACCOUNT_INTERNAL_KEY", "account-secret-0123456789-abcdefghijklmnopqrstuvwxyz");
        settings.put("agent.auth.registration-enabled", false);
        settings.put("agent.auth.password-min-length", 12);
        settings.put("agent.auth.bcrypt-strength", 12);
        settings.put("agent.auth.jwt-exp-seconds", 300);
        settings.put("agent.auth.allowed-origins", "https://app.example.test");
        settings.put("spring.jpa.hibernate.ddl-auto", "validate");
        settings.put("spring.flyway.enabled", true);
        settings.put("agent.replica.mode", "redis");
        settings.put("agent.models.custom-base-url-enabled", false);
        settings.put("agent.tools.exec-policy", "block");
        settings.put("agent.effects.file-verification-required", true);
        settings.put("agent.planner.judge-context-window", Integer.MAX_VALUE);
        settings.put("agent.tools.block-private-network", true);
        settings.put("agent.tools.allowed-http-ports", "80,443");
        settings.put("agent.tools.max-http-redirects", 5);
        settings.put("agent.browser.evaluate-enabled", false);
        settings.put("agent.browser.headless", true);
        settings.put("agent.browser.egress-proxy-required", true);
        settings.put("agent.browser.egress-proxy", "http://proxy.example.test:8080");
        settings.put("agent.quota.zone-id", "UTC");
        return settings;
    }
}
