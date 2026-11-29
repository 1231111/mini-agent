package com.miniagent.config.service;

import com.miniagent.agent.permission.*;
import com.miniagent.migration.V50__SharedInvocationApprovals;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SharedApprovalBusinessClosureTest {
    private JdbcTemplate jdbc;
    private DbSharedAskPersistence persistence;
    private SessionPermissionStore executionNode;
    private SessionPermissionStore approvalNode;

    @BeforeEach void start() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:shared-approval-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V50__SharedInvocationApprovals().migrate(context);
        }
        jdbc = new JdbcTemplate(source); persistence = new DbSharedAskPersistence(jdbc);
        executionNode = new SessionPermissionStore(null, persistence);
        approvalNode = new SessionPermissionStore(null, new DbSharedAskPersistence(jdbc));
    }

    @Test void approvalOnAnotherNodeResumesOnlyOriginalExactInvocationOnce() throws Exception {
        var grant = executionNode.issueAskGrant("session", "exec_command", "{\"cmd\":\"status\"}", 30_000);
        assertThat(executionNode.attachAskResume("session", grant.token())).isTrue();
        assertThat(approvalNode.attachAskResume("session", grant.token())).isFalse();
        assertThat(approvalNode.hasAttachedAskResume("session", grant.token())).isTrue();
        assertThat(approvalNode.grantAskTokenForResume("other-session", grant.token(), "exec_command")).isEmpty();
        assertThat(approvalNode.grantAskTokenForResume("session", grant.token(), "http_post")).isEmpty();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> executionNode.awaitAskApproval("session", grant.token(), 3000));
            assertThat(approvalNode.grantAskTokenForResume("session", grant.token(), "exec_command")).contains(grant);
            assertThat(waiting.get(4, TimeUnit.SECONDS)).contains(grant);
        }
        assertThat(persistence.load("session", grant.token()).orElseThrow().status()).isEqualTo(SharedAskPersistence.Status.CONSUMED);
        assertThat(approvalNode.grantAskTokenForResume("session", grant.token(), "exec_command")).isEmpty();
        assertThat(executionNode.awaitAskApproval("session", grant.token(), 100)).isEmpty();
        assertThat(executionNode.isAskGranted("session", "exec_command", "{\"cmd\":\"status\"}")).isFalse();
    }

    @Test void denialOnAnotherNodeUnblocksOriginalWaiterAndCannotBeApprovedLater() throws Exception {
        var grant = executionNode.issueAskGrant("session", "http_post", "{}", 30_000);
        assertThat(executionNode.attachAskResume("session", grant.token())).isTrue();
        assertThat(approvalNode.denyAskToken("session", grant.token(), "http_post")).isTrue();
        assertThat(executionNode.awaitAskApproval("session", grant.token(), 1000)).isEmpty();
        assertThat(approvalNode.grantAskTokenForResume("session", grant.token(), "http_post")).isEmpty();
    }

    @Test void restartOrLostHeartbeatCannotAdoptOrApproveDeadExecution() throws Exception {
        var grant = executionNode.issueAskGrant("session", "exec_command", "{}", 30_000);
        assertThat(executionNode.attachAskResume("session", grant.token())).isTrue();
        var restarted = new SessionPermissionStore(null, persistence);
        assertThat(restarted.awaitAskApproval("session", grant.token(), 50)).isEmpty();
        jdbc.update("UPDATE agent_invocation_approvals SET lease_until_ms=? WHERE grant_token=?", System.currentTimeMillis() - 1, grant.token());
        assertThat(approvalNode.grantAskTokenForResume("session", grant.token(), "exec_command")).isEmpty();
        assertThat(restarted.attachAskResume("session", grant.token())).isFalse();
        assertThat(executionNode.awaitAskApproval("session", grant.token(), 100)).isEmpty();
        assertThat(persistence.load("session", grant.token()).orElseThrow().status()).isEqualTo(SharedAskPersistence.Status.EXPIRED);
    }

    @Test void timeoutAndCancellationInvalidatePendingTokenAcrossNodes() throws Exception {
        var grant = executionNode.issueAskGrant("session", "http_post", "{}", 30_000);
        assertThat(executionNode.attachAskResume("session", grant.token())).isTrue();
        assertThat(executionNode.awaitAskApproval("session", grant.token(), 1)).isEmpty();
        assertThat(approvalNode.grantAskTokenForResume("session", grant.token(), "http_post")).isEmpty();
        var cancelled = executionNode.issueAskGrant("session", "exec_command", "{}", 30_000);
        assertThat(executionNode.attachAskResume("session", cancelled.token())).isTrue();
        assertThat(executionNode.awaitAskApproval("session", cancelled.token(), 1000, () -> true)).isEmpty();
        assertThat(approvalNode.grantAskTokenForResume("session", cancelled.token(), "exec_command")).isEmpty();
    }

    @Test void autoModeAndAlwaysAllowCannotReleaseMandatoryHumanTools() throws Exception {
        var dangerous = executionNode.issueAskGrant("session", "exec_command", "{}", 30_000);
        var safe = executionNode.issueAskGrant("session", "file_write", "{}", 30_000);
        assertThat(executionNode.attachAskResume("session", dangerous.token())).isTrue();
        assertThat(executionNode.attachAskResume("session", safe.token())).isTrue();
        assertThat(approvalNode.releasePendingAsks("session")).isOne();
        assertThat(executionNode.awaitAskApproval("session", safe.token(), 1000)).contains(safe);
        assertThat(persistence.load("session", dangerous.token()).orElseThrow().status()).isEqualTo(SharedAskPersistence.Status.PENDING);
        assertThatThrownBy(() -> approvalNode.alwaysAllow("session", "exec_command")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> approvalNode.alwaysAllow("session", "mcp__external__write")).isInstanceOf(IllegalArgumentException.class);
        approvalNode.clear("session");
        assertThat(executionNode.awaitAskApproval("session", dangerous.token(), 100)).isEmpty();
    }
}
