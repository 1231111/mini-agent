package com.miniagent.config.security;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class ProductionFileExecutionBoundaryTest {
    @Test
    void productionReadinessRejectsTheMissingUnifiedDispatchBoundary() {
        var errors = new ArrayList<String>();
        ProductionReadinessValidator.validateFileExecutionBoundary(errors);
        assertThat(errors).singleElement().asString()
                .contains("non-bypassable capability dispatcher", "fenced writer");
    }
}
