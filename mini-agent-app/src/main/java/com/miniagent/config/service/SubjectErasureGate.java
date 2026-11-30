package com.miniagent.config.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Serializes gate creation and subsequent writes in tenant -> user -> gate -> session order. */
public final class SubjectErasureGate {
    private SubjectErasureGate() { }

    public record State(String status, boolean enabled) { }

    public static State lock(JdbcTemplate jdbc, String tenantId, long userId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("SUBJECT_GATE_REQUIRES_TRANSACTION");
        if (tenantId == null || tenantId.isBlank() || userId <= 0)
            throw new IllegalArgumentException("SUBJECT_GATE_OWNER_REQUIRED");
        long tenantNumber;
        try { tenantNumber = Long.parseLong(tenantId); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("SUBJECT_GATE_OWNER_REQUIRED", invalid); }
        if (tenantNumber <= 0 || !Long.toString(tenantNumber).equals(tenantId))
            throw new IllegalArgumentException("SUBJECT_GATE_OWNER_REQUIRED");
        List<Boolean> tenants = jdbc.query("SELECT enabled FROM tenants WHERE id=? FOR UPDATE",
                (row, index) -> row.getObject(1) != null && row.getBoolean(1), tenantNumber);
        List<UserState> users = jdbc.query("SELECT tenant_id,enabled FROM users WHERE id=? FOR UPDATE",
                (row, index) -> new UserState(row.getString(1), row.getObject(2) != null && row.getBoolean(2)), userId);
        if (tenants.size() != 1 || users.size() != 1 || !Objects.equals(tenantId, users.get(0).tenant()))
            throw new IllegalStateException("SUBJECT_GATE_OWNER_MISMATCH");
        boolean enabled = tenants.get(0) && users.get(0).enabled();
        List<String> states = jdbc.query("SELECT status FROM memory_subject_erasure WHERE tenant_id=? AND user_id=? FOR UPDATE",
                (row, index) -> row.getString(1), tenantId, userId);
        if (states.size() > 1) throw new IllegalStateException("SUBJECT_GATE_AMBIGUOUS");
        if (!states.isEmpty()) return new State(states.get(0), enabled);
        jdbc.update("INSERT INTO memory_subject_erasure(tenant_id,user_id,subject_hash,status,updated_at,next_attempt_at,attempts)"
                        + " VALUES(?,?,?,'ACTIVE',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),0)",
                tenantId, userId, subjectHash(tenantId, userId));
        return new State("ACTIVE", enabled);
    }

    private record UserState(String tenant, boolean enabled) { }

    private static String subjectHash(String tenantId, long userId) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((tenantId + ":" + userId).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }
}
