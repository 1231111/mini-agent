package com.miniagent.application;

import com.miniagent.migration.V44__DurableGoalContinuation;
import com.miniagent.migration.V57__GoalDispatchAdmissions;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class GoalQueueLeaseTest {
    private GoalQueue queue;
    private JdbcTemplate jdbc;
    @BeforeEach void database() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:goal-lease-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            var context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V44__DurableGoalContinuation().migrate(context);
            new V57__GoalDispatchAdmissions().migrate(context);
        }
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE tenants(id BIGINT PRIMARY KEY, enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE memory_subject_erasure(tenant_id VARCHAR(64),user_id BIGINT,subject_hash VARCHAR(64),"
                + "status VARCHAR(24),updated_at TIMESTAMP(6),next_attempt_at TIMESTAMP(6),attempts INT,PRIMARY KEY(tenant_id,user_id))");
        jdbc.update("INSERT INTO tenants VALUES(1,TRUE)");
        jdbc.update("INSERT INTO users VALUES(1,1,TRUE)");
        queue = new GoalQueue(jdbc);
        queue.register(new GoalQueue.Goal("g", 1, "1", "s", 1, "e", "r", "Read sources", "workspace",
                GoalQueue.State.QUEUED, "UNFINISHED", 1000, 100_000, 0, 0, "hash", null, 0, 0), 1000);
    }
    @Test void expiredWorkerCannotFinishEvenBeforeReplacementClaims() {
        var claim = queue.claim(queue.get("g").orElseThrow(), 1000, 5000, 4).orElseThrow();
        assertThat(queue.finish(claim, GoalQueue.State.COMPLETED, "done", "new", 0, 0, 6000)).isFalse();
        assertThat(queue.get("g").orElseThrow().state()).isEqualTo(GoalQueue.State.CLAIMED);
        var replacement = queue.claim(queue.get("g").orElseThrow(), 6000, 5000, 4).orElseThrow();
        assertThat(queue.finish(claim, GoalQueue.State.COMPLETED, "late", "new", 0, 0, 6001)).isFalse();
        assertThat(queue.finish(replacement, GoalQueue.State.COMPLETED, "done", "new", 0, 0, 6001)).isTrue();
    }
    @Test void cancellationRevokesWorkerAndDuplicateRegistrationDoesNotReplenishBudget() {
        var claim = queue.claim(queue.get("g").orElseThrow(), 1000, 5000, 4).orElseThrow();
        queue.register(claim, 1200);
        assertThat(queue.get("g").orElseThrow().attempts()).isOne();
        queue.cancel(1, "s", 1300);
        assertThat(queue.renew(claim, 1301, 5000)).isFalse();
        assertThat(queue.finish(claim, GoalQueue.State.COMPLETED, "done", "new", 0, 0, 1301)).isFalse();
    }
    @Test void claimantCannotAdoptReplacementTokenDuringPostUpdateReload() {
        var expected = queue.get("g").orElseThrow();
        GoalQueue pausedWorker = new GoalQueue(jdbc) {
            @Override public java.util.Optional<Goal> get(String id) {
                // Another instance won after this worker's UPDATE but before its reload.
                jdbc.update("UPDATE agent_pending_goals SET lease_token='replacement',row_version=row_version+1 WHERE goal_id=?", id);
                return super.get(id);
            }
        };
        assertThat(pausedWorker.claim(expected, 1000, 5000, 4)).isEmpty();
        assertThat(queue.get("g").orElseThrow().leaseToken()).isEqualTo("replacement");
    }
}
