package com.miniagent.config.service;

import com.miniagent.agent.permission.AskGrant;
import com.miniagent.agent.permission.SharedAskPersistence;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Database CAS transports decisions across nodes, but grants no execution takeover rights. */
@Service
public class DbSharedAskPersistence implements SharedAskPersistence {
    private final JdbcTemplate jdbc;
    public DbSharedAskPersistence(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override public boolean insert(String session, State initial) {
        if (session == null || session.isBlank() || session.length() > 128 || initial.version() != 0
                || initial.status() != Status.PENDING || initial.waiterToken() != null
                || initial.leaseUntilMillis() != 0 || initial.grant().toolName().length() > 256) {
            throw new IllegalArgumentException("Invalid initial approval");
        }
        try {
            return jdbc.update("INSERT INTO agent_invocation_approvals "
                            + "(grant_token, session_id, tool_name, arguments_digest, expires_at_ms, ask_status, waiter_token, lease_until_ms, row_version, updated_at_ms) "
                            + "VALUES (?, ?, ?, ?, ?, ?, NULL, 0, 0, ?)",
                    initial.grant().token(), session, initial.grant().toolName(), initial.grant().argumentsDigest(),
                    initial.grant().expiresAtEpochMillis(), initial.status().name(), System.currentTimeMillis()) == 1;
        } catch (DuplicateKeyException collision) { return false; }
    }

    @Override public Optional<State> load(String session, String token) {
        return jdbc.query("SELECT * FROM agent_invocation_approvals WHERE session_id = ? AND grant_token = ?",
                (row, number) -> state(row), session, token).stream().findFirst();
    }

    @Override public boolean compareAndSet(String session, State expected, State next) {
        long now = System.currentTimeMillis();
        if (!Objects.equals(expected.grant(), next.grant()) || next.version() != expected.version() + 1
                || !validTransition(expected, next)) throw new IllegalArgumentException("Invalid approval transition");
        if ((next.status() == Status.APPROVED || next.status() == Status.CONSUMED) && !expected.live(now)) return false;
        if (next.status() == Status.PENDING && (next.leaseUntilMillis() <= now
                || next.leaseUntilMillis() > next.grant().expiresAtEpochMillis())) return false;
        // Every mutation checks the exact version and ownership conditions as part of the write.
        // Stale reads and a late lease heartbeat cannot authorize an expired invocation.
        return jdbc.update("UPDATE agent_invocation_approvals SET ask_status = ?, waiter_token = ?, lease_until_ms = ?, "
                        + "row_version = ?, updated_at_ms = ? WHERE session_id = ? AND grant_token = ? AND row_version = ? "
                        + "AND ask_status = ? AND (? = 'EXPIRED' OR expires_at_ms > ?) "
                        + "AND (? IS NULL OR waiter_token = ?) "
                        + "AND (? = 'EXPIRED' OR waiter_token IS NULL OR lease_until_ms > ?)",
                next.status().name(), next.waiterToken(), next.leaseUntilMillis(), next.version(), now, session,
                expected.grant().token(), expected.version(), expected.status().name(), next.status().name(), now,
                expected.waiterToken(), expected.waiterToken(), next.status().name(), now) == 1;
    }

    private boolean validTransition(State old, State next) {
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
    @Override public void delete(String session) { jdbc.update("DELETE FROM agent_invocation_approvals WHERE session_id = ?", session); }

    @Scheduled(fixedDelayString = "${agent.permissions.approval-retention-interval-ms:3600000}")
    public void purgeExpired() {
        // Bounded deletion, portable on both H2/MySQL. Expired rows carry no reusable authority.
        List<String> tokens = jdbc.queryForList("SELECT grant_token FROM agent_invocation_approvals WHERE expires_at_ms < ? LIMIT 1000",
                String.class, System.currentTimeMillis() - Duration.ofDays(1).toMillis());
        for (String token : tokens) jdbc.update("DELETE FROM agent_invocation_approvals WHERE grant_token = ?", token);
    }
    private State state(ResultSet row) throws SQLException {
        return new State(new AskGrant(row.getString("grant_token"), row.getString("tool_name"),
                row.getString("arguments_digest"), row.getLong("expires_at_ms")), Status.valueOf(row.getString("ask_status")),
                row.getString("waiter_token"), row.getLong("lease_until_ms"), row.getLong("row_version"));
    }
}
