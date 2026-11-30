package com.miniagent.config.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Objects;

/** Digest-free operational signals. A failed query never becomes a healthy zero. */
@Component
@DependsOn("postJpaSchemaMigrationBarrier")
public final class FileTargetClaimMetrics {
    public static final String CLAIMS = "miniagent.execution.file.target.claims";
    public static final String AVAILABLE = "miniagent.execution.file.target.store.available";
    public static final String AGE = "miniagent.execution.file.target.snapshot.age";
    public static final String GLOBAL_BLOCK = "miniagent.execution.file.target.global.block";

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private volatile Snapshot snapshot = Snapshot.unavailable();

    @Autowired
    public FileTargetClaimMetrics(JdbcTemplate jdbc, ObjectProvider<MeterRegistry> registries) {
        this(jdbc, registries.getIfAvailable(), Clock.systemUTC());
    }

    FileTargetClaimMetrics(JdbcTemplate jdbc, MeterRegistry registry, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (registry != null) {
            Gauge.builder(CLAIMS, this, metrics -> metrics.snapshot.active())
                    .tag("state", "active").description("Durable file targets held by unfinished writes")
                    .register(registry);
            Gauge.builder(CLAIMS, this, metrics -> metrics.snapshot.quarantined())
                    .tag("state", "quarantined").description("Durable file targets requiring authoritative reconciliation")
                    .register(registry);
            Gauge.builder(AVAILABLE, this, metrics -> metrics.snapshot.available() ? 1 : 0)
                    .description("Whether the last file-target store observation succeeded")
                    .register(registry);
            Gauge.builder(GLOBAL_BLOCK, this, metrics -> metrics.snapshot.globalBlock())
                    .description("Whether unresolved legacy file evidence blocks every new prepared write")
                    .register(registry);
            Gauge.builder(AGE, this, FileTargetClaimMetrics::snapshotAgeSeconds)
                    .baseUnit("seconds").description("Age of the last successful file-target observation")
                    .register(registry);
        }
    }

    @Scheduled(fixedDelayString = "${agent.effects.metrics-refresh-ms:30000}")
    public void refresh() {
        try {
            Snapshot observed = jdbc.queryForObject("SELECT "
                            + "COALESCE(SUM(CASE WHEN claim_state='ACTIVE' THEN 1 ELSE 0 END),0),"
                            + "COALESCE(SUM(CASE WHEN claim_state='QUARANTINED' THEN 1 ELSE 0 END),0),"
                            + "GREATEST(COALESCE(SUM(CASE WHEN target_digest=? AND claim_state='QUARANTINED' THEN 1 ELSE 0 END),0),"
                            + "(SELECT CASE WHEN quarantined THEN 1 ELSE 0 END FROM agent_file_target_claim_guard WHERE guard_id=1))"
                            + " FROM agent_file_target_claim",
                    (row, ignored) -> {
                        long globalBlock = row.getLong(3);
                        if (row.wasNull()) throw new IllegalStateException("FILE_TARGET_GUARD_UNAVAILABLE");
                        return new Snapshot(true, row.getLong(1), row.getLong(2), globalBlock, clock.millis());
                    }, "0".repeat(64));
            snapshot = Objects.requireNonNull(observed);
        } catch (RuntimeException unavailable) {
            // Counts from an unavailable authority are unknown, not zero. The
            // timestamp retains the last observation age for stale-data alerts.
            snapshot = new Snapshot(false, Double.NaN, Double.NaN, Double.NaN, snapshot.observedAt());
        }
    }

    private double snapshotAgeSeconds() {
        long observedAt = snapshot.observedAt();
        return observedAt < 0 ? Double.NaN : Math.max(0, clock.millis() - observedAt) / 1000.0;
    }

    private record Snapshot(boolean available, double active, double quarantined,
                            double globalBlock, long observedAt) {
        static Snapshot unavailable() { return new Snapshot(false, Double.NaN, Double.NaN, Double.NaN, -1); }
    }
}
