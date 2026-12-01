package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Durable immutable sandbox request reservations and append-only transition evidence. */
public class V59__SandboxOperationJournal extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        String product = context.getConnection().getMetaData().getDatabaseProductName();
        String normalized = product == null ? "" : product.toLowerCase(java.util.Locale.ROOT);
        String payloadType;
        if (normalized.contains("mysql")) payloadType = "LONGTEXT";
        else if (normalized.equals("h2")) payloadType = "CLOB";
        else throw new java.sql.SQLException("V59 does not support database product: " + product);
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("CREATE TABLE agent_sandbox_execution ("
                    + "execution_digest VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + "idempotency_digest VARCHAR(64) NOT NULL UNIQUE,"
                    + "request_digest VARCHAR(64) NOT NULL,request_payload " + payloadType + " NOT NULL,"
                    + "request_payload_digest VARCHAR(64) NOT NULL,"
                    + "provider_id VARCHAR(128) NOT NULL,descriptor_digest VARCHAR(64) NOT NULL,"
                    + "acceptance_digest VARCHAR(64) NOT NULL,provider_operation_id VARCHAR(128),execution_state VARCHAR(32) NOT NULL,"
                    + "entry_version BIGINT NOT NULL,cancellation_requested BOOLEAN NOT NULL,"
                    + "submission_json " + payloadType + ",observation_json " + payloadType + ","
                    + "created_ms BIGINT NOT NULL,updated_ms BIGINT NOT NULL,"
                    + "CONSTRAINT ck_sandbox_execution_state CHECK (execution_state IN "
                    + "('RESERVED','DISPATCH_INTENT','SUBMITTED','UNKNOWN','CANCEL_INTENT','QUEUED','RUNNING','CLEANUP_UNKNOWN','SUCCEEDED','FAILED','CANCELLED','EXPIRED')),"
                    + "CONSTRAINT ck_sandbox_entry_version CHECK (entry_version>=0))");
            statement.execute("CREATE INDEX idx_sandbox_execution_recovery ON agent_sandbox_execution(execution_state,updated_ms)");
            statement.execute("CREATE TABLE agent_sandbox_execution_event ("
                    + "execution_digest VARCHAR(64) NOT NULL,event_sequence BIGINT NOT NULL,"
                    + "event_type VARCHAR(32) NOT NULL,from_state VARCHAR(32),to_state VARCHAR(32) NOT NULL,"
                    + "evidence_json " + payloadType + ",evidence_digest VARCHAR(64),created_ms BIGINT NOT NULL,"
                    + "PRIMARY KEY (execution_digest,event_sequence),"
                    + "CONSTRAINT ck_sandbox_event_sequence CHECK (event_sequence>=0))");
        }
    }
}
