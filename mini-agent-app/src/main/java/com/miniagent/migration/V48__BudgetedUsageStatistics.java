package com.miniagent.migration;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
public class V48__BudgetedUsageStatistics extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        V45__ReliableSemanticFactIdentity.addColumn(context.getConnection(),"membership_usage_outbox",
                "budgeted","BOOLEAN NOT NULL DEFAULT FALSE");
    }
}
