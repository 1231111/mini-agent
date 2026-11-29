package com.miniagent.agent.memory.manager;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Serialize first insert and replacements across replicas, using the canonical database. */
@Component
public class SemanticFactWriteLock {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate createRow;

    public SemanticFactWriteLock(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.createRow = new TransactionTemplate(transactions);
        this.createRow.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void lock(String identity) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Fact writes require a transaction");
        }
        // A failed first-insert race must not mark the caller's fact transaction rollback-only.
        // Only create missing rows; existing rows are never updated in the inner transaction.
        if (Boolean.FALSE.equals(createRow.execute(status ->
                !jdbc.queryForList("SELECT identity_key FROM agent_memory_fact_locks WHERE identity_key = ?",
                        String.class, identity).isEmpty()))) {
            try {
                createRow.executeWithoutResult(status -> jdbc.update(
                        "INSERT INTO agent_memory_fact_locks(identity_key) VALUES (?)", identity));
            } catch (DuplicateKeyException anotherWriterCreatedIt) {
                // The winner committed the same identity row.
            }
        }
        jdbc.queryForObject("SELECT identity_key FROM agent_memory_fact_locks WHERE identity_key = ? FOR UPDATE",
                String.class, identity);
    }
}
