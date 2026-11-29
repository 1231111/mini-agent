package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.Connection;

/** Bound recovery/claim scans by status and cursor rather than scanning task history. */
public class V49__GoalRecoveryScanIndexes extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        index(context.getConnection(), "agent_task_runs", "idx_run_status_id", "status,id");
        index(context.getConnection(), "agent_pending_goals", "idx_goal_state_wakeup", "goal_state,next_wakeup_ms");
        index(context.getConnection(), "agent_pending_goals", "idx_goal_state_lease", "goal_state,lease_until_ms");
        index(context.getConnection(), "agent_pending_goals", "idx_goal_owner_session", "user_id,session_id,updated_ms");
    }
    private static void index(Connection connection, String table, String name, String columns) throws Exception {
        for (String candidate : new String[]{table, table.toUpperCase(java.util.Locale.ROOT)}) {
            try (var indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), null, candidate, false, false)) {
                while (indexes.next()) if (name.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) return;
            }
        }
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE INDEX " + name + " ON " + table + " (" + columns + ")");
        }
    }
}
