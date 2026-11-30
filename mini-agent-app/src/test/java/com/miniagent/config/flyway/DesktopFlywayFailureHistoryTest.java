package com.miniagent.config.flyway;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Uses real H2 DDL and Flyway history, rather than assuming transactional schema rollback. */
class DesktopFlywayFailureHistoryTest {
    private static final String HISTORY = "desktop_failure_history";

    @Test
    void partialH2DdlAndFailedHistorySurviveEverySubsequentInitializerWithoutRetry() throws Exception {
        DriverManagerDataSource dataSource = dataSource();
        AtomicInteger invocations = new AtomicInteger();
        Flyway flyway = flyway(dataSource, new V9__PartialIndexFailure(invocations));
        DesktopFlywayConfig config = new DesktopFlywayConfig();

        assertThatThrownBy(() -> config.desktopFlywayPostJpaInitializer(flyway, dataSource).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DESKTOP_FLYWAY_FAILED_MIGRATION")
                .hasMessageContaining("H2 DDL")
                .hasMessageContaining("不会自动删除失败记录");

        // H2 committed the CREATE TABLE before the invalid index statement.
        // The failure is therefore not just an empty transaction to retry.
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertThat(tableExists(dataSource, "desktop_partial_outbox")).isTrue();
        jdbc.update("INSERT INTO desktop_partial_outbox (id, payload) VALUES (?, ?)", 17, "preserve-me");
        assertThat(indexExists(dataSource, "desktop_partial_outbox", "ix_partial_outbox_due")).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM \"" + HISTORY + "\""
                + " WHERE \"success\"=FALSE AND \"version\"='9'", Integer.class)).isEqualTo(1);
        var historyBeforeRestart = jdbc.queryForList("SELECT * FROM \"" + HISTORY + "\" ORDER BY \"installed_rank\"");
        assertThat(invocations).hasValue(1);

        for (int restart = 0; restart < 3; restart++) {
            // Recreate the Flyway/config objects as a new desktop process would.
            Flyway restarted = flyway(dataSource, new V9__PartialIndexFailure(invocations));
            assertThatThrownBy(() -> new DesktopFlywayConfig()
                    .desktopFlywayPostJpaInitializer(restarted, dataSource).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("DESKTOP_FLYWAY_FAILED_MIGRATION");
            assertThat(jdbc.queryForList("SELECT * FROM \"" + HISTORY + "\" ORDER BY \"installed_rank\""))
                    .isEqualTo(historyBeforeRestart);
            assertThat(invocations).hasValue(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM desktop_partial_outbox"
                    + " WHERE id=17 AND payload='preserve-me'", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM \"" + HISTORY + "\""
                    + " WHERE \"success\"=TRUE AND \"version\"='9'", Integer.class)).isZero();
        }
    }

    @Test
    void existingBaselineAndLatestSuccessfulMigrationRemainRestartableWithoutChangingHistory() throws Exception {
        DriverManagerDataSource dataSource = dataSource();
        AtomicInteger invocations = new AtomicInteger();
        Flyway flyway = flyway(dataSource, new V9__SuccessfulFixture(invocations));
        new DesktopFlywayConfig().desktopFlywayPostJpaInitializer(flyway, dataSource).afterPropertiesSet();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var history = jdbc.queryForList("SELECT * FROM \"" + HISTORY + "\" ORDER BY \"installed_rank\"");

        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("9");
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM \"" + HISTORY + "\""
                + " WHERE \"type\"='BASELINE' AND \"success\"=TRUE AND \"version\"='8'", Integer.class)).isEqualTo(1);

        Flyway restarted = flyway(dataSource, new V9__SuccessfulFixture(invocations));
        new DesktopFlywayConfig().desktopFlywayPostJpaInitializer(restarted, dataSource).afterPropertiesSet();
        assertThat(jdbc.queryForList("SELECT * FROM \"" + HISTORY + "\" ORDER BY \"installed_rank\""))
                .isEqualTo(history);
        assertThat(invocations).hasValue(1);
        assertThat(restarted.info().current().getVersion().getVersion()).isEqualTo("9");
        assertThat(restarted.info().pending()).isEmpty();
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource("jdbc:h2:mem:desktop_failure_"
                + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static Flyway flyway(DriverManagerDataSource dataSource, BaseJavaMigration migration) {
        return Flyway.configure().dataSource(dataSource)
                .locations("classpath:desktop-flyway-explicit-fixtures-only")
                .javaMigrations(migration).table(HISTORY).baselineVersion("8").cleanDisabled(true).load();
    }

    private static boolean tableExists(DriverManagerDataSource dataSource, String name) throws Exception {
        try (Connection connection = dataSource.getConnection();
             var tables = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), "%", new String[]{"TABLE"})) {
            while (tables.next()) if (name.equalsIgnoreCase(tables.getString("TABLE_NAME"))) return true;
            return false;
        }
    }

    private static boolean indexExists(DriverManagerDataSource dataSource, String table, String index) throws Exception {
        try (Connection connection = dataSource.getConnection();
             var indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), connection.getSchema(),
                     table.toUpperCase(java.util.Locale.ROOT), false, false)) {
            while (indexes.next()) if (index.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) return true;
            return false;
        }
    }

    /** Mirrors a dangerous table-exists shortcut that must never run after a failed attempt. */
    static final class V9__PartialIndexFailure extends BaseJavaMigration {
        private final AtomicInteger invocations;
        V9__PartialIndexFailure(AtomicInteger invocations) { this.invocations = invocations; }

        @Override public void migrate(Context context) throws Exception {
            invocations.incrementAndGet();
            try (var tables = context.getConnection().getMetaData().getTables(
                    null, null, "DESKTOP_PARTIAL_OUTBOX", new String[]{"TABLE"})) {
                if (tables.next()) return; // Clearing history would falsely certify this partial table.
            }
            try (var statement = context.getConnection().createStatement()) {
                statement.execute("CREATE TABLE desktop_partial_outbox (id BIGINT PRIMARY KEY, payload VARCHAR(128))");
                statement.execute("CREATE INDEX ix_partial_outbox_due ON desktop_partial_outbox (missing_due_column)");
            }
        }
    }

    static final class V9__SuccessfulFixture extends BaseJavaMigration {
        private final AtomicInteger invocations;
        V9__SuccessfulFixture(AtomicInteger invocations) { this.invocations = invocations; }

        @Override public void migrate(Context context) throws Exception {
            invocations.incrementAndGet();
            try (var statement = context.getConnection().createStatement()) {
                statement.execute("CREATE TABLE desktop_complete_outbox (id BIGINT PRIMARY KEY, payload VARCHAR(128))");
            }
        }
    }
}
