package com.miniagent.config.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FileTargetClaimMetricsTest {
    @Test
    void storeFailureIsUnknownInsteadOfHealthyZeroAndRecoveryRefreshesCounts() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:target-metrics-"
                + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        {
            FileTargetClaimMetrics metrics = new FileTargetClaimMetrics(jdbc, registry,
                    Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC));
            assertThat(registry.get(FileTargetClaimMetrics.AVAILABLE).gauge().value()).isZero();
            metrics.refresh();
            assertThat(registry.get(FileTargetClaimMetrics.CLAIMS).tag("state", "active").gauge().value()).isNaN();
            jdbc.execute("CREATE TABLE agent_file_target_claim(target_digest VARCHAR(64) PRIMARY KEY,claim_state VARCHAR(24))");
            jdbc.execute("CREATE TABLE agent_file_target_claim_guard(guard_id INTEGER PRIMARY KEY,quarantined BOOLEAN)");
            jdbc.update("INSERT INTO agent_file_target_claim_guard VALUES(1,FALSE)");
            jdbc.update("INSERT INTO agent_file_target_claim VALUES(?,?)", "a".repeat(64), "ACTIVE");
            jdbc.update("INSERT INTO agent_file_target_claim VALUES(?,?)", "b".repeat(64), "QUARANTINED");
            jdbc.update("INSERT INTO agent_file_target_claim VALUES(?,?)", "0".repeat(64), "QUARANTINED");
            metrics.refresh();
            assertThat(registry.get(FileTargetClaimMetrics.AVAILABLE).gauge().value()).isOne();
            assertThat(registry.get(FileTargetClaimMetrics.CLAIMS).tag("state", "active").gauge().value()).isOne();
            assertThat(registry.get(FileTargetClaimMetrics.CLAIMS).tag("state", "quarantined").gauge().value()).isEqualTo(2);
            assertThat(registry.get(FileTargetClaimMetrics.GLOBAL_BLOCK).gauge().value()).isOne();
            jdbc.update("DELETE FROM agent_file_target_claim WHERE target_digest=?", "0".repeat(64));
            jdbc.update("UPDATE agent_file_target_claim_guard SET quarantined=TRUE WHERE guard_id=1");
            metrics.refresh();
            assertThat(registry.get(FileTargetClaimMetrics.GLOBAL_BLOCK).gauge().value()).isOne();
            jdbc.execute("DROP TABLE agent_file_target_claim");
            metrics.refresh();
            assertThat(registry.get(FileTargetClaimMetrics.AVAILABLE).gauge().value()).isZero();
            assertThat(registry.get(FileTargetClaimMetrics.CLAIMS).tag("state", "quarantined").gauge().value()).isNaN();
            assertThat(registry.get(FileTargetClaimMetrics.GLOBAL_BLOCK).gauge().value()).isNaN();
        }
    }
}
