package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Shared approval decisions remain bound to a short-lived original execution waiter. */
public class V50__SharedInvocationApprovals extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                CREATE TABLE IF NOT EXISTS agent_invocation_approvals (
                    grant_token VARCHAR(80) PRIMARY KEY,
                    session_id VARCHAR(128) NOT NULL,
                    tool_name VARCHAR(256) NOT NULL,
                    arguments_digest VARCHAR(64) NOT NULL,
                    expires_at_ms BIGINT NOT NULL,
                    ask_status VARCHAR(16) NOT NULL,
                    waiter_token VARCHAR(64),
                    lease_until_ms BIGINT NOT NULL,
                    row_version BIGINT NOT NULL,
                    updated_at_ms BIGINT NOT NULL
                )
                """);
            statement.execute("CREATE INDEX idx_aia_session ON agent_invocation_approvals(session_id, ask_status)");
            statement.execute("CREATE INDEX idx_aia_expiry ON agent_invocation_approvals(expires_at_ms)");
        }
    }
}
