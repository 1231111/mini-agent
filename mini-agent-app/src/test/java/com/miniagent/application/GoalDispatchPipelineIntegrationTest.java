package com.miniagent.application;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.GoalContinuationContext;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.execution.*;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.*;
import com.miniagent.agent.tool.*;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.config.service.DbActionJournal;
import com.miniagent.migration.*;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** H2-backed queue and receipts through the real guarded tool dispatch path. */
class GoalDispatchPipelineIntegrationTest {
    @TempDir Path root;
    private static final String SESSION = "goal-pipeline-session";
    private JdbcTemplate jdbc;
    private GoalQueue queue;
    private GoalQueue.Goal goal;
    private ToolPipeline pipeline;
    private ToolExecutionGuards guards;
    private AtomicInteger calls;
    private GoalContinuationContext.Scope continuation;

    @BeforeEach void setUp() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:goal-pipeline-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V28__DurableActionClaims().migrate(context);
            new V31__ActionReceiptSessionScopeHash().migrate(context);
            new V44__DurableGoalContinuation().migrate(context);
            new V51__ActionReceiptEventHistory().migrate(context);
            new V52__ActionEffectObservationEvidence().migrate(context);
            new V57__GoalDispatchAdmissions().migrate(context);
            new V58__FileTargetClaims().migrate(context);
        }
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE tenants(id BIGINT PRIMARY KEY, enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE memory_subject_erasure(tenant_id VARCHAR(64),user_id BIGINT,subject_hash VARCHAR(64),"
                + "status VARCHAR(24),updated_at TIMESTAMP(6),next_attempt_at TIMESTAMP(6),attempts INT,PRIMARY KEY(tenant_id,user_id))");
        jdbc.update("INSERT INTO tenants VALUES(1,TRUE)");
        jdbc.update("INSERT INTO users VALUES(1,1,TRUE)");
        queue = new GoalQueue(jdbc);
        long now = System.currentTimeMillis();
        var initial = new GoalQueue.Goal(UUID.randomUUID().toString(), 1, "1", SESSION, 1, "execution", "round",
                "Inspect", root.toString(), GoalQueue.State.QUEUED, "retry", now - 1,
                now + TimeUnit.MINUTES.toMillis(2), 0, 0, "", null, 0, 0);
        queue.register(initial, now);
        goal = queue.claim(queue.get(initial.id()).orElseThrow(), now, TimeUnit.MINUTES.toMillis(1), 4).orElseThrow();
        OwnerContext.setCurrentUser(1L); OwnerContext.setCurrentTenant("1");
        AgentLoop.setCurrentSession(SESSION);
        PermissionContext.force(SESSION, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        WorkspaceContext.setRootOverride(root); WorkspaceContext.setSessionOverride(SESSION);
        var identity = new ActionJournal.GoalClaim(goal.id(), goal.leaseToken(), SESSION, 1, "1", 1, "execution", "round");
        continuation = GoalContinuationContext.bind(new GoalContinuationContext.Continuation(
                "execution", 1, "round", "retry", true, root.toString(), null, null, identity));
        var registry = new ToolRegistry();
        calls = new AtomicInteger();
        var profile = new ToolExecutionProfile(5, 1, 1, ToolConcurrencyScope.GLOBAL, "", "",
                ToolTimeoutRecovery.ABORT, "", 0);
        registry.register(Tool.builder().name("read_file").description("controlled fixture")
                .parameters(Map.of()).sideEffect(ToolSideEffect.EXTERNAL_WRITE).idempotent(false)
                .executionProfile(profile).handler(arguments -> { calls.incrementAndGet(); return "done"; }).build());
        var permissions = new SessionPermissionStore();
        permissions.setMode(SESSION, PermissionMode.ACCEPT_EDITS);
        permissions.setConfirmPolicy(SESSION, ConfirmPolicy.AUTO);
        var controls = new ExecutionControl(60_000L, 100, 100_000L); controls.start(SESSION);
        guards = new ToolExecutionGuards(registry, new AgentToolsProperties());
        var journal = new DbActionJournal(source, new DataSourceTransactionManager(source), new AgentDataPaths(root.toString()));
        journal.initialize();
        pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), permissions, journal, guards,
                registry, new ExecPolicyService("allow", "", permissions));
    }

    @AfterEach void tearDown() {
        if (continuation != null) continuation.close();
        PermissionContext.clear(); AgentLoop.clearCurrentSession(); WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant();
    }

    @Test void resourceBusyLeavesPairedNoDispatchEvidenceAndAllowsSameNonIdempotentRetry() {
        Semaphore global = (Semaphore) ReflectionTestUtils.getField(guards, "globalConcurrency");
        int permits = global.drainPermits();
        assertThat(permits).isPositive();
        ToolRequest request = ToolRequest.of(RunScope.capture().withSession(SESSION), "read_file", "{}", 1, "run");
        try {
            var busy = pipeline.invoke(request);
            assertThat(busy.result().errorCode()).isEqualTo(ToolErrorCode.RESOURCE_BUSY);
            assertThat(calls.get()).isZero();
            assertThat(jdbc.queryForObject("SELECT admission_state FROM agent_goal_dispatch_admission", String.class))
                    .isEqualTo("CLOSED");
        } finally { global.release(permits); }
        var retried = pipeline.invoke(request);
        assertThat(calls.get()).isOne();
        // The fixture reports an unverified external effect; no target fence or
        // authoritative readback exists, so it cannot be reported as success.
        assertThat(retried.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_goal_dispatch_admission", Integer.class)).isEqualTo(2);
    }
}
