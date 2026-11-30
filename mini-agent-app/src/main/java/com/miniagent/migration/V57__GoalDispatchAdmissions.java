package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Records durable goal admission independently of the worker lifetime. */
public class V57__GoalDispatchAdmissions extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TABLE agent_goal_dispatch_admission (
                        admission_id VARCHAR(36) NOT NULL PRIMARY KEY,
                        goal_id VARCHAR(64) NOT NULL,
                        session_id VARCHAR(100) NOT NULL,
                        user_id BIGINT NOT NULL,
                        tenant_id VARCHAR(100) NOT NULL,
                        claim_token VARCHAR(64) NOT NULL,
                        operation_digest VARCHAR(64) NOT NULL,
                        operation_attempt INTEGER NOT NULL,
                        effect_digest VARCHAR(64),
                        effect_attempt INTEGER,
                        admission_state VARCHAR(16) NOT NULL,
                        created_ms BIGINT NOT NULL,
                        updated_ms BIGINT NOT NULL,
                        CONSTRAINT ux_goal_admission_operation UNIQUE (operation_digest, operation_attempt),
                        CONSTRAINT ck_goal_admission_effect_pair CHECK (
                            (effect_digest IS NULL AND effect_attempt IS NULL)
                            OR (effect_digest IS NOT NULL AND effect_attempt IS NOT NULL)),
                        CONSTRAINT ck_goal_admission_state CHECK (admission_state IN ('OPEN', 'UNKNOWN', 'CLOSED'))
                    )
                    """);
            statement.execute("CREATE INDEX idx_goal_admission_state ON agent_goal_dispatch_admission(goal_id, admission_state)");
            statement.execute("CREATE INDEX idx_goal_admission_session ON agent_goal_dispatch_admission(session_id, user_id, admission_state)");
            // V49 already owns idx_goal_owner_session with a different trailing
            // column; this index gives admission locking a stable goal order.
            statement.execute("CREATE INDEX idx_goal_admission_owner ON agent_pending_goals(user_id, session_id, goal_id)");
        }
    }
}
