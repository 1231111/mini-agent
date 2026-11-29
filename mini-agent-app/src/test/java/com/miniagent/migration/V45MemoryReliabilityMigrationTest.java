package com.miniagent.migration;

import com.miniagent.agent.memory.manager.SemanticFactIdentity;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class V45MemoryReliabilityMigrationTest {
    @Test void preservesConflictingHistoryAndBuildsExactCaseSensitiveUniqueCurrentSlot() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:migrate-memory;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE agent_semantic_facts(id BIGINT PRIMARY KEY, tenant_id VARCHAR(64), scope_type VARCHAR(32), "
                + "scope_id VARCHAR(128), subject VARCHAR(512), predicate VARCHAR(256), valid_to TIMESTAMP, superseded_by BIGINT, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE agent_memory_index_outbox(id BIGINT PRIMARY KEY, status VARCHAR(16), next_attempt_at TIMESTAMP)");
        jdbc.update("INSERT INTO agent_semantic_facts(id, tenant_id, scope_type, scope_id, subject, predicate) VALUES (1, 't', 'USER', '7', '数据库', 'uses'), (2, 't', 'USER', '7', '数据库', 'uses'), (3, 't', 'USER', '7', 'DATABASE', 'uses')");
        jdbc.update("INSERT INTO agent_memory_index_outbox(id, status) VALUES (1, 'PROCESSING')");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V45__ReliableSemanticFactIdentity().migrate(context);
            new V46__MemoryIndexClaimLease().migrate(context);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_semantic_facts", Long.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT superseded_by FROM agent_semantic_facts WHERE id=1", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_semantic_facts WHERE active_identity_key IS NOT NULL", Long.class)).isEqualTo(2);
        String identity = SemanticFactIdentity.key("t", "USER", "7", "数据库", "uses");
        assertThat(jdbc.queryForObject("SELECT active_identity_key FROM agent_semantic_facts WHERE id=2", String.class)).isEqualTo(identity);
        assertThatThrownBy(() -> jdbc.update("UPDATE agent_semantic_facts SET active_identity_key=? WHERE id=1", identity))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_memory_index_outbox WHERE id=1", String.class)).isEqualTo("PENDING");
    }
}
