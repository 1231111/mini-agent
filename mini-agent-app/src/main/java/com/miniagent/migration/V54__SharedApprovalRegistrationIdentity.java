package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Adds registration identity without assigning authority to historical approvals. */
public class V54__SharedApprovalRegistrationIdentity extends BaseJavaMigration {
    private static final String TABLE = "agent_invocation_approvals";
    private static final String[] COLUMNS = {"registration_instance_id", "registration_id", "standing_epoch", "decision_source"};

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        DatabaseMetaData metadata = connection.getMetaData();
        String table = null;
        try (ResultSet rows = metadata.getTables(connection.getCatalog(), connection.getSchema(), "%", new String[]{"TABLE"})) {
            while (rows.next()) {
                String name = rows.getString("TABLE_NAME");
                if (!TABLE.equalsIgnoreCase(name)) continue;
                if (table != null) throw new SQLException("V54 ambiguous approvals table");
                table = name;
            }
        }
        if (table == null) throw new SQLException("V54 approvals table is missing");
        String quote = metadata.getIdentifierQuoteString();
        if (quote == null || quote.isBlank()) throw new SQLException("V54 requires identifier quoting");
        Map<String, Boolean> existing = columns(connection, table);
        for (String column : COLUMNS) {
            if (!existing.containsKey(column)) {
                try (var statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE " + quoted(quote, table) + " ADD COLUMN "
                            + column + (column.equals("standing_epoch") ? " BIGINT NULL"
                            : column.equals("decision_source") ? " VARCHAR(16) NULL" : " VARCHAR(36) NULL"));
                }
            }
        }
        Map<String, Boolean> completed = columns(connection, table);
        for (String column : COLUMNS) if (!completed.containsKey(column)) {
            throw new SQLException("V54 identity column is missing after migration: " + column);
        }
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE agent_invocation_standing ("
                    + "session_id VARCHAR(128) NOT NULL, tool_name VARCHAR(256) NOT NULL,"
                    + "revocation_epoch BIGINT NOT NULL, registration_instance_id VARCHAR(36) NULL,"
                    + "registration_id VARCHAR(36) NULL, PRIMARY KEY (session_id, tool_name))");
        }
    }

    private static Map<String, Boolean> columns(Connection connection, String table) throws SQLException {
        Map<String, Boolean> found = new LinkedHashMap<>();
        try (ResultSet rows = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(), table, "%")) {
            while (rows.next()) {
                if (!table.equalsIgnoreCase(rows.getString("TABLE_NAME"))) continue;
                String name = rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                if (!java.util.Arrays.asList(COLUMNS).contains(name)) continue;
                boolean epoch = name.equals("standing_epoch");
                if (rows.getInt("DATA_TYPE") != (epoch ? Types.BIGINT : Types.VARCHAR)
                        || (!epoch && rows.getInt("COLUMN_SIZE") != (name.equals("decision_source") ? 16 : 36))
                        || rows.getInt("NULLABLE") != DatabaseMetaData.columnNullable
                        || found.putIfAbsent(name, Boolean.TRUE) != null) {
                    throw new SQLException("V54 incompatible or ambiguous identity column: " + name);
                }
            }
        }
        return found;
    }

    private static String quoted(String quote, String value) {
        return quote + value.replace(quote, quote + quote) + quote;
    }
}
