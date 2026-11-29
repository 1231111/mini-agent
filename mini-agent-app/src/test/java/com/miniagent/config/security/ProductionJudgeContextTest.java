package com.miniagent.config.security;

import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.assertThat;

class ProductionJudgeContextTest {
    @Test void productionRequiresExplicitRealCapacityAndDoesNotAssumeAModelWindow() throws Exception {
        var environment = productionEnvironment();
        var errors = new ArrayList<String>();
        ProductionReadinessValidator.validateJudgeContext(environment, errors);
        assertThat(environment.getProperty("agent.planner.judge-context-window")).isEqualTo("0");
        assertThat(errors).singleElement().asString().contains("AGENT_JUDGE_CONTEXT_WINDOW", "8192 UTF-8 data bytes");
    }

    @Test void supportedCapacityIsDerivedFromTheFixedPromptAndUsefulDataReserve() {
        int minimum = LlmJudgeTodoValidator.minimumProductionContextWindow();
        assertThat(minimum).isBetween(8_193, 32_768);
        for (String value : new String[]{"", "0", "8192", Integer.toString(minimum - 1), "2147483648", "unknown"}) {
            var errors = new ArrayList<String>();
            ProductionReadinessValidator.validateJudgeContext(new MockEnvironment()
                    .withProperty("agent.planner.judge-context-window", value), errors);
            assertThat(errors).as(value).hasSize(1);
        }
    }

    @Test void normal32kAnd128kModelsAreDeployableWhenTheirCapacityIsExplicit() throws Exception {
        for (String value : new String[]{Integer.toString(LlmJudgeTodoValidator.minimumProductionContextWindow()), "32768", "131072"}) {
            var environment = productionEnvironment().withProperty("AGENT_JUDGE_CONTEXT_WINDOW", value);
            var errors = new ArrayList<String>();
            ProductionReadinessValidator.validateJudgeContext(environment, errors);
            assertThat(errors).as(value).isEmpty();
            assertThat(environment.getProperty("agent.planner.judge-context-window")).isEqualTo(value);
        }
    }

    private MockEnvironment productionEnvironment() throws Exception {
        var environment = new MockEnvironment();
        for (var source : new YamlPropertySourceLoader().load("production", new ClassPathResource("application-prod.yml")))
            environment.getPropertySources().addLast(source);
        return environment;
    }
}
