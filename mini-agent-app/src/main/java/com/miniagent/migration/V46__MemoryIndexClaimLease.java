package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Durable queue ownership; an expired worker cannot acknowledge another worker's delivery. */
public class V46__MemoryIndexClaimLease extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!V45__ReliableSemanticFactIdentity.tableExists(connection, "agent_memory_index_outbox")) return;
        V45__ReliableSemanticFactIdentity.addColumn(connection, "agent_memory_index_outbox", "claim_token", "VARCHAR(64)");
        V45__ReliableSemanticFactIdentity.addColumn(connection, "agent_memory_index_outbox", "lease_until", "TIMESTAMP(6)");
        V45__ReliableSemanticFactIdentity.execute(connection, "UPDATE agent_memory_index_outbox "
                + "SET status = 'PENDING', next_attempt_at = CURRENT_TIMESTAMP "
                + "WHERE status = 'PROCESSING' AND claim_token IS NULL");
    }
}
