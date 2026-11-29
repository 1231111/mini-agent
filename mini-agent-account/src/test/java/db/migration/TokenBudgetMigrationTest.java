package db.migration;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class TokenBudgetMigrationTest {
    @Test void addsBudgetSchemaOnExistingSharedColumnsAndCanBeReapplied() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:account-budget-migrate;MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY,daily_token_limit_override BIGINT)");
        jdbc.execute("CREATE TABLE membership_usage_events(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE user_llm_call_usage(id BIGINT PRIMARY KEY)");
        try(var connection=source.getConnection()) {
            Context context=mock(Context.class);when(context.getConnection()).thenReturn(connection);
            for(int pass=0;pass<2;pass++) {
                new V13__AuthoritativeTokenBudget().migrate(context);
                new V15__TokenBudgetReservationAge().migrate(context);
                new V16__SeparateBudgetedUsageStatistics().migrate(context);
            }
        }
        jdbc.update("INSERT INTO account_token_reservations(user_id,request_id,usage_day,reserved_tokens,status) VALUES(1,'check',CURRENT_DATE,10,'RESERVED')");
        assertThat(jdbc.queryForObject("SELECT created_at FROM account_token_reservations",java.sql.Timestamp.class)).isNotNull();
        jdbc.update("INSERT INTO membership_usage_events(id) VALUES(1)");
        assertThat(jdbc.queryForObject("SELECT budgeted FROM membership_usage_events",Boolean.class)).isFalse();
    }
}
