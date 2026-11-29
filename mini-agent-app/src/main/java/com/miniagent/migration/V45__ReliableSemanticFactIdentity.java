package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Preserve history while enforcing one active version per exact fact identity on H2/MySQL. */
public class V45__ReliableSemanticFactIdentity extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        execute(connection, "CREATE TABLE IF NOT EXISTS agent_memory_fact_locks (identity_key VARCHAR(64) PRIMARY KEY)");
        if (!tableExists(connection, "agent_semantic_facts")) return;
        addColumn(connection, "agent_semantic_facts", "fact_identity_key", "VARCHAR(64)");
        addColumn(connection, "agent_semantic_facts", "active_identity_key", "VARCHAR(64)");
        addColumn(connection, "agent_semantic_facts", "source_ref", "VARCHAR(512)");

        long afterId = 0;
        while (true) {
            List<Fact> batch = new ArrayList<>();
            try (var query = connection.prepareStatement("SELECT id, tenant_id, scope_type, scope_id, subject, predicate "
                    + "FROM agent_semantic_facts WHERE id > ? ORDER BY id LIMIT 500")) {
                query.setLong(1, afterId);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) batch.add(new Fact(rows.getLong(1), identity(rows.getString(2),
                            rows.getString(3), rows.getString(4), rows.getString(5), rows.getString(6))));
                }
            }
            if (batch.isEmpty()) break;
            try (var update = connection.prepareStatement("UPDATE agent_semantic_facts SET fact_identity_key = ? WHERE id = ?")) {
                for (Fact fact : batch) {
                    update.setString(1, fact.identity());
                    update.setLong(2, fact.id());
                    update.addBatch();
                    afterId = fact.id();
                }
                update.executeBatch();
            }
        }
        // Keep every prior row as history; deterministic winner for pre-existing conflicts is latest id.
        List<Fact> conflicts = new ArrayList<>();
        try (var query = connection.createStatement(); var rows = query.executeQuery(
                "SELECT MAX(id), fact_identity_key FROM agent_semantic_facts "
                        + "WHERE valid_to IS NULL AND superseded_by IS NULL GROUP BY fact_identity_key HAVING COUNT(*) > 1")) {
            while (rows.next()) conflicts.add(new Fact(rows.getLong(1), rows.getString(2)));
        }
        try (var update = connection.prepareStatement("UPDATE agent_semantic_facts SET valid_to = CURRENT_TIMESTAMP, "
                + "superseded_by = ?, updated_at = CURRENT_TIMESTAMP WHERE fact_identity_key = ? "
                + "AND valid_to IS NULL AND superseded_by IS NULL AND id <> ?")) {
            for (Fact fact : conflicts) {
                update.setLong(1, fact.id()); update.setString(2, fact.identity()); update.setLong(3, fact.id());
                update.addBatch();
            }
            update.executeBatch();
        }
        execute(connection, "UPDATE agent_semantic_facts SET active_identity_key = NULL");
        execute(connection, "UPDATE agent_semantic_facts SET active_identity_key = fact_identity_key "
                + "WHERE valid_to IS NULL AND superseded_by IS NULL");
        addIndex(connection, "agent_semantic_facts", "ux_asf_active_identity", "CREATE UNIQUE INDEX ux_asf_active_identity ON agent_semantic_facts(active_identity_key)");
        addIndex(connection, "agent_semantic_facts", "idx_asf_identity", "CREATE INDEX idx_asf_identity ON agent_semantic_facts(fact_identity_key)");
    }

    // Frozen encoding: length-prefixed UTF-8 avoids separator/collation ambiguity.
    private static String identity(String... fields) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String field : fields) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    static boolean tableExists(Connection connection, String table) throws Exception {
        try (var rows = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), "%", new String[]{"TABLE"})) {
            while (rows.next()) if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))) return true;
        }
        return false;
    }
    static void addColumn(Connection connection, String table, String column, String type) throws Exception {
        try (var rows = connection.getMetaData().getColumns(connection.getCatalog(), connection.getSchema(), "%", "%")) {
            while (rows.next()) if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))
                    && column.equalsIgnoreCase(rows.getString("COLUMN_NAME"))) return;
        }
        execute(connection, "ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }
    static void addIndex(Connection connection, String table, String name, String ddl) throws Exception {
        for (String candidate : List.of(table, table.toUpperCase(java.util.Locale.ROOT))) {
            try (var rows = connection.getMetaData().getIndexInfo(connection.getCatalog(), connection.getSchema(), candidate, false, false)) {
                while (rows.next()) if (name.equalsIgnoreCase(rows.getString("INDEX_NAME"))) return;
            }
        }
        execute(connection, ddl);
    }
    static void execute(Connection connection, String sql) throws Exception {
        try (var statement = connection.createStatement()) { statement.execute(sql); }
    }
    private record Fact(long id, String identity) {}
}
