package com.miniagent.migration;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Durable, never-expiring exclusive claims for observed workspace file targets. */
public class V58__FileTargetClaims extends BaseJavaMigration {
    /** Reserved digest that blocks every new target claim after an ambiguous legacy backfill. */
    public static final String GLOBAL_QUARANTINE_TARGET = "0".repeat(64);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String QUARANTINED_BINDING = "0".repeat(64);

    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS agent_file_target_claim (
                      target_digest VARCHAR(64) NOT NULL PRIMARY KEY,
                      claim_state VARCHAR(16) NOT NULL,
                      operation_digest VARCHAR(64) NOT NULL,
                      operation_attempt INTEGER NOT NULL,
                      effect_digest VARCHAR(64) NOT NULL,
                      effect_attempt INTEGER NOT NULL,
                      intent_digest VARCHAR(64) NOT NULL,
                      created_ms BIGINT NOT NULL,
                      updated_ms BIGINT NOT NULL,
                      CONSTRAINT ck_file_target_claim_state CHECK (claim_state IN ('ACTIVE','QUARANTINED'))
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS agent_file_target_claim_guard (
                      guard_id INTEGER NOT NULL PRIMARY KEY,
                      quarantined BOOLEAN NOT NULL,
                      CONSTRAINT ck_file_target_guard_id CHECK (guard_id=1)
                    )
                    """);
        }
        try (var insert = connection.prepareStatement(
                "INSERT INTO agent_file_target_claim_guard (guard_id,quarantined) VALUES (1,FALSE)")) {
            insert.executeUpdate();
        } catch (java.sql.SQLException alreadyInitialized) {
            try (var verify = connection.prepareStatement("SELECT quarantined FROM agent_file_target_claim_guard"
                    + " WHERE guard_id=1 FOR UPDATE"); var rows = verify.executeQuery()) {
                if (!rows.next() || rows.next()) throw alreadyInitialized;
            }
        }

        Map<String, List<LegacyClaim>> unresolvedByTarget = new LinkedHashMap<>();
        boolean globalQuarantine = false;
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT receipt_key_digest,operation_attempt,effect_key_digest,effect_attempt,"
                     + "intent_digest,authority,outcome,reason_code,dispatched_flag,pre_snapshot_json,pre_snapshot_digest,"
                     + "post_snapshot_json,created_ms,updated_ms,scope_digest,observation_nonce,observer_id"
                     + " FROM agent_action_effect_observation")) {
            while (rows.next()) {
                LegacyClaim row = new LegacyClaim(rows.getString(1), rows.getInt(2), rows.getString(3), rows.getInt(4),
                        rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8), rows.getBoolean(9),
                        rows.getString(10), rows.getString(11), rows.getString(12), rows.getLong(13), rows.getLong(14),
                        rows.getString(15), rows.getString(16), rows.getString(17));
                if (closed(row, connection)) continue;
                LegacySnapshot before = parse(row.preSnapshot());
                if (!isDigest(row.preDigest()) || !hash(Objects.requireNonNullElse(row.preSnapshot(), "")).equals(row.preDigest())
                        || !reliableIdentity(row, before)) {
                    globalQuarantine = true;
                    continue;
                }
                unresolvedByTarget.computeIfAbsent(before.targetIdentity(), ignored -> new ArrayList<>()).add(row);
            }
        }

        long now = System.currentTimeMillis();
        for (var entry : unresolvedByTarget.entrySet()) {
            String target = entry.getKey();
            List<LegacyClaim> claims = entry.getValue();
            LegacyClaim only = claims.size() == 1 ? claims.getFirst() : null;
            boolean active = only != null && "INDETERMINATE".equals(only.outcome()) && only.postSnapshot() == null
                    && !only.dispatched() && "PREPARED".equals(only.reason())
                    && isDigest(only.operation()) && only.operationAttempt() > 0
                    && isDigest(only.effect()) && only.effectAttempt() > 0 && isDigest(only.intent())
                    && !only.operation().equals(only.effect());
            upsertConservative(connection, new Claim(target, active ? "ACTIVE" : "QUARANTINED",
                    active ? only.operation() : QUARANTINED_BINDING, active ? only.operationAttempt() : 0,
                    active ? only.effect() : QUARANTINED_BINDING, active ? only.effectAttempt() : 0,
                    active ? only.intent() : QUARANTINED_BINDING, now, now));
        }
        if (globalQuarantine) {
            upsertConservative(connection, new Claim(GLOBAL_QUARANTINE_TARGET, "QUARANTINED",
                    QUARANTINED_BINDING, 0, QUARANTINED_BINDING, 0, QUARANTINED_BINDING, now, now));
            try (var update = connection.prepareStatement("UPDATE agent_file_target_claim_guard SET quarantined=TRUE WHERE guard_id=1")) {
                if (update.executeUpdate() != 1) throw new java.sql.SQLException("V58 quarantine guard row missing");
            }
        }
        boolean sentinelPresent;
        try (var sentinel = connection.prepareStatement("SELECT COUNT(*) FROM agent_file_target_claim"
                + " WHERE target_digest=? AND claim_state='QUARANTINED'")) {
            sentinel.setString(1, GLOBAL_QUARANTINE_TARGET);
            try (var rows = sentinel.executeQuery()) {
                sentinelPresent = rows.next() && rows.getInt(1) > 0;
            }
        }
        if (sentinelPresent) {
            try (var update = connection.prepareStatement("UPDATE agent_file_target_claim_guard SET quarantined=TRUE WHERE guard_id=1")) {
                if (update.executeUpdate() != 1) throw new java.sql.SQLException("V58 quarantine guard row missing");
            }
        }
    }

    private static void upsertConservative(java.sql.Connection connection, Claim planned) throws Exception {
        try (var select = connection.prepareStatement("SELECT claim_state,operation_digest,operation_attempt,"
                + "effect_digest,effect_attempt,intent_digest FROM agent_file_target_claim WHERE target_digest=? FOR UPDATE")) {
            select.setString(1, planned.target());
            try (var rows = select.executeQuery()) {
                if (rows.next()) {
                    String currentState = rows.getString(1);
                    boolean identical = planned.state().equals(currentState)
                            && planned.operation().equals(rows.getString(2))
                            && planned.operationAttempt() == rows.getInt(3)
                            && planned.effect().equals(rows.getString(4))
                            && planned.effectAttempt() == rows.getInt(5)
                            && planned.intent().equals(rows.getString(6));
                    if (identical || "QUARANTINED".equals(currentState)) return;
                    // A retry or conflicting historical rows can only make the
                    // existing row more restrictive; it can never free a target.
                    quarantine(connection, planned.target(), System.currentTimeMillis());
                    return;
                }
            }
        }
        try (var insert = connection.prepareStatement("INSERT INTO agent_file_target_claim"
                + " (target_digest,claim_state,operation_digest,operation_attempt,effect_digest,effect_attempt,intent_digest,created_ms,updated_ms)"
                + " VALUES (?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, planned.target()); insert.setString(2, planned.state());
            insert.setString(3, planned.operation()); insert.setInt(4, planned.operationAttempt());
            insert.setString(5, planned.effect()); insert.setInt(6, planned.effectAttempt());
            insert.setString(7, planned.intent()); insert.setLong(8, planned.created()); insert.setLong(9, planned.updated());
            insert.executeUpdate();
        } catch (java.sql.SQLException duplicate) {
            // A concurrent migration runner may have inserted after the lock
            // read. Verify/restrict the winner on a fresh statement.
            try (var select = connection.prepareStatement("SELECT claim_state,operation_digest,operation_attempt,"
                    + "effect_digest,effect_attempt,intent_digest FROM agent_file_target_claim WHERE target_digest=? FOR UPDATE")) {
                select.setString(1, planned.target());
                try (var rows = select.executeQuery()) {
                    if (!rows.next()) throw duplicate;
                    boolean identical = planned.state().equals(rows.getString(1))
                            && planned.operation().equals(rows.getString(2))
                            && planned.operationAttempt() == rows.getInt(3)
                            && planned.effect().equals(rows.getString(4))
                            && planned.effectAttempt() == rows.getInt(5)
                            && planned.intent().equals(rows.getString(6));
                    if (!identical && !"QUARANTINED".equals(rows.getString(1)))
                        quarantine(connection, planned.target(), System.currentTimeMillis());
                }
            }
        }
    }

    private static void quarantine(java.sql.Connection connection, String target, long now) throws Exception {
        try (var update = connection.prepareStatement("UPDATE agent_file_target_claim SET claim_state='QUARANTINED',"
                + "operation_digest=?,operation_attempt=0,effect_digest=?,effect_attempt=0,intent_digest=?,updated_ms=?"
                + " WHERE target_digest=?")) {
            update.setString(1, QUARANTINED_BINDING); update.setString(2, QUARANTINED_BINDING);
            update.setString(3, QUARANTINED_BINDING); update.setLong(4, now); update.setString(5, target);
            update.executeUpdate();
        }
    }

    private static boolean closed(LegacyClaim row, java.sql.Connection connection) throws Exception {
        if (!"AUTHORITATIVE".equals(row.authority()) || !"APPLIED".equals(row.outcome())
                || !"EXPECTED_POSTCONDITION_OBSERVED".equals(row.reason()) || !row.dispatched()
                || row.preSnapshot() == null || row.postSnapshot() == null || !isDigest(row.intent())
                || !isDigest(row.scope()) || !isDigest(row.nonce()) || !isDigest(row.observer())
                || !isDigest(row.operation()) || !isDigest(row.effect()) || row.operation().equals(row.effect())
                || row.operationAttempt() < 1 || row.effectAttempt() < 1 || row.created() < 0
                || row.updated() < row.created() || !isDigest(row.preDigest())
                || !hash(row.preSnapshot()).equals(row.preDigest())) return false;
        LegacySnapshot before = parse(row.preSnapshot()), after = parse(row.postSnapshot());
        if (!validClosedSnapshot(row, before) || !validClosedSnapshot(row, after)
                || !before.ownerDigest().equals(after.ownerDigest())
                || !before.workspaceIdentity().equals(after.workspaceIdentity())
                || !before.targetIdentity().equals(after.targetIdentity())
                || !before.pathIdentity().equals(after.pathIdentity())
                || after.capturedAtMonotonicNanos() <= before.capturedAtMonotonicNanos()
                || !(before.exists() != after.exists()
                    || !before.fileIdentityDigest().equals(after.fileIdentityDigest())
                    || before.sizeBytes() != after.sizeBytes()
                    || before.modifiedAtMillis() != after.modifiedAtMillis()
                    || !before.contentSha256().equals(after.contentSha256()))) return false;
        return successfulAttempt(connection, row.operation(), row.operationAttempt())
                && successfulAttempt(connection, row.effect(), row.effectAttempt());
    }

    private static boolean successfulAttempt(java.sql.Connection connection, String digest, int attempt) throws Exception {
        try (var receipt = connection.prepareStatement("SELECT execution_status,attempt FROM agent_action_receipt WHERE key_digest=?")) {
            receipt.setString(1, digest);
            try (var rows = receipt.executeQuery()) {
                if (!rows.next() || !"SUCCEEDED".equals(rows.getString(1)) || rows.getInt(2) != attempt || rows.next()) return false;
            }
        }
        try (var events = connection.prepareStatement("SELECT COUNT(*),SUM(CASE WHEN event_source='TERMINAL_APPEND'"
                + " AND from_status='RUNNING' AND to_status='SUCCEEDED' AND error_code NOT IN (?,?)"
                + " THEN 1 ELSE 0 END) FROM agent_action_receipt_event WHERE receipt_key_digest=? AND attempt=?"
                + " AND event_source IN ('TERMINAL_APPEND','HUMAN_RECONCILE')")) {
            events.setString(1, "EFFECT_RETRY_NO_DISPATCH"); events.setString(2, "EFFECT_RETRY_VERIFIED_SANDBOX");
            events.setString(3, digest); events.setInt(4, attempt);
            try (var rows = events.executeQuery()) {
                return rows.next() && rows.getInt(1) == 1 && rows.getInt(2) == 1;
            }
        }
    }

    private static LegacySnapshot parse(String json) {
        if (json == null || json.length() > 65_536) return null;
        try {
            return JSON.readerFor(LegacySnapshot.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(json);
        } catch (Exception malformed) { return null; }
    }

    private static boolean reliableIdentity(LegacyClaim row, LegacySnapshot snapshot) {
        return snapshot != null && Objects.equals(row.intent(), snapshot.intentDigest())
                && isDigest(snapshot.ownerDigest()) && isDigest(snapshot.workspaceIdentity())
                && isDigest(snapshot.targetIdentity())
                && !GLOBAL_QUARANTINE_TARGET.equals(snapshot.targetIdentity())
                && snapshot.pathIdentity() != null && (snapshot.pathIdentity().isEmpty() || isDigest(snapshot.pathIdentity()))
                && isDigest(snapshot.observerId()) && isDigest(snapshot.observationNonce())
                && Objects.equals(row.observer(), snapshot.observerId())
                && Objects.equals(row.nonce(), snapshot.observationNonce())
                && (!snapshot.exists() || isDigest(snapshot.contentSha256()));
    }

    private static boolean validClosedSnapshot(LegacyClaim row, LegacySnapshot snapshot) {
        if (!reliableIdentity(row, snapshot) || !snapshot.authoritative() || !"".equals(snapshot.failureCode())
                || !isDigest(snapshot.pathIdentity()) || snapshot.sizeBytes() < 0) return false;
        return snapshot.exists() ? isDigest(snapshot.fileIdentityDigest()) && isDigest(snapshot.contentSha256())
                : "".equals(snapshot.fileIdentityDigest()) && "".equals(snapshot.contentSha256())
                    && snapshot.sizeBytes() == 0 && snapshot.modifiedAtMillis() == 0;
    }

    private static boolean isDigest(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private record LegacyClaim(String operation, int operationAttempt, String effect, int effectAttempt,
                               String intent, String authority, String outcome, String reason, boolean dispatched,
                               String preSnapshot, String preDigest, String postSnapshot, long created, long updated,
                               String scope, String nonce, String observer) { }
    private record Claim(String target, String state, String operation, int operationAttempt,
                         String effect, int effectAttempt, String intent, long created, long updated) { }
    private record LegacySnapshot(String observerId, String ownerDigest, String intentDigest,
                                  String observationNonce, String workspaceIdentity, String targetIdentity,
                                  String pathIdentity, boolean authoritative, boolean exists,
                                  String fileIdentityDigest, long sizeBytes, long modifiedAtMillis,
                                  String contentSha256, String failureCode, long capturedAtMonotonicNanos) { }
}
