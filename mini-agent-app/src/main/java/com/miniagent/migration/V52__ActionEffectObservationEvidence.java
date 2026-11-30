package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Durable, digest-only before/after evidence paired with one action attempt. */
public class V52__ActionEffectObservationEvidence extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TABLE agent_action_effect_observation (
                      receipt_key_digest VARCHAR(64) NOT NULL,
                      operation_attempt INTEGER NOT NULL,
                      effect_key_digest VARCHAR(64) NOT NULL,
                      effect_attempt INTEGER NOT NULL,
                      scope_digest VARCHAR(64) NOT NULL,
                      intent_digest VARCHAR(64) NOT NULL,
                      observation_nonce VARCHAR(128) NOT NULL,
                      observer_id VARCHAR(128) NOT NULL,
                      authority VARCHAR(24) NOT NULL,
                      outcome VARCHAR(24) NOT NULL,
                      reason_code VARCHAR(128) NOT NULL,
                      required_flag BOOLEAN NOT NULL,
                      dispatched_flag BOOLEAN NOT NULL,
                      pre_snapshot_json TEXT NOT NULL,
                      pre_snapshot_digest VARCHAR(64) NOT NULL,
                      post_snapshot_json TEXT,
                      created_ms BIGINT NOT NULL,
                      updated_ms BIGINT NOT NULL,
                      PRIMARY KEY (receipt_key_digest, operation_attempt, effect_key_digest, effect_attempt)
                    )
                    """);
            statement.execute("CREATE INDEX ix_action_effect_observation_effect"
                    + " ON agent_action_effect_observation (effect_key_digest, effect_attempt)");
        }
    }
}
