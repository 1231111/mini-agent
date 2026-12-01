package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Locale;

/** Aligns the published V20 CHAR(64) declaration with the VARCHAR(64) JPA mapping. */
public class V60__CanaryCandidateHashColumnType extends BaseJavaMigration {
    private static final String TABLE = "agent_canary_assignment_outbox";
    private static final String COLUMN = "candidate_hash";

    @Override
    public String getDescription() {
        return "align canary candidate hash with validated entity type";
    }

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        String product = connection.getMetaData().getDatabaseProductName();
        String database = product == null ? "" : product.toLowerCase(Locale.ROOT);
        if (!database.contains("mysql") && !database.equals("h2"))
            throw new SQLException("V60 does not support database product: " + product);

        ColumnDefinition before = findColumn(connection.getMetaData(), connection, TABLE, COLUMN);
        if (before == null) throw new SQLException("V60 expected agent_canary_assignment_outbox.candidate_hash");
        requireExpectedDefinition(before);

        if (before.jdbcType() == Types.VARCHAR) return;
        String alter = database.contains("mysql")
                ? "ALTER TABLE " + TABLE + " MODIFY COLUMN " + COLUMN + " VARCHAR(64) NOT NULL"
                : "ALTER TABLE " + TABLE + " ALTER COLUMN " + COLUMN + " VARCHAR(64) NOT NULL";
        try (Statement statement = connection.createStatement()) {
            statement.execute(alter);
        }

        ColumnDefinition after = findColumn(connection.getMetaData(), connection, TABLE, COLUMN);
        if (after == null || after.jdbcType() != Types.VARCHAR
                || after.size() != 64 || after.nullable())
            throw new SQLException("V60 candidate hash column did not reach VARCHAR(64) NOT NULL");
    }

    private static void requireExpectedDefinition(ColumnDefinition column) throws SQLException {
        if (!(column.jdbcType() == Types.CHAR || column.jdbcType() == Types.VARCHAR)
                || column.size() != 64 || column.nullable())
            throw new SQLException("V60 candidate hash column has an unexpected definition");
    }

    private static ColumnDefinition findColumn(DatabaseMetaData metadata, Connection connection,
                                              String table, String column) throws SQLException {
        try (ResultSet rows = metadata.getColumns(connection.getCatalog(), connection.getSchema(), "%", "%")) {
            while (rows.next()) {
                if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))
                        && column.equalsIgnoreCase(rows.getString("COLUMN_NAME"))) {
                    return new ColumnDefinition(rows.getInt("DATA_TYPE"), rows.getInt("COLUMN_SIZE"),
                            rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls);
                }
            }
        }
        return null;
    }

    private record ColumnDefinition(int jdbcType, int size, boolean nullable) { }
}
