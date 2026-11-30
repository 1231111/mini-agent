package com.miniagent.config.service;

import com.miniagent.agent.permission.AskGrant;
import com.miniagent.agent.permission.SharedAskPersistence;
import com.miniagent.agent.tool.RegistrationIdentity;
import com.miniagent.common.context.OwnerContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/** Database CAS transports decisions across nodes, but grants no execution takeover rights. */
@Service
public class DbSharedAskPersistence implements SharedAskPersistence {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    public DbSharedAskPersistence(JdbcTemplate jdbc) {
        this(jdbc, new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }
    @Autowired
    public DbSharedAskPersistence(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
    }

    @Override public boolean insert(String session, State initial) {
        throw new IllegalStateException("OWNER_BOUND_APPROVAL_REQUIRED");
    }

    @Override public boolean insert(String session, State initial, OwnerContext owner) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            requireWritableOwner(session, owner);
            long epoch = ensureStandingSlot(session, initial.grant().toolName());
            return insertBound(session, initial, epoch);
        }));
    }

    private boolean insertBound(String session, State initial, long epoch) {
        if (session == null || session.isBlank() || session.length() > 128 || initial.version() != 0
                || initial.status() != Status.PENDING || initial.waiterToken() != null
                || initial.leaseUntilMillis() != 0 || initial.grant().toolName().length() > 256
                || initial.grant().registrationIdentity() == null || initial.decisionSource() != DecisionSource.NONE
                || initial.grant().decisionSource() != DecisionSource.NONE) {
            throw new IllegalArgumentException("Invalid initial approval");
        }
        try {
            return jdbc.update("INSERT INTO agent_invocation_approvals "
                            + "(grant_token, session_id, tool_name, arguments_digest, expires_at_ms, ask_status, waiter_token, lease_until_ms, row_version, updated_at_ms, registration_instance_id, registration_id, standing_epoch, decision_source) "
                            + "VALUES (?, ?, ?, ?, ?, ?, NULL, 0, 0, ?, ?, ?, ?, ?)",
                    initial.grant().token(), session, initial.grant().toolName(), initial.grant().argumentsDigest(),
                    initial.grant().expiresAtEpochMillis(), initial.status().name(), System.currentTimeMillis(),
                    initial.grant().registrationIdentity().instanceId(), initial.grant().registrationIdentity().registrationId(),
                    epoch, DecisionSource.NONE.name()) == 1;
        } catch (DuplicateKeyException collision) { return false; }
    }

    @Override public Optional<State> load(String session, String token) {
        return jdbc.query("SELECT * FROM agent_invocation_approvals WHERE session_id = ? AND grant_token = ?",
                (row, number) -> state(row), session, token).stream().findFirst();
    }

    @Override public Optional<State> load(String session, String token, OwnerContext owner) {
        return tx.execute(status -> { requireWritableOwner(session, owner); return load(session, token); });
    }

    @Override public boolean compareAndSet(String session, State expected, State next) {
        return false;
    }

    @Override public boolean compareAndSet(String session, State expected, State next, OwnerContext owner) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            requireWritableOwner(session, owner);
            return compareAndSetBound(session, expected, next);
        }));
    }

    private boolean compareAndSetBound(String session, State expected, State next) {
        long now = System.currentTimeMillis();
        if (!Objects.equals(expected.grant(), next.grant()) || next.version() != expected.version() + 1
                || !validTransition(expected, next)) throw new IllegalArgumentException("Invalid approval transition");
        RegistrationIdentity identity = expected.grant().registrationIdentity();
        // Pre-migration rows remain readable history and cannot drive transitions.
        if (identity == null) return false;
        if ((next.status() == Status.APPROVED || next.status() == Status.CONSUMED) && !expected.live(now)) return false;
        if (next.status() == Status.PENDING && (next.leaseUntilMillis() <= now
                || next.leaseUntilMillis() > next.grant().expiresAtEpochMillis())) return false;
        // Every mutation checks the exact version and ownership conditions as part of the write.
        // Stale reads and a late lease heartbeat cannot authorize an expired invocation.
        return jdbc.update("UPDATE agent_invocation_approvals SET ask_status = ?, waiter_token = ?, lease_until_ms = ?, "
                        + "row_version = ?, updated_at_ms = ?, decision_source = ? WHERE session_id = ? AND grant_token = ? AND row_version = ? "
                        + "AND ask_status = ? AND (? = 'EXPIRED' OR expires_at_ms > ?) "
                        + "AND (? IS NULL OR waiter_token = ?) "
                        + "AND (? = 'EXPIRED' OR waiter_token IS NULL OR lease_until_ms > ?) "
                        + "AND registration_instance_id = ? AND registration_id = ? "
                        + "AND tool_name = ? AND arguments_digest = ? AND expires_at_ms = ? "
                        + "AND COALESCE(decision_source, 'NONE') = ?",
                next.status().name(), next.waiterToken(), next.leaseUntilMillis(), next.version(), now, next.decisionSource().name(), session,
                expected.grant().token(), expected.version(), expected.status().name(), next.status().name(), now,
                expected.waiterToken(), expected.waiterToken(), next.status().name(), now,
                identity.instanceId(), identity.registrationId(), expected.grant().toolName(),
                expected.grant().argumentsDigest(), expected.grant().expiresAtEpochMillis(), expected.decisionSource().name()) == 1;
    }

    private boolean validTransition(State old, State next) {
        if (old.grant().decisionSource() != DecisionSource.NONE || next.grant().decisionSource() != DecisionSource.NONE) return false;
        if (old.status() == Status.PENDING && old.decisionSource() != DecisionSource.NONE) return false;
        if (old.status() == Status.PENDING && next.status() == Status.APPROVED) {
            if (next.decisionSource() != DecisionSource.HUMAN && next.decisionSource() != DecisionSource.AUTO_RELEASE) return false;
        } else if (next.decisionSource() != old.decisionSource()) return false;
        if (old.status() == Status.APPROVED && old.decisionSource() == DecisionSource.NONE) return false;
        if (old.status() == Status.PENDING) {
            if (next.status() == Status.PENDING) {
                return next.waiterToken() != null && (old.waiterToken() == null || old.waiterToken().equals(next.waiterToken()));
            }
            return (next.status() == Status.APPROVED || next.status() == Status.DENIED || next.status() == Status.EXPIRED)
                    && Objects.equals(old.waiterToken(), next.waiterToken())
                    && (next.status() == Status.EXPIRED || next.leaseUntilMillis() == old.leaseUntilMillis());
        }
        return old.status() == Status.APPROVED && (next.status() == Status.CONSUMED || next.status() == Status.EXPIRED)
                && Objects.equals(old.waiterToken(), next.waiterToken());
    }

    @Override public List<State> pending(String session) {
        return jdbc.query("SELECT * FROM agent_invocation_approvals WHERE session_id = ? AND ask_status = 'PENDING' "
                        + "AND expires_at_ms > ? ORDER BY updated_at_ms LIMIT 4096",
                (row, number) -> state(row), session, System.currentTimeMillis());
    }
    @Override public List<State> pending(String session, OwnerContext owner) {
        return tx.execute(status -> { requireWritableOwner(session, owner); return pending(session); });
    }
    @Override public void delete(String session) { jdbc.update("DELETE FROM agent_invocation_approvals WHERE session_id = ?", session); }

    @Override public Optional<AskGrant> approveWithStanding(String session, String token, String tool, OwnerContext owner) {
        return tx.execute(status -> {
            requireWritableOwner(session, owner);
            State current = load(session, token).orElse(null);
            if (current == null || current.status() != Status.PENDING || !current.live(System.currentTimeMillis())
                    || current.grant().registrationIdentity() == null || !current.grant().toolName().equals(tool)) return Optional.empty();
            Long issuedEpoch = jdbc.queryForObject("SELECT standing_epoch FROM agent_invocation_approvals"
                    + " WHERE session_id=? AND grant_token=?", Long.class, session, token);
            long epoch = ensureStandingSlot(session, tool);
            if (issuedEpoch == null || issuedEpoch.longValue() != epoch) return Optional.empty();
            State approved = current.next(Status.APPROVED, current.waiterToken(), current.leaseUntilMillis(), DecisionSource.HUMAN);
            if (!compareAndSetBound(session, current, approved)) return Optional.empty();
            RegistrationIdentity identity = current.grant().registrationIdentity();
            int changed = jdbc.update("UPDATE agent_invocation_standing SET registration_instance_id=?, registration_id=?"
                            + " WHERE session_id=? AND tool_name=? AND revocation_epoch=?",
                    identity.instanceId(), identity.registrationId(), session, tool, epoch);
            if (changed != 1) throw new IllegalStateException("STANDING_APPROVAL_FENCE_CHANGED");
            return Optional.of(current.grant().withDecisionSource(DecisionSource.HUMAN));
        });
    }

    @Override public boolean hasStanding(String session, String tool, RegistrationIdentity identity, OwnerContext owner) {
        if (identity == null) return false;
        return Boolean.TRUE.equals(tx.execute(status -> {
            requireWritableOwner(session, owner);
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_invocation_standing WHERE session_id=?"
                            + " AND tool_name=? AND registration_instance_id=? AND registration_id=?",
                    Integer.class, session, tool, identity.instanceId(), identity.registrationId());
            return count != null && count == 1;
        }));
    }

    @Override public boolean revokeStanding(String session, String tool, OwnerContext owner) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            requireWritableOwner(session, owner);
            long epoch = ensureStandingSlot(session, tool);
            if (epoch == Long.MAX_VALUE) throw new IllegalStateException("STANDING_APPROVAL_EPOCH_EXHAUSTED");
            int changed = jdbc.update("UPDATE agent_invocation_standing SET revocation_epoch=?, registration_instance_id=NULL,"
                            + " registration_id=NULL WHERE session_id=? AND tool_name=? AND revocation_epoch=?",
                    epoch + 1, session, tool, epoch);
            if (changed != 1) throw new IllegalStateException("STANDING_APPROVAL_FENCE_CHANGED");
            return true;
        }));
    }

    @Override public List<StandingGrant> standing(String session, OwnerContext owner) {
        return tx.execute(status -> {
            requireWritableOwner(session, owner);
            return jdbc.query("SELECT tool_name, registration_instance_id, registration_id FROM agent_invocation_standing"
                            + " WHERE session_id=? AND (registration_instance_id IS NOT NULL OR registration_id IS NOT NULL)",
                    (row, number) -> new StandingGrant(row.getString(1), readIdentity(row.getString(2), row.getString(3))), session);
        });
    }

    private long ensureStandingSlot(String session, String tool) {
        if (tool == null || tool.isBlank() || tool.length() > 256) throw new IllegalArgumentException("Invalid approval tool");
        List<Long> values = jdbc.query("SELECT revocation_epoch FROM agent_invocation_standing"
                + " WHERE session_id=? AND tool_name=? FOR UPDATE", (row, index) -> row.getLong(1), session, tool);
        if (values.size() > 1) throw new IllegalStateException("Ambiguous standing approval slot");
        if (values.isEmpty()) {
            jdbc.update("INSERT INTO agent_invocation_standing(session_id,tool_name,revocation_epoch) VALUES(?,?,0)", session, tool);
            return 0;
        }
        return values.get(0);
    }

    /** Verify the persisted conversation owner, then take the same gate as subject erasure. */
    private void requireWritableOwner(String session, OwnerContext owner) {
        if (session == null || session.isBlank() || owner == null || owner.userId() == null || owner.userId() <= 0
                || owner.tenantId() == null || owner.tenantId().isBlank()) {
            throw new IllegalArgumentException("OWNER_BOUND_APPROVAL_REQUIRED");
        }
        if (!isConversationOwner(session, owner, false)) throw new IllegalStateException("APPROVAL_OWNER_MISMATCH");
        lockOwnerGate(owner);
        if (!isConversationOwner(session, owner, true)) throw new IllegalStateException("APPROVAL_OWNER_MISMATCH");
    }

    /** Shared lock order for all session authorization writers. */
    public <T> T withWritableSession(String session, OwnerContext owner, Supplier<T> action) {
        return tx.execute(status -> {
            requireWritableOwner(session, owner);
            return action.get();
        });
    }

    private void lockOwnerGate(OwnerContext owner) {
        SubjectErasureGate.State gate = SubjectErasureGate.lock(jdbc, owner.tenantId(), owner.userId());
        if (!"ACTIVE".equals(gate.status()))
            throw new IllegalStateException("APPROVAL_OWNER_ERASED");
        if (!gate.enabled()) throw new IllegalStateException("APPROVAL_OWNER_DISABLED");
    }

    private boolean isConversationOwner(String session, OwnerContext owner, boolean lock) {
        List<Boolean> matches = jdbc.query("SELECT c.user_id, u.tenant_id, c.deleted FROM chat_conversations c"
                        + " JOIN users u ON u.id=c.user_id WHERE c.id=?" + (lock ? " FOR UPDATE" : ""),
                (row, index) -> {
                    long userId = row.getLong(1);
                    boolean missingUser = row.wasNull();
                    String tenant = row.getString(2);
                    boolean deleted = row.getBoolean(3);
                    boolean missingDeletionState = row.wasNull();
                    return !missingUser && userId == owner.userId() && Objects.equals(tenant, owner.tenantId())
                            && !missingDeletionState && !deleted;
                }, session);
        return matches.size() == 1 && matches.get(0);
    }

    /** Caller must wrap this and conversation soft deletion in one transaction, in this order. */
    public boolean eraseSession(String session, OwnerContext owner) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("SESSION_ERASURE_REQUIRES_CALLER_TRANSACTION");
        }
        if (session == null || session.isBlank() || owner == null || owner.userId() == null || owner.userId() <= 0
                || owner.tenantId() == null || owner.tenantId().isBlank()) return false;
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!isConversationOwner(session, owner, false)) return false;
            lockOwnerGate(owner);
            if (!isConversationOwner(session, owner, true)) return false;
            jdbc.update("DELETE FROM agent_invocation_approvals WHERE session_id=?", session);
            jdbc.update("DELETE FROM agent_invocation_standing WHERE session_id=?", session);
            jdbc.update("DELETE FROM agent_session_permissions WHERE session_id=?", session);
            return true;
        }));
    }


    @Scheduled(fixedDelayString = "${agent.permissions.approval-retention-interval-ms:3600000}")
    public void purgeExpired() {
        // Bounded deletion, portable on both H2/MySQL. Expired rows carry no reusable authority.
        List<String> tokens = jdbc.queryForList("SELECT grant_token FROM agent_invocation_approvals WHERE expires_at_ms < ? LIMIT 1000",
                String.class, System.currentTimeMillis() - Duration.ofDays(1).toMillis());
        for (String token : tokens) jdbc.update("DELETE FROM agent_invocation_approvals WHERE grant_token = ?", token);
    }
    private State state(ResultSet row) throws SQLException {
        String instance = row.getString("registration_instance_id"), registration = row.getString("registration_id");
        RegistrationIdentity identity = readIdentity(instance, registration);
        String source = row.getString("decision_source");
        DecisionSource decision;
        try { decision = source == null ? DecisionSource.NONE : DecisionSource.valueOf(source); }
        catch (IllegalArgumentException invalid) { throw new SQLException("Invalid approval decision source", invalid); }
        return new State(new AskGrant(row.getString("grant_token"), row.getString("tool_name"),
                row.getString("arguments_digest"), row.getLong("expires_at_ms"), identity), Status.valueOf(row.getString("ask_status")),
                row.getString("waiter_token"), row.getLong("lease_until_ms"), row.getLong("row_version"), decision);
    }

    private static RegistrationIdentity readIdentity(String instance, String registration) throws SQLException {
        if (instance == null && registration == null) return null;
        if (instance == null || registration == null) throw new SQLException("Incomplete approval registration identity");
        try { return new RegistrationIdentity(instance, registration); }
        catch (IllegalArgumentException invalid) { throw new SQLException("Invalid approval registration identity", invalid); }
    }
}
