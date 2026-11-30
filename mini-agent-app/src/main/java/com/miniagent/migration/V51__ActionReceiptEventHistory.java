package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.Locale;

/** Adds immutable, privacy-safe transitions for durable tool action receipts. */
public class V51__ActionReceiptEventHistory extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS agent_action_receipt_event (
                      event_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      receipt_key_digest VARCHAR(64) NOT NULL,
                      attempt INTEGER NOT NULL,
                      from_status VARCHAR(16),
                      to_status VARCHAR(16) NOT NULL,
                      event_source VARCHAR(32) NOT NULL,
                      error_code VARCHAR(64) NOT NULL,
                      result_digest VARCHAR(64) NOT NULL,
                      timestamp_ms BIGINT NOT NULL
                    )
                    """);
            if (!indexExists(context.getConnection(), "agent_action_receipt_event",
                    "ix_action_receipt_event_page")) {
                statement.execute("CREATE INDEX ix_action_receipt_event_page"
                        + " ON agent_action_receipt_event (receipt_key_digest, event_id)");
            }
            // Existing snapshots predate transition history. Record one explicit baseline
            // per receipt without claiming that this was the original execution path.
            statement.execute("""
                    INSERT INTO agent_action_receipt_event
                        (receipt_key_digest, attempt, from_status, to_status, event_source,
                         error_code, result_digest, timestamp_ms)
                    SELECT receipt.key_digest, receipt.attempt, NULL, receipt.execution_status,
                           'LEGACY_IMPORT', '', '', receipt.timestamp_ms
                    FROM agent_action_receipt receipt
                    WHERE NOT EXISTS (
                        SELECT 1 FROM agent_action_receipt_event ae
                        WHERE ae.receipt_key_digest = receipt.key_digest
                    )
                    """);
        }
    }

    private static boolean indexExists(Connection connection, String table, String index) throws Exception {
        for (String candidate : new String[]{table, table.toUpperCase(Locale.ROOT)}) {
            try (ResultSet indexes = connection.getMetaData().getIndexInfo(
                    connection.getCatalog(), null, candidate, false, false)) {
                while (indexes.next()) {
                    if (table.equalsIgnoreCase(indexes.getString("TABLE_NAME"))
                            && index.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) return true;
                }
            }
        }
        return false;
    }
}
