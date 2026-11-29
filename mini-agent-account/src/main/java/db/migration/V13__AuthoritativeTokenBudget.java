package db.migration;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.Connection;
/** Metadata checks work on MySQL as well as H2 and tolerate agent-owned shared columns. */
public class V13__AuthoritativeTokenBudget extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var connection=context.getConnection();
        addColumn(connection,"users","daily_token_limit_override","BIGINT NULL");
        try(var sql=connection.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS account_token_budget_days (id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,"
                    +"user_id BIGINT NOT NULL,usage_day DATE NOT NULL,used_tokens BIGINT NOT NULL DEFAULT 0,"
                    +"reserved_tokens BIGINT NOT NULL DEFAULT 0,CONSTRAINT uk_budget_user_day UNIQUE(user_id,usage_day))");
            sql.execute("CREATE TABLE IF NOT EXISTS account_token_reservations (id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,"
                    +"user_id BIGINT NOT NULL,request_id VARCHAR(128) NOT NULL,usage_day DATE NOT NULL,"
                    +"reserved_tokens BIGINT NOT NULL,actual_tokens BIGINT NOT NULL DEFAULT 0,status VARCHAR(16) NOT NULL,"
                    +"CONSTRAINT uk_budget_user_request UNIQUE(user_id,request_id))");
        }
    }
    static void addColumn(Connection connection,String table,String column,String type) throws Exception {
        try(var columns=connection.getMetaData().getColumns(connection.getCatalog(),null,"%","%")) {
            while(columns.next())if(table.equalsIgnoreCase(columns.getString("TABLE_NAME"))
                    &&column.equalsIgnoreCase(columns.getString("COLUMN_NAME")))return;
        }
        try(var sql=connection.createStatement()){sql.execute("ALTER TABLE "+table+" ADD COLUMN "+column+" "+type);}
    }
}
