package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;

/** Optimistic versioning prevents a stale entity from restoring a deleted conversation. */
public class V55__ConversationWriteFence extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        String table = null;
        try (ResultSet rows = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), "%", new String[]{"TABLE"})) {
            while (rows.next()) {
                String name = rows.getString("TABLE_NAME");
                if (!"chat_conversations".equalsIgnoreCase(name)) continue;
                if (table != null) throw new SQLException("V55 ambiguous conversations table");
                table = name;
            }
        }
        if (table == null) throw new SQLException("V55 conversations table missing");
        boolean found = false;
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(), table, "%")) {
            while (columns.next()) {
                if (!table.equalsIgnoreCase(columns.getString("TABLE_NAME")) || !"version".equalsIgnoreCase(columns.getString("COLUMN_NAME"))) continue;
                if (found || columns.getInt("DATA_TYPE") != Types.BIGINT
                        || columns.getInt("NULLABLE") != java.sql.DatabaseMetaData.columnNoNulls) {
                    throw new SQLException("V55 incompatible conversation version column");
                }
                found = true;
            }
        }
        if (!found) {
            String quote = connection.getMetaData().getIdentifierQuoteString();
            if (quote == null || quote.isBlank()) throw new SQLException("V55 requires identifier quoting");
            try (var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + quote + table.replace(quote, quote + quote) + quote
                        + " ADD COLUMN version BIGINT NOT NULL DEFAULT 0");
            }
        }
    }
}
