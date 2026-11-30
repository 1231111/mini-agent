package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;

/** Completes the workspace column used by the conversation entity in production. */
public class V56__ConversationWorkspaceRoot extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        var metadata = connection.getMetaData();
        String table = null;
        try (ResultSet rows = metadata.getTables(connection.getCatalog(), connection.getSchema(), "%", new String[]{"TABLE"})) {
            while (rows.next()) {
                String candidate = rows.getString("TABLE_NAME");
                if (!"chat_conversations".equalsIgnoreCase(candidate)) continue;
                if (table != null) throw new SQLException("V56 ambiguous conversations table");
                table = candidate;
            }
        }
        if (table == null) throw new SQLException("V56 conversations table missing");
        if (hasCompatibleColumn(connection, table)) return;
        String quote = metadata.getIdentifierQuoteString();
        if (quote == null || quote.isBlank()) throw new SQLException("V56 requires identifier quoting");
        try (var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + quote + table.replace(quote, quote + quote) + quote
                    + " ADD COLUMN workspace_root VARCHAR(1024) NULL");
        }
        if (!hasCompatibleColumn(connection, table)) throw new SQLException("V56 workspace column creation failed");
    }

    private static boolean hasCompatibleColumn(java.sql.Connection connection, String table) throws SQLException {
        boolean found = false;
        try (ResultSet rows = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(), table, "%")) {
            while (rows.next()) {
                if (!table.equalsIgnoreCase(rows.getString("TABLE_NAME")) || !"workspace_root".equalsIgnoreCase(rows.getString("COLUMN_NAME"))) continue;
                if (found || rows.getInt("DATA_TYPE") != Types.VARCHAR || rows.getInt("COLUMN_SIZE") != 1024
                        || rows.getInt("NULLABLE") != DatabaseMetaData.columnNullable)
                    throw new SQLException("V56 incompatible conversation workspace column");
                found = true;
            }
        }
        return found;
    }
}
