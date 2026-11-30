package com.miniagent.account.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the account service's migrations against an explicitly disposable MySQL schema. */
class ProductionMySqlAccountMigrationTest {
    private static final int LATEST_MIGRATION = 16;
    private static final int PUBLISHED_V7_CHECKSUM = -2104758200;

    @Test
    void accountMigrationsApplyToTheSharedMySqlSchema() throws Exception {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("MINIAGENT_SCHEMA_TEST")),
                "Set MINIAGENT_SCHEMA_TEST=true to run the disposable MySQL integration check");
        String url = requiredEnvironment("SCHEMA_DB_URL");
        String username = requiredEnvironment("SCHEMA_DB_USERNAME");
        String password = requiredEnvironment("SCHEMA_DB_PASSWORD");

        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            assertTrue("MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName()),
                    "Account migrations must be verified on MySQL");
            String catalog = connection.getCatalog();
            assertTrue(catalog != null && catalog.toLowerCase().contains("test"),
                    "Refusing to mutate a schema whose database name does not identify it as a test database");
        }

        // The account service owns its history table. On a new disposable schema
        // V1 creates the tenant/user baseline; later migrations exercise the exact
        // production account chain without invoking this module's resources twice.
        Flyway flyway = Flyway.configure()
                .dataSource(url, username, password)
                .locations("classpath:db/migration")
                .table("flyway_schema_history_account")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .cleanDisabled(true)
                .outOfOrder(false)
                .load();

        flyway.migrate();
        flyway.validate();

        Set<String> versions = Arrays.stream(flyway.info().applied())
                .map(MigrationInfo::getVersion)
                .filter(java.util.Objects::nonNull)
                .map(version -> version.getVersion())
                .collect(Collectors.toSet());
        Set<String> expected = IntStream.rangeClosed(1, LATEST_MIGRATION)
                .mapToObj(Integer::toString)
                .collect(Collectors.toSet());
        assertTrue(versions.containsAll(expected), "Missing account migration versions: "
                + expected.stream().filter(version -> !versions.contains(version)).collect(Collectors.toSet()));
        assertEquals(0, flyway.info().pending().length);

        try (Connection connection = DriverManager.getConnection(url, username, password);
             Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery(
                    "SELECT COUNT(*) FROM flyway_schema_history_account WHERE success = TRUE")) {
                rows.next();
                assertEquals(LATEST_MIGRATION, rows.getInt(1));
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                            + "AND table_name = 'users' AND column_name = 'memory_refresh_token_hash'")) {
                rows.next();
                assertEquals(1, rows.getInt(1), "V4 must add the account refresh-token credential column");
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT COUNT(*) FROM membership_plans WHERE code = 'free'")) {
                rows.next();
                assertEquals(1, rows.getInt(1), "The account migration must retain the default free plan");
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                            + "AND table_name = 'membership_orders' AND column_name = 'expires_at'")) {
                rows.next();
                assertEquals(1, rows.getInt(1), "V6 must add the fixed membership order deadline");
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                            + "AND table_name = 'users' AND column_name = 'membership_daily_token_limit'")) {
                rows.next();
                assertEquals(1, rows.getInt(1), "V7 must persist membership token entitlements for the agent");
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                            + "AND table_name = 'users' AND column_name = 'membership_max_concurrent_tasks'")) {
                rows.next();
                assertEquals(1, rows.getInt(1), "V7 must persist membership concurrency entitlements");
            }
        }
    }

    @Test
    void accountInstallAfterAgentOwnedSharedEntitlementColumnsReusesThem() throws Exception {
        requireMySqlOptIn();
        String adminUrl = requiredEnvironment("SCHEMA_DB_ADMIN_URL");
        String username = requiredEnvironment("SCHEMA_DB_ADMIN_USERNAME");
        String password = requiredEnvironment("SCHEMA_DB_ADMIN_PASSWORD");
        SchemaOwner schema = SchemaOwner.create(adminUrl, username, password);
        try {
            String targetUrl = schema.schemaUrl();
            Flyway accountThroughV6 = accountFlyway(targetUrl, username, password).target("6").load();
            accountThroughV6.migrate();
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement()) {
                assertTrue("MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName()));
                assertTrue(connection.getMetaData().getDatabaseProductVersion().startsWith("8.4"),
                        "Owned account schemas are accepted only on the dedicated MySQL 8.4 test service");
                statement.execute("INSERT INTO tenants (slug,name) VALUES ('v7-shared','V7 shared schema')");
                statement.execute("INSERT INTO users (username,password_hash,tenant_id,role) "
                        + "VALUES ('v7-shared-user','fixture-hash',1,'USER')");
                statement.execute("INSERT INTO membership_subscriptions "
                        + "(user_id,tenant_id,plan_code,status,started_at,expire_at) "
                        + "VALUES (1,1,'free','ACTIVE',CURRENT_TIMESTAMP(6),NULL)");
                // Agent V38 uses the same conditional column adds before the account
                // service's independent V7 history reaches this release.
                statement.execute("ALTER TABLE users ADD COLUMN membership_daily_token_limit BIGINT NULL");
                statement.execute("ALTER TABLE users ADD COLUMN membership_max_concurrent_tasks INT NULL");
                statement.execute("ALTER TABLE users ADD COLUMN membership_expires_at DATETIME(6) NULL");
            }
            Flyway account = accountFlyway(targetUrl, username, password).load();
            account.migrate();
            account.validate();
            assertTrue(account.info().applied().length >= LATEST_MIGRATION);
            assertV7ColumnContract(targetUrl, username, password);
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT membership_daily_token_limit,membership_max_concurrent_tasks,"
                         + "membership_expires_at FROM users WHERE username='v7-shared-user'")) {
                assertTrue(row.next());
                assertEquals(200_000L, row.getLong(1), "V7 retains original subscriber entitlement backfill");
                assertEquals(2, row.getInt(2));
                assertTrue(row.getTimestamp(3) == null);
            }
        } finally {
            schema.drop();
        }
    }

    @Test
    void publishedSuccessfulSqlV7HistoryValidatesWithoutReplayingBackfill() throws Exception {
        requireMySqlOptIn();
        String adminUrl = requiredEnvironment("SCHEMA_DB_ADMIN_URL");
        String username = requiredEnvironment("SCHEMA_DB_ADMIN_USERNAME");
        String password = requiredEnvironment("SCHEMA_DB_ADMIN_PASSWORD");
        SchemaOwner schema = SchemaOwner.create(adminUrl, username, password);
        try {
            String targetUrl = schema.schemaUrl();
            Flyway account = accountFlyway(targetUrl, username, password).load();
            account.migrate();
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO tenants (slug,name) VALUES ('historical-v7','Historical V7 fixture')");
                statement.execute("INSERT INTO users (username,password_hash,tenant_id,role,membership_daily_token_limit) "
                        + "VALUES ('historical-v7','fixture-hash',1,'USER',73)");
                statement.execute("INSERT INTO membership_plans (code,name,daily_token_limit,max_concurrent_tasks,duration_days) "
                        + "VALUES ('published-v7-fixture','fixture',99,3,30)");
                statement.execute("INSERT INTO membership_subscriptions (user_id,tenant_id,plan_code,status,started_at,expire_at) "
                        + "VALUES (1,1,'published-v7-fixture','ACTIVE',CURRENT_TIMESTAMP(6),NULL)");
                statement.executeUpdate("UPDATE flyway_schema_history_account SET checksum=" + PUBLISHED_V7_CHECKSUM
                        + ", type='SQL', script='V7__membership_entitlement_snapshot.sql' WHERE version='7' AND success=TRUE");
            }

            account.validate();
            assertEquals(0, account.migrate().migrationsExecuted,
                    "A successful V7 is historical evidence and must not replay its UPDATE backfill");
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT membership_daily_token_limit FROM users WHERE username='historical-v7'")) {
                assertTrue(row.next());
                assertEquals(73L, row.getLong(1));
            }
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT checksum,type,script FROM flyway_schema_history_account WHERE version='7' AND success=TRUE")) {
                assertTrue(row.next());
                assertEquals(PUBLISHED_V7_CHECKSUM, row.getInt(1));
                assertEquals("SQL", row.getString(2));
                assertEquals("V7__membership_entitlement_snapshot.sql", row.getString(3));
            }
        } finally {
            schema.drop();
        }
    }

    @Test
    void accountV7RejectsIncompatibleSharedColumnWithoutAddingOtherEntitlementColumns() throws Exception {
        requireMySqlOptIn();
        String adminUrl = requiredEnvironment("SCHEMA_DB_ADMIN_URL");
        String username = requiredEnvironment("SCHEMA_DB_ADMIN_USERNAME");
        String password = requiredEnvironment("SCHEMA_DB_ADMIN_PASSWORD");
        SchemaOwner schema = SchemaOwner.create(adminUrl, username, password);
        try {
            String targetUrl = schema.schemaUrl();
            createAccountBaseline(targetUrl, username, password);
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE users ADD COLUMN membership_daily_token_limit VARCHAR(30) NULL");
            }
            Flyway account = accountFlyway(targetUrl, username, password).load();
            assertThrows(FlywayException.class, account::migrate);
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                         + "WHERE table_schema=DATABASE() AND table_name='users' AND column_name IN "
                         + "('membership_daily_token_limit','membership_max_concurrent_tasks','membership_expires_at')")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1), "Incompatible schema must fail before adding sibling columns");
            }
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT success FROM flyway_schema_history_account WHERE version='7'")) {
                assertTrue(rows.next());
                assertEquals(false, rows.getBoolean(1), "Failure history is retained for explicit operator recovery");
            }
        } finally {
            schema.drop();
        }
    }

    @Test
    void accountV7RejectsSharedDateTimeWithInsufficientPrecision() throws Exception {
        requireMySqlOptIn();
        String username = requiredEnvironment("SCHEMA_DB_ADMIN_USERNAME");
        String password = requiredEnvironment("SCHEMA_DB_ADMIN_PASSWORD");
        SchemaOwner schema = SchemaOwner.create(requiredEnvironment("SCHEMA_DB_ADMIN_URL"), username, password);
        try {
            String targetUrl = schema.schemaUrl();
            accountFlyway(targetUrl, username, password).target("6").load().migrate();
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE users ADD COLUMN membership_expires_at DATETIME(3) NULL");
            }
            Flyway account = accountFlyway(targetUrl, username, password).load();
            FlywayException failure = assertThrows(FlywayException.class, account::migrate);
            assertTrue(failure.getMessage().contains("Account V7 incompatible shared column: membership_expires_at"));
            try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT column_name, datetime_precision FROM information_schema.columns"
                         + " WHERE table_schema=DATABASE() AND table_name='users' AND column_name IN"
                         + " ('membership_daily_token_limit','membership_max_concurrent_tasks','membership_expires_at')")) {
                assertTrue(rows.next());
                assertEquals("membership_expires_at", rows.getString("column_name"));
                assertEquals(3, rows.getInt("datetime_precision"));
                assertTrue(!rows.next(), "A rejected column must not add sibling entitlement columns");
            }
        } finally {
            schema.drop();
        }
    }

    private static FluentConfiguration accountFlyway(String targetUrl, String username, String password) {
        return Flyway.configure().dataSource(targetUrl, username, password)
                .locations("classpath:db/migration").table("flyway_schema_history_account")
                .baselineOnMigrate(true).baselineVersion("1").cleanDisabled(true).outOfOrder(false);
    }

    private static void createAccountBaseline(String targetUrl, String username, String password) throws SQLException {
        try (Connection connection = DriverManager.getConnection(targetUrl, username, password);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE tenants (id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, slug VARCHAR(64) NOT NULL UNIQUE, "
                    + "name VARCHAR(120) NOT NULL, enabled BOOLEAN NOT NULL DEFAULT TRUE, daily_token_limit BIGINT NOT NULL DEFAULT 0, "
                    + "created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)) "
                    + "ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            statement.execute("CREATE TABLE users (id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, username VARCHAR(50) NOT NULL UNIQUE, "
                    + "password_hash VARCHAR(255) NOT NULL, display_name VARCHAR(100), tenant_id BIGINT NOT NULL, role VARCHAR(32) NOT NULL, "
                    + "enabled BOOLEAN NOT NULL DEFAULT TRUE, external_id VARCHAR(128), created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), "
                    + "updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
    }

    private static void assertV7ColumnContract(String url, String username, String password) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, username, password);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT column_name, data_type, is_nullable, datetime_precision "
                     + "FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='users' "
                     + "AND column_name IN ('membership_daily_token_limit','membership_max_concurrent_tasks','membership_expires_at')")) {
            int count = 0;
            while (rows.next()) {
                count++;
                assertEquals("YES", rows.getString("is_nullable"));
                if ("membership_daily_token_limit".equals(rows.getString("column_name")))
                    assertEquals("bigint", rows.getString("data_type"));
                if ("membership_max_concurrent_tasks".equals(rows.getString("column_name")))
                    assertEquals("int", rows.getString("data_type"));
                if ("membership_expires_at".equals(rows.getString("column_name"))) {
                    assertEquals("datetime", rows.getString("data_type"));
                    assertEquals(6, rows.getInt("datetime_precision"));
                }
            }
            assertEquals(3, count);
        }
    }

    private static void requireMySqlOptIn() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("MINIAGENT_SCHEMA_TEST")),
                "Set MINIAGENT_SCHEMA_TEST=true to run the disposable MySQL integration check");
    }

    private record SchemaOwner(String adminUrl, String username, String password, String name) {
        private static final java.util.regex.Pattern LOOPBACK = java.util.regex.Pattern.compile(
                "(?i)^jdbc:mysql://(localhost|127\\.0\\.0\\.1)(?::([0-9]{1,5}))?/?(?:\\?([^#]*))?$");

        static SchemaOwner create(String adminUrl, String username, String password) throws SQLException {
            var matcher = LOOPBACK.matcher(adminUrl);
            if (!matcher.matches()) throw new IllegalArgumentException("Admin JDBC URL must identify a loopback MySQL server");
            String query = matcher.group(3);
            if (query != null && java.util.Arrays.stream(query.split("&"))
                    .map(parameter -> parameter.split("=", 2)[0].toLowerCase(java.util.Locale.ROOT))
                    .anyMatch(key -> java.util.Set.of("user", "password", "passwd").contains(key)))
                throw new IllegalArgumentException("Admin JDBC URL cannot embed credentials");
            if (matcher.group(2) != null && (Integer.parseInt(matcher.group(2)) < 1 || Integer.parseInt(matcher.group(2)) > 65_535))
                throw new IllegalArgumentException("Admin JDBC URL port is invalid");
            String name = "miniagent_account_it_" + java.util.UUID.randomUUID().toString().replace("-", "");
            String hostPort = matcher.group(1) + (matcher.group(2) == null ? "" : ":" + matcher.group(2));
            String schemaUrl = "jdbc:mysql://" + hostPort + "/" + name + (query == null ? "" : "?" + query);
            try (Connection connection = DriverManager.getConnection(adminUrl, username, password);
                 Statement statement = connection.createStatement()) {
                assertEquals("MySQL", connection.getMetaData().getDatabaseProductName());
                assertTrue(connection.getMetaData().getDatabaseProductVersion().startsWith("8.4"),
                        "Owned account schemas require the dedicated MySQL 8.4 test service");
                statement.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
            }
            return new SchemaOwner(adminUrl, username, password, name);
        }

        String schemaUrl() {
            var matcher = LOOPBACK.matcher(adminUrl);
            if (!matcher.matches() || !name.matches("miniagent_account_it_[a-f0-9]{32}"))
                throw new IllegalStateException("Refusing to access an unowned account test schema");
            String hostPort = matcher.group(1) + (matcher.group(2) == null ? "" : ":" + matcher.group(2));
            return "jdbc:mysql://" + hostPort + "/" + name + (matcher.group(3) == null ? "" : "?" + matcher.group(3));
        }

        void drop() throws SQLException {
            if (!name.matches("miniagent_account_it_[a-f0-9]{32}"))
                throw new IllegalStateException("Refusing to drop a schema not owned by this test");
            try (Connection connection = DriverManager.getConnection(adminUrl, username, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP DATABASE `" + name + "`");
            }
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new AssertionError("MINIAGENT_SCHEMA_TEST=true requires " + name);
        }
        return value;
    }
}
