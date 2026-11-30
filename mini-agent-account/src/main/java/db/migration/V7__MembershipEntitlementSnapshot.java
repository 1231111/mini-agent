package db.migration;

import org.flywaydb.core.api.CoreMigrationType;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.flywaydb.core.extensibility.MigrationType;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Preserves the published SQL V7 identity while executing portable, metadata-checked
 * DDL. MySQL does not support the original ADD COLUMN IF NOT EXISTS syntax, and the
 * agent can already own these shared columns. Successful historical V7 rows must
 * validate unchanged and must never run this backfill again.
 */
public final class V7__MembershipEntitlementSnapshot extends BaseJavaMigration {
    private static final String ORIGINAL_SQL = "/db/migration-archive/account/V7__membership_entitlement_snapshot.sql";
    private static final Integer ORIGINAL_CHECKSUM = originalChecksum();
    private static final List<ExpectedColumn> COLUMNS = List.of(
            new ExpectedColumn("membership_daily_token_limit", Types.BIGINT, "BIGINT NULL"),
            new ExpectedColumn("membership_max_concurrent_tasks", Types.INTEGER, "INT NULL"),
            new ExpectedColumn("membership_expires_at", Types.TIMESTAMP, "DATETIME(6) NULL"));

    @Override public String getDescription() { return "membership entitlement snapshot"; }
    @Override public MigrationType getType() { return CoreMigrationType.SQL; }
    @Override public Integer getChecksum() { return ORIGINAL_CHECKSUM; }

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        String table = usersTable(connection);
        Map<String, Column> existing = columns(connection, table);
        // Check every present column before changing any part of an incompatible schema.
        for (ExpectedColumn expected : COLUMNS) {
            Column actual = existing.get(expected.name());
            if (actual != null) expected.requireCompatible(actual);
        }
        for (ExpectedColumn expected : COLUMNS) {
            if (existing.containsKey(expected.name())) continue;
            try (Statement statement = connection.createStatement()) {
                // Fixed code-owned SQL names are intentionally unquoted so H2's
                // identifier folding matches subsequent SQL and ORM mappings.
                statement.execute("ALTER TABLE " + quoted(connection, table) + " ADD COLUMN "
                        + expected.name() + " " + expected.definition());
            } catch (SQLException failure) {
                // The agent and account have different Flyway locks. Accept only an
                // independently verified compatible column from a duplicate-column race.
                if (!"42S21".equals(failure.getSQLState())) throw failure;
                Column concurrent = columns(connection, table).get(expected.name());
                if (concurrent == null) throw failure;
                expected.requireCompatible(concurrent);
            }
        }
        Map<String, Column> completed = columns(connection, table);
        for (ExpectedColumn expected : COLUMNS) expected.requireCompatible(completed.get(expected.name()));

        // Same selection as the published UPDATE JOIN: choose MAX(id) among ACTIVE
        // subscriptions before joining its plan. A missing latest plan leaves that
        // user unchanged; a later inactive subscription cannot replace an active one.
        try (Statement statement = connection.createStatement()) {
            if ("H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
                // H2 is used only for local migration contract tests and does not
                // implement MySQL's UPDATE JOIN syntax. Preserve the exact MySQL
                // statement and its published semantics in production.
                String latestPlan = " FROM membership_subscriptions s JOIN membership_plans p ON p.code = s.plan_code"
                        + " WHERE s.id = (SELECT MAX(s2.id) FROM membership_subscriptions s2"
                        + " WHERE s2.user_id = users.id AND s2.status = 'ACTIVE')";
                statement.executeUpdate("UPDATE users SET "
                        + "membership_daily_token_limit = (SELECT p.daily_token_limit" + latestPlan + "), "
                        + "membership_max_concurrent_tasks = (SELECT p.max_concurrent_tasks" + latestPlan + "), "
                        + "membership_expires_at = (SELECT s.expire_at" + latestPlan + ") "
                        + "WHERE EXISTS (SELECT 1" + latestPlan + ")");
            } else {
                statement.executeUpdate("UPDATE users u JOIN membership_subscriptions s"
                        + " ON s.id = (SELECT MAX(s2.id) FROM membership_subscriptions s2"
                        + " WHERE s2.user_id = u.id AND s2.status = 'ACTIVE')"
                        + " JOIN membership_plans p ON p.code = s.plan_code"
                        + " SET u.membership_daily_token_limit = p.daily_token_limit,"
                        + " u.membership_max_concurrent_tasks = p.max_concurrent_tasks,"
                        + " u.membership_expires_at = s.expire_at");
            }
        }
    }

    /** Flyway SQL CRC32: UTF-8 lines, first-line BOM stripped, no line terminators. */
    private static Integer originalChecksum() {
        InputStream resource = V7__MembershipEntitlementSnapshot.class.getResourceAsStream(ORIGINAL_SQL);
        if (resource == null) throw new IllegalStateException("Published account V7 SQL fingerprint is missing");
        CRC32 checksum = new CRC32();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resource, StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line != null && line.startsWith("\uFEFF")) line = line.substring(1);
            while (line != null) {
                checksum.update(line.getBytes(StandardCharsets.UTF_8));
                line = reader.readLine();
            }
            return (int) checksum.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Published account V7 SQL fingerprint cannot be read", failure);
        }
    }

    private static String usersTable(Connection connection) throws SQLException {
        String found = null;
        try (ResultSet tables = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(),
                "%", new String[]{"TABLE"})) {
            while (tables.next()) {
                String name = tables.getString("TABLE_NAME");
                if (!"users".equalsIgnoreCase(name)) continue;
                if (found != null) throw new SQLException("Account V7 users table is ambiguous in the current schema");
                found = name;
            }
        }
        if (found == null) throw new SQLException("Account V7 requires users in the current schema");
        return found;
    }

    private static Map<String, Column> columns(Connection connection, String table) throws SQLException {
        Map<String, Column> found = new HashMap<>();
        String product = connection.getMetaData().getDatabaseProductName();
        boolean h2 = "H2".equalsIgnoreCase(product);
        boolean mysql = "MySQL".equalsIgnoreCase(product);
        if (!h2 && !mysql) throw new SQLException("Account V7 does not support unverified database metadata");
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(), table, "%")) {
            while (columns.next()) {
                if (!table.equalsIgnoreCase(columns.getString("TABLE_NAME"))) continue;
                String name = columns.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                String typeName = columns.getString("TYPE_NAME");
                // H2 represents its DATETIME alias as TIMESTAMP in JDBC metadata;
                // MySQL TIMESTAMP has different semantics and must not be accepted.
                if (h2 && "TIMESTAMP".equalsIgnoreCase(typeName)) typeName = "DATETIME";
                int digits = columns.getInt("DECIMAL_DIGITS");
                if (columns.wasNull()) digits = -1;
                if (mysql && name.equals("membership_expires_at") && "DATETIME".equalsIgnoreCase(typeName)) {
                    digits = mySqlDateTimePrecision(connection, table, name);
                }
                Column column = new Column(columns.getInt("DATA_TYPE"), typeName,
                        columns.getInt("NULLABLE"), digits);
                if (found.putIfAbsent(name, column) != null)
                    throw new SQLException("Account V7 column metadata is ambiguous");
            }
        }
        return found;
    }

    /** Connector/J can return NULL for DATETIME DECIMAL_DIGITS even when precision is declared. */
    private static int mySqlDateTimePrecision(Connection connection, String table, String column) throws SQLException {
        String catalog = connection.getCatalog();
        if (catalog == null || catalog.isBlank()) throw new SQLException("Account V7 MySQL catalog is unavailable");
        try (var statement = connection.prepareStatement("SELECT data_type, datetime_precision"
                + " FROM information_schema.columns WHERE table_schema = ? AND table_name = ? AND column_name = ?")) {
            statement.setString(1, catalog);
            statement.setString(2, table);
            statement.setString(3, column);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next() || !"DATETIME".equalsIgnoreCase(row.getString("data_type"))) {
                    throw new SQLException("Account V7 datetime metadata is unavailable or inconsistent: " + column);
                }
                int precision = row.getInt("datetime_precision");
                if (row.wasNull() || precision < 0 || precision > 6 || row.next()) {
                    throw new SQLException("Account V7 datetime precision is unavailable or ambiguous: " + column);
                }
                return precision;
            }
        }
    }

    private static String quoted(Connection connection, String name) throws SQLException {
        String quote = connection.getMetaData().getIdentifierQuoteString().trim();
        if (quote.isEmpty()) throw new SQLException("Account V7 requires identifier quoting support");
        return quote + name.replace(quote, quote + quote) + quote;
    }

    private record Column(int jdbcType, String typeName, int nullable, int fractionalDigits) { }

    private record ExpectedColumn(String name, int jdbcType, String definition) {
        void requireCompatible(Column actual) throws SQLException {
            boolean typeNameMatches = actual != null && switch (jdbcType) {
                case Types.BIGINT -> "BIGINT".equalsIgnoreCase(actual.typeName());
                case Types.INTEGER -> "INT".equalsIgnoreCase(actual.typeName()) || "INTEGER".equalsIgnoreCase(actual.typeName());
                case Types.TIMESTAMP -> "DATETIME".equalsIgnoreCase(actual.typeName());
                default -> false;
            };
            if (actual == null || actual.jdbcType() != jdbcType || !typeNameMatches
                    || actual.nullable() != DatabaseMetaData.columnNullable
                    || jdbcType == Types.TIMESTAMP && actual.fractionalDigits() != 6)
                throw new SQLException("Account V7 incompatible shared column: " + name);
        }
    }
}
