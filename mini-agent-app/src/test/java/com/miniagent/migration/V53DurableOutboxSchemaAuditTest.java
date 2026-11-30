package com.miniagent.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real H2 DDL coverage for recovery of successful-but-incomplete V17–V19 history. */
class V53DurableOutboxSchemaAuditTest {
    private static final List<IndexSpec> EXPECTED_INDEXES = List.of(
            new IndexSpec("agent_procedure_definition_outbox", "ux_apdo_version", true,
                    List.of("tenant_id", "procedure_id", "procedure_version")),
            new IndexSpec("agent_procedure_definition_outbox", "idx_apdo_pending", false,
                    List.of("status", "next_attempt_at")),
            new IndexSpec("agent_project_authorization_outbox", "ux_apao_version", true,
                    List.of("tenant_id", "project_id", "authorization_version")),
            new IndexSpec("agent_project_authorization_outbox", "idx_apao_pending", false,
                    List.of("status", "next_attempt_at")),
            new IndexSpec("agent_failure_evidence_outbox", "ux_afeo_source", true,
                    List.of("tenant_id", "user_id", "session_id", "task_id", "node_id", "procedure_id", "procedure_version")),
            new IndexSpec("agent_failure_evidence_outbox", "idx_afeo_due", false,
                    List.of("status", "next_attempt_at")));

    @Test
    void repairsOldSuccessfulSchemaIndexesAndDefaultsWithoutChangingRows() throws Exception {
        DriverManagerDataSource dataSource = database();
        createOldSchema(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Map<String, List<String>> timestampsBefore = timestampSnapshot(jdbc);
        Map<String, Integer> countsBefore = rowCounts(jdbc);

        Flyway flyway = migrate(dataSource);

        assertThat(flyway.info().current().getVersion()).isEqualTo(MigrationVersion.fromVersion("53"));
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(rowCounts(jdbc)).isEqualTo(countsBefore);
        assertThat(timestampSnapshot(jdbc)).isEqualTo(timestampsBefore);
        assertThat(jdbc.queryForObject("SELECT marker FROM agent_procedure_definition_outbox WHERE id=101", String.class))
                .isEqualTo("procedure-row-preserved");
        assertThat(jdbc.queryForObject("SELECT marker FROM agent_project_authorization_outbox WHERE id=201", String.class))
                .isEqualTo("authorization-row-preserved");
        assertThat(jdbc.queryForObject("SELECT marker FROM agent_failure_evidence_outbox WHERE id=301", String.class))
                .isEqualTo("failure-row-preserved");
        assertAllRequiredIndexes(dataSource);
        assertTimestampDefaultsHaveMicros(dataSource);
        assertThat(historyCount(jdbc, "52", true)).isEqualTo(1);
        assertThat(historyCount(jdbc, "53", true)).isEqualTo(1);
    }

    @Test
    void duplicateUniqueKeysFailBeforeAnyDdlAndPreserveData() throws Exception {
        DriverManagerDataSource dataSource = database();
        createOldSchema(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO agent_procedure_definition_outbox"
                + " (id, tenant_id, procedure_id, procedure_version, status, marker)"
                + " VALUES (102, 'tenant-p', 501, 3, 'PENDING', 'duplicate-preserved')");
        int rowsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM agent_procedure_definition_outbox", Integer.class);

        assertThatThrownBy(() -> migrate(dataSource))
                .hasStackTraceContaining("V53_DUPLICATE_ROWS_BLOCK_UNIQUE_INDEX")
                .hasStackTraceContaining("data is preserved");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_procedure_definition_outbox", Integer.class))
                .isEqualTo(rowsBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_procedure_definition_outbox"
                + " WHERE marker IN ('procedure-row-preserved','duplicate-preserved')", Integer.class)).isEqualTo(2);
        assertThat(indexExists(dataSource, "agent_procedure_definition_outbox", "ux_apdo_version")).isFalse();
        assertThat(timestampDefault(dataSource, "agent_procedure_definition_outbox", "next_attempt_at"))
                .containsIgnoringCase("CURRENT_TIMESTAMP").doesNotContain("(6)");
        assertThat(historyCount(jdbc, "53", true)).isZero();
        assertThat(historyCount(jdbc, "53", false)).isEqualTo(1);
    }

    @Test
    void sameNamedUniqueIndexWithWrongColumnOrderFailsBeforeChangingSchema() throws Exception {
        DriverManagerDataSource dataSource = database();
        createOldSchema(dataSource);
        new JdbcTemplate(dataSource).execute("CREATE UNIQUE INDEX ux_apdo_version"
                + " ON agent_procedure_definition_outbox (tenant_id, procedure_version, procedure_id)");

        assertThatThrownBy(() -> migrate(dataSource))
                .hasStackTraceContaining("V53_NAMED_INDEX_DEFINITION_MISMATCH")
                .hasStackTraceContaining("ux_apdo_version");

        assertThat(timestampDefault(dataSource, "agent_procedure_definition_outbox", "next_attempt_at"))
                .containsIgnoringCase("CURRENT_TIMESTAMP").doesNotContain("(6)");
        assertThat(indexExists(dataSource, "agent_procedure_definition_outbox", "ux_apdo_version")).isTrue();
        assertThat(historyCount(new JdbcTemplate(dataSource), "53", true)).isZero();
        assertThat(historyCount(new JdbcTemplate(dataSource), "53", false)).isEqualTo(1);
    }

    @Test
    void sameNamedIndexWithCorrectColumnsButWrongUniquenessFailsClosed() throws Exception {
        DriverManagerDataSource dataSource = database();
        createOldSchema(dataSource);
        new JdbcTemplate(dataSource).execute("CREATE INDEX ux_apdo_version"
                + " ON agent_procedure_definition_outbox (tenant_id, procedure_id, procedure_version)");

        assertThatThrownBy(() -> migrate(dataSource))
                .hasStackTraceContaining("V53_NAMED_INDEX_DEFINITION_MISMATCH");

        assertThat(indexExists(dataSource, "agent_procedure_definition_outbox", "ux_apdo_version")).isTrue();
        assertThat(historyCount(new JdbcTemplate(dataSource), "53", true)).isZero();
    }

    @Test
    void acceptsOnlyTheExactH2HibernateStatusEnumAndStillRejectsMalformedEnums() throws Exception {
        var accepted = database();
        createOldSchema(accepted);
        JdbcTemplate acceptedJdbc = new JdbcTemplate(accepted);
        for (String table : List.of("agent_procedure_definition_outbox", "agent_project_authorization_outbox",
                "agent_failure_evidence_outbox")) {
            acceptedJdbc.execute("ALTER TABLE " + table
                    + " ALTER COLUMN status ENUM('DONE','FAILED','PENDING','PROCESSING') NOT NULL");
        }
        migrate(accepted);
        assertThat(historyCount(acceptedJdbc, "53", true)).isEqualTo(1);
        assertAllRequiredIndexes(accepted);
        assertThat(acceptedJdbc.queryForObject("SELECT CAST(status AS VARCHAR) FROM agent_procedure_definition_outbox WHERE id=101",
                String.class)).isEqualTo("PENDING");

        for (String enumType : List.of("ENUM('DONE','FAILED','PENDING')",
                "ENUM('DONE','FAILED','PENDING','PROCESSING','UNTRUSTED')")) {
            var rejected = database();
            createOldSchema(rejected);
            JdbcTemplate rejectedJdbc = new JdbcTemplate(rejected);
            rejectedJdbc.execute("ALTER TABLE agent_procedure_definition_outbox ALTER COLUMN status "
                    + enumType + " NOT NULL");
            assertThatThrownBy(() -> migrate(rejected)).hasStackTraceContaining("V53_COLUMN_DEFINITION_MISMATCH");
            assertThat(historyCount(rejectedJdbc, "53", true)).isZero();
            assertThat(historyCount(rejectedJdbc, "53", false)).isEqualTo(1);
            assertThat(indexExists(rejected, "agent_procedure_definition_outbox", "ux_apdo_version")).isFalse();
        }
    }

    private static Flyway migrate(DataSource dataSource) {
        Flyway flyway = Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration")
                .javaMigrations(new V53__DurableOutboxSchemaAudit())
                .table("flyway_schema_history")
                .baselineOnMigrate(true).baselineVersion("52").cleanDisabled(true).load();
        flyway.migrate();
        flyway.validate();
        return flyway;
    }

    private static int historyCount(JdbcTemplate jdbc, String version, boolean successful) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM \"flyway_schema_history\""
                + " WHERE \"version\"=? AND \"success\"=?", Integer.class, version, successful);
    }

    private static DriverManagerDataSource database() {
        return new DriverManagerDataSource("jdbc:h2:mem:v53_outbox_"
                + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static void createOldSchema(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE agent_procedure_definition_outbox ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, tenant_id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL DEFAULT 1, procedure_id BIGINT NOT NULL, procedure_version INT NOT NULL,"
                    + "status VARCHAR(16) NOT NULL, next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                    + "created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                    + "updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP, marker VARCHAR(128))");
            statement.execute("CREATE TABLE agent_project_authorization_outbox ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, tenant_id VARCHAR(64) NOT NULL,"
                    + "project_id VARCHAR(128) NOT NULL, authorization_version BIGINT NOT NULL, status VARCHAR(16) NOT NULL,"
                    + "next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                    + "created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                    + "updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP, marker VARCHAR(128))");
            statement.execute("CREATE TABLE agent_failure_evidence_outbox ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, tenant_id VARCHAR(64) NOT NULL, user_id BIGINT NOT NULL,"
                    + "session_id VARCHAR(100) NOT NULL, task_id BIGINT NOT NULL, node_id VARCHAR(128) NOT NULL,"
                    + "procedure_id BIGINT NOT NULL, procedure_version INT NOT NULL, status VARCHAR(16) NOT NULL,"
                    + "next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP, lease_until DATETIME(6),"
                    + "created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                    + "updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP, marker VARCHAR(128))");
            statement.execute("INSERT INTO agent_procedure_definition_outbox"
                    + " (id,tenant_id,procedure_id,procedure_version,status,next_attempt_at,created_at,updated_at,marker)"
                    + " VALUES (101,'tenant-p',501,3,'PENDING',TIMESTAMP '2024-01-01 01:02:03.123456',"
                    + "TIMESTAMP '2024-01-01 01:02:04.123456',TIMESTAMP '2024-01-01 01:02:05.123456','procedure-row-preserved')");
            statement.execute("INSERT INTO agent_project_authorization_outbox"
                    + " (id,tenant_id,project_id,authorization_version,status,next_attempt_at,created_at,updated_at,marker)"
                    + " VALUES (201,'tenant-p','project-1',4,'PENDING',TIMESTAMP '2024-01-02 01:02:03.123456',"
                    + "TIMESTAMP '2024-01-02 01:02:04.123456',TIMESTAMP '2024-01-02 01:02:05.123456','authorization-row-preserved')");
            statement.execute("INSERT INTO agent_failure_evidence_outbox"
                    + " (id,tenant_id,user_id,session_id,task_id,node_id,procedure_id,procedure_version,status,"
                    + "next_attempt_at,lease_until,created_at,updated_at,marker) VALUES"
                    + " (301,'tenant-p',7,'session-1',800,'node-1',501,3,'PENDING',TIMESTAMP '2024-01-03 01:02:03.123456',"
                    + "TIMESTAMP '2024-01-03 01:02:04.123456',TIMESTAMP '2024-01-03 01:02:05.123456',"
                    + "TIMESTAMP '2024-01-03 01:02:06.123456','failure-row-preserved')");
        }
    }

    private static Map<String, Integer> rowCounts(JdbcTemplate jdbc) {
        Map<String, Integer> rows = new LinkedHashMap<>();
        for (String table : List.of("agent_procedure_definition_outbox", "agent_project_authorization_outbox",
                "agent_failure_evidence_outbox")) {
            rows.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        return rows;
    }

    private static Map<String, List<String>> timestampSnapshot(JdbcTemplate jdbc) {
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        for (String table : List.of("agent_procedure_definition_outbox", "agent_project_authorization_outbox",
                "agent_failure_evidence_outbox")) {
            List<String> row = jdbc.query("SELECT next_attempt_at, created_at, updated_at"
                            + (table.equals("agent_failure_evidence_outbox") ? ", lease_until" : "")
                            + " FROM " + table,
                    rs -> {
                        rs.next();
                        List<String> timestamps = new ArrayList<>();
                        int count = table.equals("agent_failure_evidence_outbox") ? 4 : 3;
                        for (int i = 1; i <= count; i++) {
                            Timestamp timestamp = rs.getTimestamp(i);
                            timestamps.add(timestamp == null ? null : timestamp.toString());
                        }
                        return timestamps;
                    });
            snapshot.put(table, row);
        }
        return snapshot;
    }

    private static boolean indexExists(DataSource dataSource, String table, String index) throws Exception {
        try (Connection connection = dataSource.getConnection();
             var indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), connection.getSchema(),
                     findTable(connection, table),
                     false, false)) {
            while (indexes.next()) if (index.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) return true;
            return false;
        }
    }

    private static void assertAllRequiredIndexes(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            for (IndexSpec expected : EXPECTED_INDEXES) {
                Map<String, IndexColumn> found = new LinkedHashMap<>();
                try (var indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(),
                        connection.getSchema(), findTable(connection, expected.table()), false, false)) {
                    while (indexes.next()) {
                        if (!expected.name().equalsIgnoreCase(indexes.getString("INDEX_NAME"))) continue;
                        String column = indexes.getString("COLUMN_NAME");
                        if (column != null) found.put(column.toLowerCase(Locale.ROOT),
                                new IndexColumn(indexes.getInt("ORDINAL_POSITION"), !indexes.getBoolean("NON_UNIQUE")));
                    }
                }
                assertThat(found).hasSize(expected.columns().size());
                for (int i = 0; i < expected.columns().size(); i++) {
                    IndexColumn column = found.get(expected.columns().get(i));
                    assertThat(column).isNotNull();
                    assertThat(column.position()).isEqualTo(i + 1);
                    assertThat(column.unique()).isEqualTo(expected.unique());
                }
            }
        }
    }

    private static void assertTimestampDefaultsHaveMicros(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            for (String table : List.of("agent_procedure_definition_outbox", "agent_project_authorization_outbox",
                    "agent_failure_evidence_outbox")) {
                try (var columns = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(),
                        findTable(connection, table), "%")) {
                    while (columns.next()) {
                        String name = columns.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                        if (List.of("next_attempt_at", "created_at", "updated_at").contains(name)) {
                            assertThat(columns.getString("COLUMN_DEF")).containsIgnoringCase("CURRENT_TIMESTAMP(6)");
                            assertThat(columns.getInt("DECIMAL_DIGITS")).isEqualTo(6);
                        } else if (table.equals("agent_failure_evidence_outbox") && name.equals("lease_until")) {
                            assertThat(columns.getString("COLUMN_DEF")).isNull();
                            assertThat(columns.getInt("DECIMAL_DIGITS")).isEqualTo(6);
                        }
                    }
                }
            }
        }
    }

    private static String timestampDefault(DataSource dataSource, String table, String column) throws Exception {
        try (Connection connection = dataSource.getConnection();
             var columns = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(),
                     findTable(connection, table), "%")) {
            while (columns.next()) {
                if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) return columns.getString("COLUMN_DEF");
            }
            throw new AssertionError("Missing timestamp column " + table + "." + column);
        }
    }

    private static String findTable(Connection connection, String expected) throws Exception {
        try (var tables = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), "%",
                new String[]{"TABLE"})) {
            while (tables.next()) if (expected.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                return tables.getString("TABLE_NAME");
            }
        }
        throw new AssertionError("Missing expected table " + expected);
    }

    private record IndexSpec(String table, String name, boolean unique, List<String> columns) { }
    private record IndexColumn(int position, boolean unique) { }
}
