package com.miniagent.config.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import java.util.ArrayList;
import static org.assertj.core.api.Assertions.assertThat;

class ProductionBrowserEgressTest {
    @Test void proxyIsRequiredAndCannotFallBackToAmbientSettings() {
        var errors = new ArrayList<String>();
        ProductionReadinessValidator.validateBrowserEgress(new MockEnvironment(), errors);
        assertThat(errors).hasSize(2);
    }
    @Test void rejectsBypassSchemesCredentialsAndAmbiguousDestinations() {
        for (String proxy : new String[]{"socks5://proxy:1080", "http://proxy", "http://user:pass@proxy:8080",
                "http://proxy:8080/path", "http://proxy:8080/?bypass=localhost", "http://proxy:70000"}) {
            var errors = new ArrayList<String>();
            ProductionReadinessValidator.validateBrowserEgress(new MockEnvironment()
                    .withProperty("agent.browser.egress-proxy-required", "true")
                    .withProperty("agent.browser.egress-proxy", proxy), errors);
            assertThat(errors).as(proxy).hasSize(1);
        }
    }
    @Test void permitsExplicitControlledHttpProxy() {
        var errors = new ArrayList<String>();
        ProductionReadinessValidator.validateBrowserEgress(new MockEnvironment()
                .withProperty("agent.browser.egress-proxy-required", "true")
                .withProperty("agent.browser.egress-proxy", "http://10.0.0.5:3128"), errors);
        assertThat(errors).isEmpty();
    }
}
