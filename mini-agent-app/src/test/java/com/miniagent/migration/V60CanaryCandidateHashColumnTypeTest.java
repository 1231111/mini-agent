package com.miniagent.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class V60CanaryCandidateHashColumnTypeTest {
    private static final String HASH = "a".repeat(64);

    @Test
    void convertsPublishedCharColumnToValidatedVarcharWithoutChangingRows() throws Exception {
        var dataSource = database();
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE agent_canary_assignment_outbox (id BIGINT PRIMARY KEY, candidate_hash CHAR(64) NOT NULL)");
        jdbc.update("INSERT INTO agent_canary_assignment_outbox(id,candidate_hash) VALUES(1,?)", HASH);

        Flyway flyway = migrate(dataSource);

        assertThat(flyway.info().current().getVersion()).isEqualTo(MigrationVersion.fromVersion("60"));
        assertThat(jdbc.queryForObject("SELECT candidate_hash FROM agent_canary_assignment_outbox WHERE id=1", String.class))
                .isEqualTo(HASH);
        assertColumn(dataSource, Types.VARCHAR, 64, DatabaseMetaData.columnNoNulls);
    }

    @Test
    void acceptsAnAlreadyAlignedVarcharColumn() throws Exception {
        var dataSource = database();
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE agent_canary_assignment_outbox (id BIGINT PRIMARY KEY, candidate_hash VARCHAR(64) NOT NULL)");
        jdbc.update("INSERT INTO agent_canary_assignment_outbox(id,candidate_hash) VALUES(1,?)", HASH);

        migrate(dataSource);

        assertThat(jdbc.queryForObject("SELECT candidate_hash FROM agent_canary_assignment_outbox WHERE id=1", String.class))
                .isEqualTo(HASH);
        assertColumn(dataSource, Types.VARCHAR, 64, DatabaseMetaData.columnNoNulls);
    }

    @Test
    void unexpectedWidthFailsBeforeChangingTheSchemaOrData() throws Exception {
        var dataSource = database();
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE agent_canary_assignment_outbox (id BIGINT PRIMARY KEY, candidate_hash CHAR(63) NOT NULL)");
        jdbc.update("INSERT INTO agent_canary_assignment_outbox(id,candidate_hash) VALUES(1,?)", "b".repeat(63));

        assertThatThrownBy(() -> migrate(dataSource)).hasStackTraceContaining("V60 candidate hash column has an unexpected definition");

        assertThat(jdbc.queryForObject("SELECT candidate_hash FROM agent_canary_assignment_outbox WHERE id=1", String.class))
                .isEqualTo("b".repeat(63));
        assertColumn(dataSource, Types.CHAR, 63, DatabaseMetaData.columnNoNulls);
    }

    private static Flyway migrate(DriverManagerDataSource dataSource) {
        Flyway flyway = Flyway.configure().dataSource(dataSource)
                .locations("classpath:com/miniagent/migration")
                .baselineOnMigrate(true).baselineVersion("59")
                .target("60")
                .cleanDisabled(true).load();
        flyway.migrate();
        flyway.validate();
        return flyway;
    }

    private static DriverManagerDataSource database() {
        return new DriverManagerDataSource("jdbc:h2:mem:v60_canary_"
                + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static void assertColumn(DriverManagerDataSource dataSource, int type,
                                     int size, int nullable) throws Exception {
        try (Connection connection = dataSource.getConnection();
             var columns = connection.getMetaData().getColumns(connection.getCatalog(), null,
                     "AGENT_CANARY_ASSIGNMENT_OUTBOX", "CANDIDATE_HASH")) {
            assertThat(columns.next()).isTrue();
            assertThat(columns.getInt("DATA_TYPE")).isEqualTo(type);
            assertThat(columns.getInt("COLUMN_SIZE")).isEqualTo(size);
            assertThat(columns.getInt("NULLABLE")).isEqualTo(nullable);
            assertThat(columns.next()).isFalse();
        }
    }
}
