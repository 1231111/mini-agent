package com.miniagent.config.service;

import com.miniagent.agent.permission.AskGrant;
import com.miniagent.agent.permission.SharedAskPersistence;
import com.miniagent.agent.tool.RegistrationIdentity;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.migration.V50__SharedInvocationApprovals;
import com.miniagent.migration.V54__SharedApprovalRegistrationIdentity;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DbSharedAskIdentityTest {
    private JdbcTemplate jdbc;
    private DbSharedAskPersistence approvals;
    private final OwnerContext owner = new OwnerContext(7L, "3");
    private final RegistrationIdentity identity = identity();

    @BeforeEach void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:approval-identity-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE tenants(id BIGINT PRIMARY KEY, enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE chat_conversations(id VARCHAR(100) PRIMARY KEY, user_id BIGINT NOT NULL, deleted BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE memory_subject_erasure(tenant_id VARCHAR(64), user_id BIGINT, subject_hash VARCHAR(64),"
                + "status VARCHAR(24), updated_at TIMESTAMP(6), next_attempt_at TIMESTAMP(6), attempts INT, PRIMARY KEY(tenant_id,user_id))");
        jdbc.update("INSERT INTO tenants VALUES(3,TRUE)");
        jdbc.update("INSERT INTO users VALUES(7,3,TRUE)");
        jdbc.update("INSERT INTO chat_conversations VALUES('s',7,FALSE)");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V50__SharedInvocationApprovals().migrate(context);
            new V54__SharedApprovalRegistrationIdentity().migrate(context);
        }
        approvals = new DbSharedAskPersistence(jdbc);
    }

    @Test void ownerBoundHumanDecisionAtomicallyCreatesStandingForExactRegistration() {
        var pending = attach(newGrant());
        assertThat(approvals.approveWithStanding("s", pending.grant().token(), "file_write", owner))
                .contains(pending.grant().withDecisionSource(SharedAskPersistence.DecisionSource.HUMAN));
        var approved = approvals.load("s", pending.grant().token(), owner).orElseThrow();
        assertThat(approved.decisionSource()).isEqualTo(SharedAskPersistence.DecisionSource.HUMAN);
        assertThat(approvals.hasStanding("s", "file_write", identity, owner)).isTrue();
        assertThat(approvals.hasStanding("s", "file_write", identity(), owner)).isFalse();
        assertThat(approvals.approveWithStanding("s", pending.grant().token(), "file_write", owner)).isEmpty();
    }

    @Test void revocationFencesAlreadyPendingStandingDecision() {
        var pending = attach(newGrant());
        assertThat(approvals.revokeStanding("s", "file_write", owner)).isTrue();
        assertThat(approvals.approveWithStanding("s", pending.grant().token(), "file_write", owner)).isEmpty();
        assertThat(approvals.load("s", pending.grant().token(), owner).orElseThrow().status())
                .isEqualTo(SharedAskPersistence.Status.PENDING);
        assertThat(approvals.hasStanding("s", "file_write", identity, owner)).isFalse();
    }

    @Test void historicalAndWrongOwnerCannotDecideOrRecreate() {
        jdbc.update("INSERT INTO agent_invocation_approvals(grant_token,session_id,tool_name,arguments_digest,expires_at_ms,"
                        + "ask_status,waiter_token,lease_until_ms,row_version,updated_at_ms) VALUES(?,?,?,?,?,'PENDING',?,?,0,?)",
                "legacy", "s", "file_write", "digest", System.currentTimeMillis() + 30000,
                "waiter", System.currentTimeMillis() + 30000, System.currentTimeMillis());
        var legacy = approvals.load("s", "legacy", owner).orElseThrow();
        assertThat(legacy.grant().registrationIdentity()).isNull();
        assertThat(approvals.compareAndSet("s", legacy,
                legacy.next(SharedAskPersistence.Status.APPROVED, "waiter", legacy.leaseUntilMillis(),
                        SharedAskPersistence.DecisionSource.HUMAN), owner)).isFalse();
        assertThatThrownBy(() -> approvals.insert("s", newGrant(), new OwnerContext(8L, "3")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("OWNER_MISMATCH");
        jdbc.update("UPDATE memory_subject_erasure SET status='PENDING_REMOTE' WHERE tenant_id='3' AND user_id=7");
        assertThatThrownBy(() -> approvals.insert("s", newGrant(), owner))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("OWNER_ERASED");
    }

    private SharedAskPersistence.State newGrant() {
        return new SharedAskPersistence.State(new AskGrant(UUID.randomUUID().toString(), "file_write", "digest",
                System.currentTimeMillis() + 30000, identity), SharedAskPersistence.Status.PENDING, null, 0, 0);
    }
    private SharedAskPersistence.State attach(SharedAskPersistence.State initial) {
        assertThat(approvals.insert("s", initial, owner)).isTrue();
        var attached = initial.next(SharedAskPersistence.Status.PENDING, "waiter", System.currentTimeMillis() + 10000);
        assertThat(approvals.compareAndSet("s", initial, attached, owner)).isTrue();
        return attached;
    }
    private static RegistrationIdentity identity() {
        return new RegistrationIdentity(UUID.randomUUID().toString(), UUID.randomUUID().toString());
    }
}
