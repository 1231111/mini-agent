package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Exact action/effect attempts associated before isolated sandbox dispatch, never model-authored selectors. */
public class V61__SandboxActionCorrelations extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TABLE agent_sandbox_action_correlation (
                        operation_digest VARCHAR(64) NOT NULL,
                        operation_attempt INTEGER NOT NULL,
                        operation_arguments_hash VARCHAR(64) NOT NULL,
                        effect_digest VARCHAR(64) NOT NULL,
                        effect_attempt INTEGER NOT NULL,
                        effect_arguments_hash VARCHAR(64) NOT NULL,
                        identity_digest VARCHAR(64) NOT NULL,
                        identity_json VARCHAR(2048) NOT NULL,
                        request_digest VARCHAR(64) NOT NULL,
                        command_sha256 VARCHAR(64) NOT NULL,
                        plan_node_digest VARCHAR(64) NOT NULL,
                        resolution_status VARCHAR(16),
                        resolution_proof_digest VARCHAR(64),
                        created_ms BIGINT NOT NULL,
                        updated_ms BIGINT NOT NULL,
                        PRIMARY KEY (operation_digest, operation_attempt),
                        CONSTRAINT ux_sandbox_correlation_effect UNIQUE (effect_digest, effect_attempt),
                        CONSTRAINT ux_sandbox_correlation_identity UNIQUE (identity_digest),
                        CONSTRAINT fk_sandbox_correlation_operation FOREIGN KEY (operation_digest) REFERENCES agent_action_receipt(key_digest),
                        CONSTRAINT fk_sandbox_correlation_effect FOREIGN KEY (effect_digest) REFERENCES agent_action_receipt(key_digest),
                        CONSTRAINT ck_sandbox_correlation_attempt CHECK (operation_attempt>0 AND effect_attempt>0),
                        CONSTRAINT ck_sandbox_correlation_resolution CHECK (
                            (resolution_status IS NULL AND resolution_proof_digest IS NULL)
                            OR (resolution_status IN ('SUCCEEDED','FAILED') AND resolution_proof_digest IS NOT NULL))
                    )
                    """);
            statement.execute("CREATE INDEX idx_sandbox_correlation_node ON agent_sandbox_action_correlation(plan_node_digest,updated_ms)");
        }
    }
}
