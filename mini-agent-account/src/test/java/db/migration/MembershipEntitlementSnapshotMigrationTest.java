package db.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreMigrationType;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Local contract tests; real MySQL migration behavior has separate opt-in coverage. */
class MembershipEntitlementSnapshotMigrationTest {
    private static final int PUBLISHED_SQL_CHECKSUM = -2104758200;

    @Test
    void retainsPublishedSqlIdentityAndImmutableArchiveChecksum() {
        V7__MembershipEntitlementSnapshot migration = new V7__MembershipEntitlementSnapshot();
        assertThat(migration.getVersion().getVersion()).isEqualTo("7");
        assertThat(migration.getDescription()).isEqualTo("membership entitlement snapshot");
        assertThat(migration.getType()).isEqualTo(CoreMigrationType.SQL);
        assertThat(migration.getChecksum()).isEqualTo(PUBLISHED_SQL_CHECKSUM);
        assertThat(getClass().getResource("/db/migration/V7__membership_entitlement_snapshot.sql")).isNull();
    }

    @Test
    void addsMissingColumnsAndBackfillsOnlyLatestActiveSubscriptionWithAnExistingPlan() throws Exception {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        baseline(jdbc);
        jdbc.update("INSERT INTO users(id) VALUES (1),(2),(3)");
        jdbc.update("INSERT INTO membership_plans(code,daily_token_limit,max_concurrent_tasks) VALUES ('old',10,1),('new',20,2)");
        jdbc.update("INSERT INTO membership_subscriptions(id,user_id,plan_code,status,expire_at) VALUES "
                + "(1,1,'old','ACTIVE',NULL),(2,1,'new','ACTIVE',TIMESTAMP '2030-01-02 03:04:05.123456'),"
                + "(3,1,'old','EXPIRED',NULL),(4,2,'old','ACTIVE',NULL),(5,2,'missing','ACTIVE',NULL)");

        migrate(source);
        assertThat(jdbc.queryForObject("SELECT membership_daily_token_limit FROM users WHERE id=1", Long.class)).isEqualTo(20L);
        assertThat(jdbc.queryForObject("SELECT membership_max_concurrent_tasks FROM users WHERE id=1", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT membership_expires_at FROM users WHERE id=1", Timestamp.class))
                .isEqualTo(Timestamp.valueOf("2030-01-02 03:04:05.123456"));
        assertThat(jdbc.queryForObject("SELECT membership_daily_token_limit FROM users WHERE id=2", Long.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT membership_daily_token_limit FROM users WHERE id=3", Long.class)).isNull();
    }

    @Test
    void reusesCompatibleSharedColumnsAndCompletesAnUnrecordedPartialStructure() throws Exception {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        baseline(jdbc);
        jdbc.execute("ALTER TABLE users ADD COLUMN membership_daily_token_limit BIGINT NULL");
        jdbc.update("INSERT INTO users(id,membership_daily_token_limit) VALUES (1,73)");
        migrate(source);
        migrate(source);
        assertThat(jdbc.queryForObject("SELECT membership_daily_token_limit FROM users WHERE id=1", Long.class)).isEqualTo(73L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = CURRENT_SCHEMA() AND TABLE_NAME='USERS' "
                + "AND COLUMN_NAME IN ('MEMBERSHIP_DAILY_TOKEN_LIMIT','MEMBERSHIP_MAX_CONCURRENT_TASKS','MEMBERSHIP_EXPIRES_AT')",
                Integer.class)).isEqualTo(3);
    }

    @Test
    void unrelatedSchemaUsersCannotSatisfyOrConflictWithTheCurrentSchemaMigration() throws Exception {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        baseline(jdbc);
        jdbc.execute("CREATE SCHEMA unrelated_account");
        jdbc.execute("CREATE TABLE unrelated_account.users(id BIGINT PRIMARY KEY, membership_daily_token_limit VARCHAR(12))");
        jdbc.update("INSERT INTO unrelated_account.users(id,membership_daily_token_limit) VALUES (1,'untouched')");
        jdbc.update("INSERT INTO users(id) VALUES (1)");
        jdbc.update("INSERT INTO membership_plans(code,daily_token_limit,max_concurrent_tasks) VALUES ('local',22,2)");
        jdbc.update("INSERT INTO membership_subscriptions(id,user_id,plan_code,status) VALUES (1,1,'local','ACTIVE')");

        migrate(source);

        assertThat(jdbc.queryForObject("SELECT membership_daily_token_limit FROM users WHERE id=1", Long.class)).isEqualTo(22L);
        assertThat(jdbc.queryForObject("SELECT membership_daily_token_limit FROM unrelated_account.users WHERE id=1", String.class))
                .isEqualTo("untouched");
    }

    @Test
    void rejectsWrongTypeNullabilityAndDatetimePrecisionBeforeAddingOtherColumns() throws Exception {
        for (String definition : new String[]{"membership_daily_token_limit VARCHAR(30) NULL",
                "membership_daily_token_limit BIGINT NOT NULL",
                "membership_expires_at DATETIME(3) NULL", "membership_expires_at DATETIME(6) NOT NULL"}) {
            var source = source();
            var jdbc = new JdbcTemplate(source);
            baseline(jdbc);
            jdbc.execute("ALTER TABLE users ADD COLUMN " + definition);
            assertThatThrownBy(() -> migrate(source)).isInstanceOf(SQLException.class)
                    .hasMessageContaining("incompatible shared column");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = CURRENT_SCHEMA() AND TABLE_NAME='USERS'",
                    Integer.class)).isEqualTo(2);
        }
    }

    @Test
    void publishedSuccessfulSqlHistoryValidatesAndSkipsBackfillWithoutChangingHistory() {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        baseline(jdbc);
        addPublishedColumns(jdbc);
        jdbc.update("INSERT INTO users(id,membership_daily_token_limit) VALUES (1,73)");
        jdbc.update("INSERT INTO membership_plans(code,daily_token_limit,max_concurrent_tasks) VALUES ('current',99,3)");
        jdbc.update("INSERT INTO membership_subscriptions(id,user_id,plan_code,status) VALUES (1,1,'current','ACTIVE')");
        Flyway flyway = isolatedFlyway(source);
        flyway.baseline();
        insertHistoricalV7(jdbc, true, PUBLISHED_SQL_CHECKSUM);
        List<Map<String, Object>> before = historyRows(jdbc);
        assertThat(before).filteredOn(row -> "BASELINE".equals(row.get("type")))
                .singleElement().satisfies(row -> assertThat(row.get("version")).isEqualTo("6"));
        assertThat(before).filteredOn(row -> "7".equals(row.get("version")))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("type")).isEqualTo("SQL");
                    assertThat(row.get("script")).isEqualTo("V7__membership_entitlement_snapshot.sql");
                    assertThat(row.get("checksum")).isEqualTo(PUBLISHED_SQL_CHECKSUM);
                    assertThat(row.get("success")).isEqualTo(true);
                });

        // This is an explicit history-compatibility fixture, not a claim that the
        // original MySQL UPDATE JOIN script was executed on H2.
        flyway.validate();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForObject("SELECT membership_daily_token_limit FROM users WHERE id=1", Long.class)).isEqualTo(73L);
        assertThat(jdbc.queryForObject("SELECT \"script\" FROM \"flyway_schema_history_account\" WHERE \"version\"='7'", String.class))
                .isEqualTo("V7__membership_entitlement_snapshot.sql");
        assertThat(historyRows(jdbc)).isEqualTo(before);
    }

    @Test
    void failedOrUnrecognizedHistoricalMigrationRemainsBlockedWithoutHistoryChanges() {
        for (boolean successful : new boolean[]{false, true}) {
            var source = source();
            var jdbc = new JdbcTemplate(source);
            baseline(jdbc);
            Flyway flyway = isolatedFlyway(source);
            flyway.baseline();
            int checksum = successful ? PUBLISHED_SQL_CHECKSUM + 1 : PUBLISHED_SQL_CHECKSUM;
            insertHistoricalV7(jdbc, successful, checksum);
            List<Map<String, Object>> before = historyRows(jdbc);

            assertThatThrownBy(flyway::migrate).isInstanceOf(FlywayException.class);
            assertThat(historyRows(jdbc)).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT \"checksum\" FROM \"flyway_schema_history_account\" WHERE \"version\"='7'", Integer.class))
                    .isEqualTo(checksum);
            assertThat(jdbc.queryForObject("SELECT \"success\" FROM \"flyway_schema_history_account\" WHERE \"version\"='7'", Boolean.class))
                    .isEqualTo(successful);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = CURRENT_SCHEMA() AND TABLE_NAME='USERS'", Integer.class))
                    .isEqualTo(1);
        }
    }

    private static DriverManagerDataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:account-v7-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static void baseline(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE membership_plans(code VARCHAR(32) PRIMARY KEY,daily_token_limit BIGINT,max_concurrent_tasks INT)");
        jdbc.execute("CREATE TABLE membership_subscriptions(id BIGINT PRIMARY KEY,user_id BIGINT,plan_code VARCHAR(32),"
                + "status VARCHAR(16),expire_at DATETIME(6))");
    }

    private static void addPublishedColumns(JdbcTemplate jdbc) {
        jdbc.execute("ALTER TABLE users ADD COLUMN membership_daily_token_limit BIGINT NULL");
        jdbc.execute("ALTER TABLE users ADD COLUMN membership_max_concurrent_tasks INT NULL");
        jdbc.execute("ALTER TABLE users ADD COLUMN membership_expires_at DATETIME(6) NULL");
    }

    private static void migrate(DriverManagerDataSource source) throws Exception {
        try (Connection connection = source.getConnection()) {
            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V7__MembershipEntitlementSnapshot().migrate(context);
        }
    }

    private static Flyway isolatedFlyway(DriverManagerDataSource source) {
        return Flyway.configure().dataSource(source).locations("classpath:account-v7-no-sql-fixtures")
                .javaMigrations(new V7__MembershipEntitlementSnapshot()).baselineVersion("6")
                .table("flyway_schema_history_account").cleanDisabled(true).load();
    }

    private static void insertHistoricalV7(JdbcTemplate jdbc, boolean success, int checksum) {
        jdbc.update("INSERT INTO \"flyway_schema_history_account\" (\"installed_rank\",\"version\",\"description\",\"type\","
                        + "\"script\",\"checksum\",\"installed_by\",\"execution_time\",\"success\") VALUES (2,'7',"
                        + "'membership entitlement snapshot','SQL','V7__membership_entitlement_snapshot.sql',?,'published-fixture',0,?)",
                checksum, success);
    }

    private static List<Map<String, Object>> historyRows(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT * FROM \"flyway_schema_history_account\" ORDER BY \"installed_rank\"");
    }
}
