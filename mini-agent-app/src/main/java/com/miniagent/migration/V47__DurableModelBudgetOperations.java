package com.miniagent.migration;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
public class V47__DurableModelBudgetOperations extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        try(var statement=context.getConnection().createStatement()) {
            statement.execute("""
                CREATE TABLE IF NOT EXISTS agent_model_budget_operations (
                  request_id VARCHAR(128) PRIMARY KEY,
                  local_user_id BIGINT NOT NULL,
                  account_user_id BIGINT NOT NULL,
                  reserved_tokens BIGINT NOT NULL,
                  actual_tokens BIGINT NOT NULL DEFAULT 0,
                  state VARCHAR(32) NOT NULL,
                  updated_at_ms BIGINT NOT NULL
                )
                """);
        }
    }
}
