package com.miniagent.config.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import java.util.ArrayList;
import static org.assertj.core.api.Assertions.assertThat;

class ProductionSandboxConfigTest {
    @Test void productionCanStartWithTheSandboxDisabled() {
        assertThat(errors(new MockEnvironment())).isEmpty();
    }
    @Test void productionProfileDefaultsToSandboxDisabled() throws Exception {
        MockEnvironment environment = new MockEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("application-prod", new ClassPathResource("application-prod.yml"))) {
            environment.getPropertySources().addLast(source);
        }
        assertThat(environment.getProperty("agent.tools.sandbox.mode")).isEqualTo("disabled");
        assertThat(environment.getProperty("agent.tools.sandbox.runtime-endpoint")).isNull();
        assertThat(environment.getProperty("agent.tools.exec-policy")).isEqualTo("block");
    }
    @Test void dockerModeIsRejectedEvenWithLegacyRuntimeConfiguration() {
        var environment = new MockEnvironment().withProperty("agent.tools.sandbox.mode", "docker");
        assertThat(errors(environment)).anyMatch(e -> e.contains("Docker sandbox mode is retired and unsupported"));
        assertThat(errors(new MockEnvironment().withProperty("agent.tools.sandbox.mode", "disabled"))).isEmpty();
        assertThat(errors(new MockEnvironment().withProperty("agent.tools.sandbox.mode", "test")))
                .contains("sandbox test mode is forbidden in production");
        environment.withProperty("agent.tools.sandbox.mode", "host");
        assertThat(errors(environment)).anyMatch(e -> e.contains("mode"));
    }
    @Test void experimentalLinuxBackendCannotPassProductionReadinessBeforeAdversarialAcceptance() {
        var environment = new MockEnvironment().withProperty("agent.tools.sandbox.mode", "linux-bwrap");
        assertThat(errors(environment)).contains(
                "sandbox linux-bwrap remains experimental until adversarial Linux host acceptance is recorded");
    }
    private static java.util.List<String> errors(MockEnvironment environment) {
        var errors = new ArrayList<String>();
        ProductionReadinessValidator.validateSandbox(environment, errors);
        return errors;
    }
}
