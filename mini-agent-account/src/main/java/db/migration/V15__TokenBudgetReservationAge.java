package db.migration;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
public class V15__TokenBudgetReservationAge extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        V13__AuthoritativeTokenBudget.addColumn(context.getConnection(),"account_token_reservations",
                "created_at","DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
    }
}
