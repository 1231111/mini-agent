package db.migration;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
public class V16__SeparateBudgetedUsageStatistics extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var connection=context.getConnection();
        V13__AuthoritativeTokenBudget.addColumn(connection,"membership_usage_events","budgeted","BOOLEAN NOT NULL DEFAULT FALSE");
        V13__AuthoritativeTokenBudget.addColumn(connection,"account_token_budget_days","legacy_tokens","BIGINT NOT NULL DEFAULT 0");
        V13__AuthoritativeTokenBudget.addColumn(connection,"user_llm_call_usage","budgeted","BOOLEAN NOT NULL DEFAULT FALSE");
    }
}
