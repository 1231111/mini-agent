package com.miniagent.migration;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class V47TokenBudgetMigrationTest {
    @Test void desktopHibernateMayHaveAlreadyCreatedBudgetedOutboxField() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:app-budget-migrate;MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);jdbc.execute("CREATE TABLE membership_usage_outbox(id BIGINT PRIMARY KEY,budgeted BOOLEAN NOT NULL DEFAULT FALSE)");
        try(var connection=source.getConnection()){
            Context context=mock(Context.class);when(context.getConnection()).thenReturn(connection);
            for(int pass=0;pass<2;pass++){new V47__DurableModelBudgetOperations().migrate(context);new V48__BudgetedUsageStatistics().migrate(context);}
        }
        jdbc.update("INSERT INTO membership_usage_outbox(id) VALUES(1)");
        assertThat(jdbc.queryForObject("SELECT budgeted FROM membership_usage_outbox",Boolean.class)).isFalse();
    }
}
