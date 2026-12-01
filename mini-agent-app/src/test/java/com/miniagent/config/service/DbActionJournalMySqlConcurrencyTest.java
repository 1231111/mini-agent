package com.miniagent.config.service;

import com.miniagent.agent.execution.ActionExecutionStatus;
import com.miniagent.agent.execution.ActionEffectEvidence;
import com.miniagent.agent.execution.ActionJournal;
import com.miniagent.agent.execution.ActionJournalEntry;
import com.miniagent.agent.execution.ActionJournalEvent;
import com.miniagent.agent.execution.ActionJournalKey;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.application.GoalQueue;
import com.miniagent.migration.V53__DurableOutboxSchemaAudit;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Opt-in MySQL 8.4 integration coverage for the durable effect ledger.
 *
 * <p>This test only runs inside the isolated CI MySQL service. It creates a fresh,
 * randomly named schema and drops only that schema after successful ownership has
 * been established. It never reads the application's DB_URL or shared schema URL.</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DbActionJournalMySqlConcurrencyTest {
    private static final String OPT_IN = "MINIAGENT_SCHEMA_TEST";
    private static final String ADMIN_URL = "SCHEMA_DB_ADMIN_URL";
    private static final String ADMIN_USERNAME = "SCHEMA_DB_ADMIN_USERNAME";
    private static final String ADMIN_PASSWORD = "SCHEMA_DB_ADMIN_PASSWORD";
    private static final Pattern LOOPBACK_ADMIN_URL = Pattern.compile(
            "(?i)^jdbc:mysql://(localhost|127\\.0\\.0\\.1)(?::([0-9]{1,5}))?/?(?:\\?([^#]*))?$");
    private static final Pattern SCHEMA_NAME = Pattern.compile("miniagent_it_action_journal_[0-9a-f]{32}");

    @TempDir
    Path tempRoot;

    private String schemaName;
    private boolean ownsSchema;
    private boolean schemaReady;
    private DataSource adminDataSource;
    private DataSource firstDataSource;
    private DataSource secondDataSource;
    private DbActionJournal first;
    private DbActionJournal second;

    @BeforeEach
    void createIsolatedSchemaAndMigrateWhenExplicitlyEnabled() throws Exception {
        // This suite is opt-in and accepts only a loopback MySQL admin endpoint.
        // CI supplies an ephemeral service; local runs must explicitly point at
        // a dedicated disposable test container, never the application's DB_URL.
        Assumptions.assumeTrue("true".equalsIgnoreCase(env(OPT_IN)),
                "MySQL integration requires explicit MINIAGENT_SCHEMA_TEST=true opt-in");

        String adminUrl = requiredEnv(ADMIN_URL);
        String adminUsername = requiredEnv(ADMIN_USERNAME);
        String adminPassword = requiredEnv(ADMIN_PASSWORD);

        if (schemaReady) return;
        if (ownsSchema) throw new IllegalStateException("Previous test-owned schema cleanup has not completed");

        AdminEndpoint endpoint = parseAdminEndpoint(adminUrl);
        adminDataSource = dataSource(adminUrl, adminUsername, adminPassword);
        schemaName = "miniagent_it_action_journal_" + UUID.randomUUID().toString().replace("-", "");
        if (!SCHEMA_NAME.matcher(schemaName).matches()) {
            throw new IllegalStateException("Generated isolated schema name failed validation");
        }

        // No IF NOT EXISTS: a collision or preexisting object must fail before this
        // test considers itself the owner and therefore before cleanup can drop it.
        try (Connection connection = adminDataSource.getConnection(); Statement statement = connection.createStatement()) {
            assertMySql84(connection);
            statement.execute("CREATE DATABASE `" + schemaName
                    + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
            ownsSchema = true;
        }

        try {
            String targetUrl = endpoint.urlFor(schemaName);
            firstDataSource = dataSource(targetUrl, adminUsername, adminPassword);
            secondDataSource = dataSource(targetUrl, adminUsername, adminPassword);

            Flyway flyway = configureFlyway(firstDataSource);
            flyway.migrate();
            assertAllMigrationsApplied(flyway);
            assertEventTableExists(firstDataSource);
            assertOutboxDateTimeDefaults(firstDataSource);

            DbActionJournal initializedFirst = newJournal(firstDataSource, tempRoot.resolve("journal-first"));
            DbActionJournal initializedSecond = newJournal(secondDataSource, tempRoot.resolve("journal-second"));
            initializedFirst.initialize();
            initializedSecond.initialize();
            first = initializedFirst;
            second = initializedSecond;
            schemaReady = true;
        } catch (Throwable failure) {
            try {
                dropOwnedSchema();
            } catch (Throwable cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @AfterAll
    void dropOnlyOwnedSchema() throws SQLException {
        dropOwnedSchema();
    }

    @Test
    void outboxAuditRejectsWrongPrecisionAndRepairsDefaultOnMySql() throws Exception {
        try (Connection connection = firstDataSource.getConnection(); Statement statement = connection.createStatement()) {
            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            V53__DurableOutboxSchemaAudit audit = new V53__DurableOutboxSchemaAudit();
            try {
                statement.execute("ALTER TABLE agent_procedure_definition_outbox MODIFY COLUMN next_attempt_at"
                        + " DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)");
                assertThatThrownBy(() -> audit.migrate(context))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("V53_DATETIME_PRECISION_MISMATCH: "
                                + "agent_procedure_definition_outbox.next_attempt_at");
            } finally {
                statement.execute("ALTER TABLE agent_procedure_definition_outbox MODIFY COLUMN next_attempt_at"
                        + " DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
            }
            statement.execute("ALTER TABLE agent_procedure_definition_outbox ALTER COLUMN next_attempt_at"
                    + " SET DEFAULT '2000-01-01 00:00:00'");
            audit.migrate(context);
            try (var rows = statement.executeQuery("SELECT column_default FROM information_schema.columns"
                    + " WHERE table_schema=DATABASE() AND table_name='agent_procedure_definition_outbox'"
                    + " AND column_name='next_attempt_at'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualToIgnoringCase("now(6)");
            }
            // A second audit must accept the server-normalized expression.
            audit.migrate(context);
        }
    }

    @Test
    void outboxAuditDoesNotAcceptUniqueIndexWithTrailingExpression() throws Exception {
        try (Connection connection = firstDataSource.getConnection(); Statement statement = connection.createStatement()) {
            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            statement.execute("DROP INDEX ux_apdo_version ON agent_procedure_definition_outbox");
            boolean expressionIndexCreated = false;
            try {
                statement.execute("CREATE UNIQUE INDEX ux_apdo_version ON agent_procedure_definition_outbox"
                        + " (tenant_id, procedure_id, procedure_version, ((procedure_version + 1)))");
                expressionIndexCreated = true;
                try (var rows = statement.executeQuery("SELECT expression FROM information_schema.statistics"
                        + " WHERE table_schema=DATABASE() AND table_name='agent_procedure_definition_outbox'"
                        + " AND index_name='ux_apdo_version' AND seq_in_index=4")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isNotBlank();
                }
                assertThatThrownBy(() -> new V53__DurableOutboxSchemaAudit().migrate(context))
                        .isInstanceOfAny(SQLException.class, IllegalStateException.class)
                        .hasMessageContaining("V53_");
            } finally {
                if (expressionIndexCreated) statement.execute("DROP INDEX ux_apdo_version ON agent_procedure_definition_outbox");
                statement.execute("CREATE UNIQUE INDEX ux_apdo_version ON agent_procedure_definition_outbox"
                        + " (tenant_id, procedure_id, procedure_version)");
            }
        }
    }

    @Test
    void cancellationWinsBeforeAtomicGoalAdmissionWithoutLeavingReceipts() throws Exception {
        GoalQueue queue = new GoalQueue(new JdbcTemplate(firstDataSource));
        GoalQueue.Goal goal = newClaim(queue);
        ActionJournal.GoalClaim identity = goalIdentity(goal);
        ActionJournalKey operation = key("goal-cancel-operation"), effect = key("goal-cancel-effect");
        try (Connection blocker = firstDataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            long blockerId = connectionId(blocker);
            statement.executeQuery("SELECT goal_id FROM agent_pending_goals WHERE goal_id='" + goal.id() + "' FOR UPDATE").close();
            try (ExecutorService workers = Executors.newSingleThreadExecutor()) {
                Future<ActionJournal.GoalAdmission> waiting = workers.submit(() -> second.claimForGoal(identity,
                        operation, "write_file", digest("goal-op"), false, effect, digest("goal-effect")));
                awaitBlockedTransaction(blockerId);
                statement.executeUpdate("UPDATE agent_pending_goals SET goal_state='CANCELLED',lease_token=NULL"
                        + " WHERE goal_id='" + goal.id() + "'");
                blocker.commit();
                assertThatThrownBy(() -> waiting.get(20, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(ActionJournal.GoalClaimRevokedException.class).hasRootCauseMessage("GOAL_CLAIM_REVOKED");
            }
        }
        assertThat(first.latest(operation)).isEmpty();
        assertThat(first.latest(effect)).isEmpty();
        assertThat(new JdbcTemplate(firstDataSource).queryForObject("SELECT COUNT(*) FROM agent_goal_dispatch_admission"
                + " WHERE goal_id=?", Integer.class, goal.id())).isZero();
    }

    @Test
    void admittedWorkerSurvivesCancellationOnlyAsQuarantinedInflightWork() {
        GoalQueue queue = new GoalQueue(new JdbcTemplate(firstDataSource));
        GoalQueue.Goal goal = newClaim(queue);
        ActionJournalKey operation = key("goal-admit-operation"), effect = key("goal-admit-effect");
        String opHash = digest("goal-admit-op"), effectHash = digest("goal-admit-effect");
        ActionJournal.GoalAdmission admission = first.claimForGoal(goalIdentity(goal), operation,
                "write_file", opHash, false, effect, effectHash);
        assertThat(admission.operation().acquired()).isTrue();
        assertThat(admission.effect().acquired()).isTrue();
        queue.cancel(goal.userId(), goal.sessionId(), System.currentTimeMillis());
        assertThatThrownBy(() -> queue.suspendForUser(goal.userId(), goal.sessionId(), System.currentTimeMillis()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("STILL_IN_FLIGHT_OR_UNKNOWN");
        ActionJournalEntry opUnknown = new ActionJournalEntry(operation, "write_file", opHash, ActionExecutionStatus.UNKNOWN,
                admission.operation().entry().attempt(), System.currentTimeMillis(), "OUTCOME_UNKNOWN", "", "");
        ActionJournalEntry effectUnknown = new ActionJournalEntry(effect, "write_file", effectHash, ActionExecutionStatus.UNKNOWN,
                admission.effect().entry().attempt(), System.currentTimeMillis(), "OUTCOME_UNKNOWN", "", "");
        first.finishGoal(admission, opUnknown, effectUnknown, null, false);
        assertThat(new JdbcTemplate(firstDataSource).queryForObject("SELECT admission_state FROM agent_goal_dispatch_admission"
                + " WHERE admission_id=?", String.class, admission.admissionId())).isEqualTo("UNKNOWN");
        assertThat(first.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThat(first.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThatThrownBy(() -> queue.suspendForUser(goal.userId(), goal.sessionId(), System.currentTimeMillis()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("STILL_IN_FLIGHT_OR_UNKNOWN");
    }

    @Test
    void knownExitedReadOnlyFailureClosesAdmissionAndPreservesRetryOutcome() {
        GoalQueue queue = new GoalQueue(new JdbcTemplate(firstDataSource));
        GoalQueue.Goal goal = newClaim(queue);
        ActionJournalKey operation = key("goal-known-failure");
        String hash = digest("goal-known-read");
        ActionJournal.GoalAdmission admission = first.claimForGoal(goalIdentity(goal), operation,
                "read_file", hash, true, null, null);
        ActionJournalEntry failed = new ActionJournalEntry(operation, "read_file", hash, ActionExecutionStatus.FAILED,
                admission.operation().entry().attempt(), System.currentTimeMillis(), "EXECUTION_FAILED", "known failure", "");
        first.finishGoal(admission, failed, null, null, true);
        assertThat(new JdbcTemplate(firstDataSource).queryForObject("SELECT admission_state FROM agent_goal_dispatch_admission"
                + " WHERE admission_id=?", String.class, admission.admissionId())).isEqualTo("CLOSED");
        assertThat(first.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.FAILED);
        queue.suspendForUser(goal.userId(), goal.sessionId(), System.currentTimeMillis());
    }

    @Test
    void sandboxJournalConcurrentReservationHasExactlyOneWinnerOnMysql() throws Exception {
        var request = sandboxRequest("concurrent-reservation", digest("sandbox-input"));
        var provider = sandboxProviderBinding();
        var sandboxFirst = new DbSandboxOperationJournal(firstDataSource,
                new DataSourceTransactionManager(firstDataSource));
        var sandboxSecond = new DbSandboxOperationJournal(secondDataSource,
                new DataSourceTransactionManager(secondDataSource));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<com.miniagent.agent.sandbox.managed.SandboxOperationJournal.Reservation> firstReservation =
                    workers.submit(() -> sandboxReserveWhenReleased(sandboxFirst, request, provider, ready, start));
            Future<com.miniagent.agent.sandbox.managed.SandboxOperationJournal.Reservation> secondReservation =
                    workers.submit(() -> sandboxReserveWhenReleased(sandboxSecond, request, provider, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var firstResult = firstReservation.get(20, TimeUnit.SECONDS);
            var secondResult = secondReservation.get(20, TimeUnit.SECONDS);
            assertThat(firstResult.newlyReserved() ^ secondResult.newlyReserved()).isTrue();
        }

        String executionDigest = DbSandboxOperationJournal.executionDigest(request.identity());
        JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution WHERE execution_digest=?",
                Integer.class, executionDigest)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution_event WHERE execution_digest=?",
                Integer.class, executionDigest)).isEqualTo(1);
    }

    @Test
    void sandboxDispatchIntentCasCommitsOutsideRollbackAndReloadsAfterRestart() {
        var request = sandboxRequest("requires-new-cas", digest("sandbox-input"));
        var provider = sandboxProviderBinding();
        var sandboxFirst = new DbSandboxOperationJournal(firstDataSource,
                new DataSourceTransactionManager(firstDataSource));
        var sandboxRestarted = new DbSandboxOperationJournal(secondDataSource,
                new DataSourceTransactionManager(secondDataSource));

        new TransactionTemplate(new DataSourceTransactionManager(firstDataSource)).executeWithoutResult(outer -> {
            new JdbcTemplate(firstDataSource).queryForObject("SELECT 1", Integer.class);
            var reserved = sandboxFirst.reserve(request, provider).entry();
            var dispatchIntent = sandboxFirst.markDispatchIntent(reserved);
            assertThat(dispatchIntent.state()).isEqualTo(com.miniagent.agent.sandbox.managed.SandboxOperationJournal.State.DISPATCH_INTENT);
            outer.setRollbackOnly();
        });

        var recovered = sandboxRestarted.find(request.identity()).orElseThrow();
        assertThat(recovered.state()).isEqualTo(com.miniagent.agent.sandbox.managed.SandboxOperationJournal.State.DISPATCH_INTENT);
        var submission = new com.miniagent.agent.sandbox.spi.SandboxSubmission(
                com.miniagent.agent.sandbox.spi.SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH,
                null, java.time.Instant.now(), null);
        var unknown = sandboxRestarted.recordSubmission(recovered, submission);
        assertThat(unknown.state()).isEqualTo(com.miniagent.agent.sandbox.managed.SandboxOperationJournal.State.UNKNOWN);
        assertThatThrownBy(() -> sandboxRestarted.recordSubmission(recovered, submission))
                .isInstanceOf(IllegalStateException.class).hasMessage("SANDBOX_JOURNAL_STALE_VERSION");
        var afterRestart = new DbSandboxOperationJournal(firstDataSource,
                new DataSourceTransactionManager(firstDataSource)).find(request.identity()).orElseThrow();
        assertThat(afterRestart).isEqualTo(unknown);
        assertThat(new JdbcTemplate(firstDataSource).queryForObject(
                "SELECT COUNT(*) FROM agent_sandbox_execution_event WHERE execution_digest=?", Integer.class,
                DbSandboxOperationJournal.executionDigest(request.identity()))).isEqualTo(3);
    }

    @Test
    void sandboxUnknownAndCancellationNeverGrantRedispatchAndRejectRequestOrTrustConflicts() {
        var request = sandboxRequest("unknown-cancel", digest("sandbox-input"));
        var provider = sandboxProviderBinding();
        var sandboxFirst = new DbSandboxOperationJournal(firstDataSource,
                new DataSourceTransactionManager(firstDataSource));
        var sandboxSecond = new DbSandboxOperationJournal(secondDataSource,
                new DataSourceTransactionManager(secondDataSource));

        var reserved = sandboxFirst.reserve(request, provider);
        assertThat(reserved.newlyReserved()).isTrue();
        var intent = sandboxFirst.markDispatchIntent(reserved.entry());
        var uncertain = sandboxFirst.recordSubmission(intent, new com.miniagent.agent.sandbox.spi.SandboxSubmission(
                com.miniagent.agent.sandbox.spi.SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH,
                null, java.time.Instant.now(), null));
        assertThat(sandboxSecond.reserve(request, provider).newlyReserved()).isFalse();
        assertThatThrownBy(() -> sandboxSecond.markDispatchIntent(uncertain))
                .isInstanceOf(IllegalStateException.class).hasMessage("SANDBOX_DISPATCH_INTENT_ALREADY_USED");

        var cancelIntent = sandboxSecond.requestCancellation(uncertain);
        assertThat(cancelIntent.state()).isEqualTo(com.miniagent.agent.sandbox.managed.SandboxOperationJournal.State.CANCEL_INTENT);
        assertThat(cancelIntent.cancellationRequested()).isTrue();
        assertThat(sandboxFirst.requestCancellation(cancelIntent)).isEqualTo(cancelIntent);
        assertThatThrownBy(() -> sandboxFirst.markDispatchIntent(cancelIntent))
                .isInstanceOf(IllegalStateException.class).hasMessage("SANDBOX_DISPATCH_INTENT_ALREADY_USED");

        var changedRequest = sandboxRequest(request.identity(), digest("different-sandbox-input"));
        assertThatThrownBy(() -> sandboxFirst.reserve(changedRequest, provider))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_IDEMPOTENCY_REQUEST_OR_TRUST_CONFLICT");
        var changedTrust = new com.miniagent.agent.sandbox.managed.SandboxOperationJournal.ProviderBinding(
                provider.providerId(), provider.descriptorSha256(), digest("different-acceptance-evidence"));
        assertThatThrownBy(() -> sandboxSecond.reserve(request, changedTrust))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_IDEMPOTENCY_REQUEST_OR_TRUST_CONFLICT");
        assertThat(sandboxFirst.find(request.identity()).orElseThrow()).isEqualTo(cancelIntent);
    }

    @Test
    void nonIdempotentActionRetriesOnlyAfterPairedNoDispatchEvidence() {
        GoalQueue queue = new GoalQueue(new JdbcTemplate(firstDataSource));
        GoalQueue.Goal goal = newClaim(queue);
        ActionJournalKey operation = key("goal-busy-operation"), effect = key("goal-busy-effect");
        String opHash = digest("busy-op"), effectHash = digest("busy-effect");
        ActionJournal.GoalAdmission initial = first.claimForGoal(goalIdentity(goal), operation,
                "write_file", opHash, false, effect, effectHash);
        var opFailure = new ActionJournalEntry(operation, "write_file", opHash, ActionExecutionStatus.FAILED,
                initial.operation().entry().attempt(), System.currentTimeMillis(), "RESOURCE_BUSY", "", "");
        var effectFailure = new ActionJournalEntry(effect, "write_file", effectHash, ActionExecutionStatus.FAILED,
                initial.effect().entry().attempt(), System.currentTimeMillis(), ActionJournal.EFFECT_RETRY_NO_DISPATCH, "", "");
        first.finishGoal(initial, opFailure, effectFailure, null, true);
        ActionJournal.GoalAdmission retried = second.claimForGoal(goalIdentity(goal), operation,
                "write_file", opHash, false, effect, effectHash);
        assertThat(retried.operation().entry().attempt()).isEqualTo(2);
        assertThat(retried.effect().entry().attempt()).isEqualTo(2);
    }

    @Test
    void subjectErasurePreservesInflightAdmissionUntilKnownWorkerExit() {
        GoalQueue queue = new GoalQueue(new JdbcTemplate(firstDataSource));
        GoalQueue.Goal goal = newClaim(queue);
        ActionJournalKey operation = key("goal-erase-operation");
        String hash = digest("goal-erase-read");
        ActionJournal.GoalAdmission admission = first.claimForGoal(goalIdentity(goal), operation,
                "read_file", hash, true, null, null);
        assertThatThrownBy(() -> queue.eraseOwner(goal.userId(), goal.tenantId(), System.currentTimeMillis()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("UNRESOLVED_ADMISSION");
        assertThat(queue.get(goal.id())).isPresent();
        var failure = new ActionJournalEntry(operation, "read_file", hash, ActionExecutionStatus.FAILED,
                admission.operation().entry().attempt(), System.currentTimeMillis(), "EXECUTION_FAILED", "", "");
        first.finishGoal(admission, failure, null, null, true);
        queue.eraseOwner(goal.userId(), goal.tenantId(), System.currentTimeMillis());
        assertThat(queue.get(goal.id())).isEmpty();
        assertThat(new JdbcTemplate(firstDataSource).queryForObject("SELECT COUNT(*) FROM agent_goal_dispatch_admission"
                + " WHERE admission_id=?", Integer.class, admission.admissionId())).isZero();
    }

    @Test
    void sessionSupersessionUsesCurrentReadAfterRepeatableReadSnapshot() throws Exception {
        GoalQueue queue = new GoalQueue(new JdbcTemplate(firstDataSource));
        GoalQueue.Goal goal = newClaim(queue);
        ActionJournalKey operation = key("snapshot-admission");
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(firstDataSource));
        tx.executeWithoutResult(status -> {
            JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_goal_dispatch_admission WHERE goal_id=?",
                    Integer.class, goal.id())).isZero();
            try (ExecutorService workers = Executors.newSingleThreadExecutor()) {
                ActionJournal.GoalAdmission admitted = workers.submit(() -> second.claimForGoal(goalIdentity(goal),
                        operation, "read_file", digest("snapshot-read"), false, null, null)).get(20, TimeUnit.SECONDS);
                assertThat(admitted.operation().acquired()).isTrue();
                assertThatThrownBy(() -> queue.suspendForUser(goal.userId(), goal.sessionId(), System.currentTimeMillis()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("STILL_IN_FLIGHT_OR_UNKNOWN");
            } catch (Exception e) { throw new IllegalStateException(e); }
        });
        assertThat(queue.get(goal.id()).orElseThrow().state()).isEqualTo(GoalQueue.State.SUPERSEDED);
    }

    private GoalQueue.Goal newClaim(GoalQueue queue) {
        long now = System.currentTimeMillis();
        JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
        String username = "goal-it-" + UUID.randomUUID();
        jdbc.update("INSERT INTO users(username,password_hash,tenant_id,role,enabled) VALUES(?,'fixture-hash',1,'USER',TRUE)", username);
        Long userId = jdbc.queryForObject("SELECT id FROM users WHERE username=?", Long.class, username);
        if (userId == null) throw new IllegalStateException("Cannot resolve the owned test user");
        String session = "goal-it-" + UUID.randomUUID();
        GoalQueue.Goal initial = new GoalQueue.Goal(UUID.randomUUID().toString(), userId, "1", session, 1L,
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "Verify a goal", "workspace",
                GoalQueue.State.QUEUED, "test", now - 1, now + TimeUnit.MINUTES.toMillis(2),
                0, 0, "", null, 0, 0);
        queue.register(initial, now);
        return queue.claim(queue.get(initial.id()).orElseThrow(), now, TimeUnit.MINUTES.toMillis(1), 4).orElseThrow();
    }

    private static ActionJournal.GoalClaim goalIdentity(GoalQueue.Goal goal) {
        return new ActionJournal.GoalClaim(goal.id(), goal.leaseToken(), goal.sessionId(), goal.userId(),
                goal.tenantId(), goal.taskId(), goal.executionId(), goal.roundId());
    }

    @Test
    void concurrentInstancesGrantExactlyOneEffectPermitAndPersistOneClaimEvent() throws Exception {
        ActionJournalKey key = key("claim-race");
        String argumentsHash = digest("effect arguments");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        List<ActionJournal.Claim> claims;
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<ActionJournal.Claim> left = workers.submit(
                    () -> claimWhenReleased(first, key, argumentsHash, ready, start));
            Future<ActionJournal.Claim> right = workers.submit(
                    () -> claimWhenReleased(second, key, argumentsHash, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            claims = List.of(left.get(30, TimeUnit.SECONDS), right.get(30, TimeUnit.SECONDS));
        }

        assertThat(claims).extracting(ActionJournal.Claim::acquired)
                .containsExactlyInAnyOrder(true, false);
        ActionJournalEntry durable = second.latest(key).orElseThrow();
        assertThat(durable.status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(durable.attempt()).isEqualTo(1);
        assertThat(countReceiptRows(key)).isEqualTo(1);
        assertThat(second.history(receiptId(key), 20, 0))
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.source()).isEqualTo(ActionJournalEvent.Source.EFFECT_CLAIM);
                    assertThat(event.fromStatus()).isNull();
                    assertThat(event.toStatus()).isEqualTo(ActionExecutionStatus.RUNNING);
                    assertThat(event.attempt()).isEqualTo(1);
                });
    }

    @Test
    void recreatedInstanceReadsDurableSnapshotAndOrderedTransitionHistory() {
        ActionJournalKey key = key("restart-read");
        String argumentsHash = digest("restart arguments");
        ActionJournal.Claim claim = first.claimEffect(key, "http_post", argumentsHash);
        assertThat(claim.acquired()).isTrue();
        first.append(entry(key, argumentsHash, ActionExecutionStatus.UNKNOWN,
                claim.entry().attempt(), "OUTCOME_UNKNOWN", digest("opaque-result")));

        DbActionJournal restarted = newJournal(secondDataSource, tempRoot.resolve("journal-restarted"));
        restarted.initialize();

        assertThat(restarted.latest(key)).get().satisfies(snapshot -> {
            assertThat(snapshot.status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
            assertThat(snapshot.attempt()).isEqualTo(1);
        });
        assertThat(restarted.history(receiptId(key), 20, 0))
                .extracting(ActionJournalEvent::source)
                .containsExactly(ActionJournalEvent.Source.EFFECT_CLAIM,
                        ActionJournalEvent.Source.TERMINAL_APPEND);
    }

    @Test
    void losingTerminalCompareAndSetCreatesNoPseudoEvent() throws Exception {
        ActionJournalKey key = key("terminal-cas-race");
        String argumentsHash = digest("CAS arguments");
        ActionJournal.Claim claim = first.claimEffect(key, "http_post", argumentsHash);
        assertThat(claim.acquired()).isTrue();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AppendOutcome succeeded;
        AppendOutcome failed;
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<AppendOutcome> successFuture = workers.submit(() -> appendWhenReleased(first,
                    entry(key, argumentsHash, ActionExecutionStatus.SUCCEEDED, claim.entry().attempt(), "", digest("result")),
                    ready, start));
            Future<AppendOutcome> failureFuture = workers.submit(() -> appendWhenReleased(second,
                    entry(key, argumentsHash, ActionExecutionStatus.FAILED, claim.entry().attempt(), "REMOTE_FAILURE", ""),
                    ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            succeeded = successFuture.get(30, TimeUnit.SECONDS);
            failed = failureFuture.get(30, TimeUnit.SECONDS);
        }

        List<AppendOutcome> outcomes = List.of(succeeded, failed);
        assertThat(outcomes.stream().filter(AppendOutcome::committed)).hasSize(1);
        AppendOutcome loser = outcomes.stream().filter(outcome -> !outcome.committed()).findFirst().orElseThrow();
        assertThat(loser.failure()).isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("ACTION_JOURNAL_STALE_OUTCOME");

        List<ActionJournalEvent> history = first.history(receiptId(key), 20, 0);
        assertThat(history).hasSize(2);
        assertThat(history).extracting(ActionJournalEvent::source)
                .containsExactly(ActionJournalEvent.Source.EFFECT_CLAIM,
                        ActionJournalEvent.Source.TERMINAL_APPEND);
        assertThat(history.get(1).toStatus()).isIn(ActionExecutionStatus.SUCCEEDED, ActionExecutionStatus.FAILED);
        assertThat(first.latest(key).orElseThrow().status()).isEqualTo(history.get(1).toStatus());
    }

    @Test
    void operatorReconciliationAddsExactlyOneAuditableTransition() {
        ActionJournalKey key = key("human-reconcile");
        String argumentsHash = digest("reconcile arguments");
        ActionJournal.Claim claim = first.claimEffect(key, "http_post", argumentsHash);
        assertThat(claim.acquired()).isTrue();

        String receiptId = receiptId(key);
        assertThatThrownBy(() -> second.reconcile(receiptId, ActionExecutionStatus.CANCELLED,
                "worker may still be active")).hasMessage("ACTION_JOURNAL_WORKER_TERMINATION_PROOF_REQUIRED");
        first.append(new ActionJournalEntry(key, "http_post", argumentsHash,
                ActionExecutionStatus.UNKNOWN, claim.entry().attempt(), System.currentTimeMillis(),
                "OUTCOME_UNKNOWN", "", ""));
        assertThatThrownBy(() -> second.reconcile(receiptId, ActionExecutionStatus.CANCELLED,
                "operator verified the remote outcome")).hasMessage("ACTION_JOURNAL_WORKER_TERMINATION_PROOF_REQUIRED");

        assertThat(first.latest(key).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
        List<ActionJournalEvent> history = first.history(receiptId, 20, 0);
        assertThat(history).hasSize(2);
        assertThat(history).extracting(ActionJournalEvent::source)
                .containsExactly(ActionJournalEvent.Source.EFFECT_CLAIM,
                        ActionJournalEvent.Source.TERMINAL_APPEND);
        assertThat(history.get(1).toStatus()).isEqualTo(ActionExecutionStatus.UNKNOWN);
    }

    @Test
    void preObservationWaitsForARealRowLockAndRejectsCommittedTerminalState() throws Exception {
        ActionJournalKey operation = key("pre-lock-operation"), effect = key("pre-lock-effect");
        var opClaim = first.claim(operation, "write_file", digest("pre-op"), false);
        var effectClaim = first.claimEffect(effect, "write_file", digest("pre-effect"));
        ActionEffectEvidence pre = evidence(operation, opClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), false);
        try (ExecutorService workers = Executors.newSingleThreadExecutor();
             Connection blocker = firstDataSource.getConnection()) {
            blocker.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            blocker.setAutoCommit(false);
            long blockerId = connectionId(blocker);
            try (var update = blocker.prepareStatement("UPDATE agent_action_receipt SET execution_status='SUCCEEDED'"
                    + " WHERE key_digest=?")) {
                update.setString(1, receiptId(effect));
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            CountDownLatch started = new CountDownLatch(1);
            Future<?> pending = workers.submit(() -> {
                started.countDown();
                second.recordEffectPre(pre);
            });
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            awaitBlockedTransaction(blockerId);
            blocker.commit();
            assertThatThrownBy(() -> pending.get(30, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("ACTION_JOURNAL_STALE_OUTCOME");
        }
        assertThat(countEvidence(operation, effect)).isZero();
        assertThat(first.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(first.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
    }

    @Test
    void distinctToolsAndExecutionsCompeteForOneDurableFileTargetAcrossTwoJournals() throws Exception {
        ActionJournalKey firstOperation = key("target-race-write-operation"), firstEffect = key("target-race-write-effect");
        ActionJournalKey secondOperation = key("target-race-edit-operation"), secondEffect = key("target-race-edit-effect");
        String target = digest("target-race-" + UUID.randomUUID());
        var firstOp = first.claim(firstOperation, "write_file", digest("first-op"), false);
        var firstEff = first.claimEffect(firstEffect, "write_file", digest("first-effect"));
        var secondOp = second.claim(secondOperation, "edit_file", digest("second-op"), false);
        var secondEff = second.claimEffect(secondEffect, "edit_file", digest("second-effect"));
        ActionEffectEvidence firstPre = evidenceForTarget(firstOperation, firstOp.entry().attempt(), firstEffect,
                firstEff.entry().attempt(), false, target);
        ActionEffectEvidence secondPre = evidenceForTarget(secondOperation, secondOp.entry().attempt(), secondEffect,
                secondEff.entry().attempt(), false, target);
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<Boolean> firstPrepared = workers.submit(() -> prepareWhenReleased(first, firstPre, ready, start));
            Future<Boolean> secondPrepared = workers.submit(() -> prepareWhenReleased(second, secondPre, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(firstPrepared.get(30, TimeUnit.SECONDS), secondPrepared.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_file_target_claim WHERE target_digest=?",
                Integer.class, target)).isOne();
        assertThat(jdbc.queryForObject("SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?",
                String.class, target)).isEqualTo("ACTIVE");
        assertThat(countEvidence(firstOperation, firstEffect) + countEvidence(secondOperation, secondEffect)).isOne();
    }

    @Test
    void unknownTargetRemainsQuarantinedAfterRestartAndRejectsLateWorkerSuccess() {
        ActionJournalKey operation = key("target-unknown-operation"), effect = key("target-unknown-effect");
        String operationHash = digest("target-unknown-op"), effectHash = digest("target-unknown-effect");
        String target = digest("target-unknown-" + UUID.randomUUID());
        var op = first.claim(operation, "write_file", operationHash, false);
        var eff = first.claimEffect(effect, "write_file", effectHash);
        first.recordEffectPre(evidenceForTarget(operation, op.entry().attempt(), effect, eff.entry().attempt(), false, target));
        ActionEffectEvidence complete = evidenceForTarget(operation, op.entry().attempt(), effect, eff.entry().attempt(), true, target);
        ActionEffectEvidence unknown = new ActionEffectEvidence(operation, op.entry().attempt(), effect, eff.entry().attempt(),
                complete.scopeDigest(), complete.intentDigest(), complete.observationNonce(), complete.observerId(),
                complete.authority(), complete.before(), complete.after(), EffectObserver.Outcome.INDETERMINATE,
                "POSTCONDITION_NOT_MET", true, true);
        first.appendWithEffectEvidence(fileResult(operation, "write_file", operationHash, op.entry().attempt(), ActionExecutionStatus.UNKNOWN),
                fileResult(effect, "write_file", effectHash, eff.entry().attempt(), ActionExecutionStatus.UNKNOWN), unknown);
        JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
        jdbc.update("UPDATE agent_file_target_claim SET created_ms=0,updated_ms=0 WHERE target_digest=?", target);
        DbActionJournal restarted = newJournal(secondDataSource, tempRoot.resolve("journal-target-unknown-restart"));
        restarted.initialize();
        ActionJournalKey nextOperation = key("target-unknown-next-operation"), nextEffect = key("target-unknown-next-effect");
        var nextOp = restarted.claim(nextOperation, "edit_file", digest("next-operation"), false);
        var nextEff = restarted.claimEffect(nextEffect, "edit_file", digest("next-effect"));
        assertThatThrownBy(() -> restarted.recordEffectPre(evidenceForTarget(nextOperation, nextOp.entry().attempt(),
                nextEffect, nextEff.entry().attempt(), false, target)))
                .isInstanceOf(IllegalStateException.class).hasMessage("ACTION_JOURNAL_FILE_TARGET_BUSY");
        assertThatThrownBy(() -> restarted.appendWithEffectEvidence(fileTerminal(operation, operationHash, op.entry().attempt()),
                fileTerminal(effect, effectHash, eff.entry().attempt()), complete)).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?",
                String.class, target)).isEqualTo("QUARANTINED");
        assertThat(first.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.UNKNOWN);
    }

    @Test
    void verifiedPairedSuccessReleasesOnlyItsExactTargetClaimForTheNextExecution() {
        ActionJournalKey operation = key("target-reuse-operation"), effect = key("target-reuse-effect");
        ActionJournalKey nextOperation = key("target-reuse-next-operation"), nextEffect = key("target-reuse-next-effect");
        String opHash = digest("target-reuse-op"), effectHash = digest("target-reuse-effect");
        String nextOpHash = digest("target-reuse-next-op"), nextEffectHash = digest("target-reuse-next-effect");
        String target = digest("target-reuse-" + UUID.randomUUID());
        var op = first.claim(operation, "write_file", opHash, false);
        var eff = first.claimEffect(effect, "write_file", effectHash);
        first.recordEffectPre(evidenceForTarget(operation, op.entry().attempt(), effect, eff.entry().attempt(), false, target));
        var nextOp = second.claim(nextOperation, "edit_file", nextOpHash, false);
        var nextEff = second.claimEffect(nextEffect, "edit_file", nextEffectHash);
        ActionEffectEvidence nextPre = evidenceForTarget(nextOperation, nextOp.entry().attempt(), nextEffect,
                nextEff.entry().attempt(), false, target);
        assertThatThrownBy(() -> second.recordEffectPre(nextPre))
                .isInstanceOf(IllegalStateException.class).hasMessage("ACTION_JOURNAL_FILE_TARGET_BUSY");
        ActionEffectEvidence post = evidenceForTarget(operation, op.entry().attempt(), effect, eff.entry().attempt(), true, target);
        first.appendWithEffectEvidence(fileTerminal(operation, opHash, op.entry().attempt()),
                fileTerminal(effect, effectHash, eff.entry().attempt()), post);
        second.recordEffectPre(nextPre);
        JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
        assertThat(jdbc.queryForObject("SELECT operation_digest FROM agent_file_target_claim WHERE target_digest=?",
                String.class, target)).isEqualTo(receiptId(nextOperation));
        assertThatThrownBy(() -> first.appendWithEffectEvidence(fileTerminal(operation, opHash, op.entry().attempt()),
                fileTerminal(effect, effectHash, eff.entry().attempt()), post)).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT operation_digest FROM agent_file_target_claim WHERE target_digest=?",
                String.class, target)).isEqualTo(receiptId(nextOperation));
    }

    @Test
    void retentionRechecksLockedReceiptsBeforeConcurrentPreIsCreated() throws Exception {
        ActionJournalKey operation = key("purge-lock-operation"), effect = key("purge-lock-effect");
        String opHash = digest("purge-op"), effectHash = digest("purge-effect");
        var opClaim = first.claim(operation, "write_file", opHash, false);
        var effectClaim = first.claimEffect(effect, "write_file", effectHash);
        long cutoff = System.currentTimeMillis() - 1_000;
        JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
        // Model old terminal data being reclaimed by a concurrent retry. The
        // uncommitted update is invisible to retention's candidate scan.
        jdbc.update("UPDATE agent_action_receipt SET execution_status='FAILED',timestamp_ms=?"
                        + " WHERE key_digest IN (?,?)", cutoff - 10_000, receiptId(operation), receiptId(effect));
        try (ExecutorService workers = Executors.newSingleThreadExecutor();
             Connection blocker = firstDataSource.getConnection()) {
            blocker.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            blocker.setAutoCommit(false);
            long blockerId = connectionId(blocker);
            try (var update = blocker.prepareStatement("UPDATE agent_action_receipt SET execution_status='RUNNING'"
                    + " WHERE key_digest IN (?,?)")) {
                update.setString(1, receiptId(operation));
                update.setString(2, receiptId(effect));
                assertThat(update.executeUpdate()).isEqualTo(2);
            }
            CountDownLatch started = new CountDownLatch(1);
            Future<Integer> purge = workers.submit(() -> {
                started.countDown();
                return second.purgeTerminalReceiptsBefore(cutoff);
            });
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            awaitBlockedTransaction(blockerId);
            blocker.commit();
            purge.get(30, TimeUnit.SECONDS);
        }
        first.recordEffectPre(evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(), false));
        assertThat(first.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(first.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(countEvidence(operation, effect)).isEqualTo(1);
    }

    @Test
    void retentionPreservesOldUnclosedEvidenceEvenIfReceiptStatesAreInconsistent() {
        ActionJournalKey operation = key("unclosed-operation"), effect = key("unclosed-effect");
        var opClaim = first.claim(operation, "write_file", digest("unclosed-op"), false);
        var effectClaim = first.claimEffect(effect, "write_file", digest("unclosed-effect"));
        first.recordEffectPre(evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(), false));
        long cutoff = System.currentTimeMillis() - 1_000;
        JdbcTemplate jdbc = new JdbcTemplate(firstDataSource);
        // Model legacy/corrupt data that has terminal rows but no paired post.
        jdbc.update("UPDATE agent_action_receipt SET execution_status='SUCCEEDED',timestamp_ms=?"
                        + " WHERE key_digest IN (?,?)", cutoff - 10_000, receiptId(operation), receiptId(effect));
        jdbc.update("UPDATE agent_action_effect_observation SET updated_ms=? WHERE receipt_key_digest=?"
                + " AND effect_key_digest=?", cutoff - 10_000, receiptId(operation), receiptId(effect));
        second.purgeTerminalReceiptsBefore(cutoff);
        assertThat(countReceiptRows(operation)).isEqualTo(1);
        assertThat(countReceiptRows(effect)).isEqualTo(1);
        assertThat(countEvidence(operation, effect)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT post_snapshot_json IS NULL FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=? AND effect_key_digest=?", Boolean.class,
                receiptId(operation), receiptId(effect))).isTrue();
    }

    @Test
    void failureBeforeCommitRollsBackBothTerminalsAndPostEvidence() {
        ActionJournalKey operation = key("commit-operation"), effect = key("commit-effect");
        String opHash = digest("commit-op"), effectHash = digest("commit-effect");
        var opClaim = first.claim(operation, "write_file", opHash, false);
        var effectClaim = first.claimEffect(effect, "write_file", effectHash);
        first.recordEffectPre(evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(), false));
        AtomicBoolean failCommit = new AtomicBoolean(true);
        DataSourceTransactionManager manager = new DataSourceTransactionManager(secondDataSource) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                if (failCommit.getAndSet(false)) throw new TransactionSystemException("injected pre-commit failure");
                super.doCommit(status);
            }
        };
        manager.setRollbackOnCommitFailure(true);
        DbActionJournal failing = new DbActionJournal(secondDataSource, manager,
                new AgentDataPaths(tempRoot.resolve("journal-commit-failure").toString()));
        assertThatThrownBy(() -> failing.appendWithEffectEvidence(
                fileTerminal(operation, opHash, opClaim.entry().attempt()),
                fileTerminal(effect, effectHash, effectClaim.entry().attempt()),
                evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(), true)))
                .isInstanceOf(TransactionSystemException.class).hasMessageContaining("injected pre-commit failure");
        assertThat(first.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(first.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(first.history(receiptId(operation), 20, 0)).hasSize(1);
        assertThat(first.history(receiptId(effect), 20, 0)).hasSize(1);
        assertThat(countEvidence(operation, effect)).isEqualTo(1);
        assertThat(new JdbcTemplate(firstDataSource).queryForObject(
                "SELECT post_snapshot_json IS NULL FROM agent_action_effect_observation"
                        + " WHERE receipt_key_digest=? AND effect_key_digest=?", Boolean.class,
                receiptId(operation), receiptId(effect))).isTrue();
        assertThat(new JdbcTemplate(firstDataSource).queryForObject(
                "SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?", String.class,
                digest("mysql-target-" + receiptId(operation)))).isEqualTo("ACTIVE");
        // Prove the same contract can commit once the injected fault is removed.
        second.appendWithEffectEvidence(fileTerminal(operation, opHash, opClaim.entry().attempt()),
                fileTerminal(effect, effectHash, effectClaim.entry().attempt()),
                evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(), true));
        assertThat(first.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
        assertThat(first.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
        assertThat(new JdbcTemplate(firstDataSource).queryForObject(
                "SELECT post_snapshot_json IS NOT NULL FROM agent_action_effect_observation"
                        + " WHERE receipt_key_digest=? AND effect_key_digest=?", Boolean.class,
                receiptId(operation), receiptId(effect))).isTrue();
        assertThat(new JdbcTemplate(firstDataSource).queryForObject(
                "SELECT COUNT(*) FROM agent_file_target_claim WHERE target_digest=?", Integer.class,
                digest("mysql-target-" + receiptId(operation)))).isZero();
    }

    private void dropOwnedSchema() throws SQLException {
        if (!ownsSchema) return;
        if (schemaName == null || !SCHEMA_NAME.matcher(schemaName).matches()) {
            throw new IllegalStateException("Refusing to drop an unvalidated schema name");
        }
        try (Connection connection = adminDataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE `" + schemaName + "`");
            ownsSchema = false;
        }
    }

    private Flyway configureFlyway(DataSource target) {
        Properties properties = loadPublicFlywayProperties();
        String rawLocations = properties.getProperty("spring.flyway.locations");
        if (blank(rawLocations)) throw new IllegalStateException("Flyway migration locations are not configured");
        String[] locations = Arrays.stream(rawLocations.split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).toArray(String[]::new);
        if (locations.length == 0) throw new IllegalStateException("Flyway migration locations are empty");

        boolean cleanDisabled = Boolean.parseBoolean(
                properties.getProperty("spring.flyway.clean-disabled", "true"));
        if (!cleanDisabled) throw new IllegalStateException("Flyway clean must remain disabled for this test");
        var configuration = Flyway.configure().dataSource(target).locations(locations)
                .cleanDisabled(cleanDisabled);
        applyBoolean(properties, "spring.flyway.baseline-on-migrate", configuration::baselineOnMigrate);
        applyBoolean(properties, "spring.flyway.out-of-order", configuration::outOfOrder);
        applyBoolean(properties, "spring.flyway.validate-on-migrate", configuration::validateOnMigrate);
        return configuration.load();
    }

    private static Properties loadPublicFlywayProperties() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties properties = yaml.getObject();
        if (properties == null) throw new IllegalStateException("Unable to read public Flyway configuration");
        // Only public migration settings are returned; config import, datasource
        // credentials, model keys, and other application-specific secrets are ignored.
        Properties migration = new Properties();
        for (String property : List.of("locations", "baseline-on-migrate", "out-of-order",
                "validate-on-migrate", "clean-disabled")) {
            String value = properties.getProperty("spring.flyway." + property);
            if (value != null) migration.setProperty("spring.flyway." + property, value);
        }
        return migration;
    }

    private static void applyBoolean(Properties properties, String property,
                                     java.util.function.Consumer<Boolean> setter) {
        String value = properties.getProperty(property);
        if (value != null) setter.accept(Boolean.parseBoolean(value));
    }

    private static void assertAllMigrationsApplied(Flyway flyway) {
        MigrationInfo current = flyway.info().current();
        MigrationVersion latestResolved = Arrays.stream(flyway.info().all())
                .map(MigrationInfo::getVersion)
                .filter(java.util.Objects::nonNull)
                .max(MigrationVersion::compareTo)
                .orElseThrow(() -> new AssertionError("No Flyway migrations were resolved"));
        assertThat(current).as("a freshly migrated schema has a current Flyway version").isNotNull();
        assertThat(current.getVersion()).isEqualTo(latestResolved);
    }

    private static void assertEventTableExists(DataSource target) {
        Boolean exists = new JdbcTemplate(target).queryForObject(
                "SELECT COUNT(*) > 0 FROM information_schema.tables"
                        + " WHERE table_schema = DATABASE() AND table_name = ?",
                Boolean.class, "agent_action_receipt_event");
        assertThat(exists).isTrue();
    }

    private static void assertOutboxDateTimeDefaults(DataSource target) {
        JdbcTemplate jdbc = new JdbcTemplate(target);
        List<OutboxDateTimeColumn> columns = jdbc.query("""
                SELECT table_name, column_name, data_type, datetime_precision, column_default
                FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name IN ('agent_procedure_definition_outbox',
                                     'agent_project_authorization_outbox',
                                     'agent_failure_evidence_outbox')
                  AND column_name IN ('next_attempt_at', 'created_at', 'updated_at', 'lease_until')
                """, (row, index) -> new OutboxDateTimeColumn(
                row.getString("table_name"), row.getString("column_name"),
                row.getString("data_type"), row.getInt("datetime_precision"),
                row.getString("column_default")));

        assertThat(columns).hasSize(10);
        for (String table : List.of("agent_procedure_definition_outbox",
                "agent_project_authorization_outbox", "agent_failure_evidence_outbox")) {
            for (String column : List.of("next_attempt_at", "created_at", "updated_at")) {
                OutboxDateTimeColumn actual = columns.stream()
                        .filter(item -> item.table().equalsIgnoreCase(table)
                                && item.column().equalsIgnoreCase(column))
                        .findFirst().orElseThrow(() -> new AssertionError(
                                "Missing outbox timestamp column " + table + "." + column));
                assertThat(actual.dataType()).isEqualToIgnoringCase("datetime");
                assertThat(actual.precision()).isEqualTo(6);
                assertThat(actual.defaultExpression()).isNotNull();
                assertThat(actual.defaultExpression().replace(" ", "").toLowerCase(Locale.ROOT))
                        .isEqualTo("current_timestamp(6)");
            }
        }
        OutboxDateTimeColumn lease = columns.stream()
                .filter(item -> item.table().equalsIgnoreCase("agent_failure_evidence_outbox")
                        && item.column().equalsIgnoreCase("lease_until"))
                .findFirst().orElseThrow(() -> new AssertionError("Missing failure outbox lease_until"));
        assertThat(lease.dataType()).isEqualToIgnoringCase("datetime");
        assertThat(lease.precision()).isEqualTo(6);
        assertThat(lease.defaultExpression()).isNull();
    }

    private static void assertMySql84(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        String version = connection.getMetaData().getDatabaseProductVersion();
        assertThat(product).isEqualToIgnoringCase("MySQL");
        assertThat(version).startsWith("8.4");
    }

    private static AdminEndpoint parseAdminEndpoint(String url) {
        Matcher matcher = LOOPBACK_ADMIN_URL.matcher(url);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Admin JDBC URL must be a loopback MySQL server URL without a schema path");
        }
        String rawPort = matcher.group(2);
        if (rawPort != null && (Integer.parseInt(rawPort) < 1 || Integer.parseInt(rawPort) > 65_535)) {
            throw new IllegalArgumentException("Admin JDBC URL port is out of range");
        }
        String query = matcher.group(3);
        if (query != null) {
            for (String parameter : query.split("&")) {
                String name = parameter.split("=", 2)[0].toLowerCase(Locale.ROOT);
                if (name.equals("user") || name.equals("password") || name.equals("passwd")) {
                    throw new IllegalArgumentException("Admin JDBC URL must not embed credentials");
                }
            }
        }
        String hostPort = matcher.group(1) + (matcher.group(2) == null ? "" : ":" + matcher.group(2));
        return new AdminEndpoint(hostPort, query);
    }

    private static DriverManagerDataSource dataSource(String url, String username, String password) {
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        source.setUrl(url);
        source.setUsername(username);
        source.setPassword(password);
        return source;
    }

    private static DbActionJournal newJournal(DataSource source, Path root) {
        return new DbActionJournal(source, new DataSourceTransactionManager(source),
                new AgentDataPaths(root.toString()));
    }

    private static ActionJournal.Claim claimWhenReleased(DbActionJournal journal, ActionJournalKey key,
                                                          String argumentsHash, CountDownLatch ready,
                                                          CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("claim start timed out");
        return journal.claimEffect(key, "http_post", argumentsHash);
    }

    private static com.miniagent.agent.sandbox.managed.SandboxOperationJournal.Reservation sandboxReserveWhenReleased(
            DbSandboxOperationJournal journal,
            com.miniagent.agent.sandbox.spi.SandboxExecutionRequest request,
            com.miniagent.agent.sandbox.managed.SandboxOperationJournal.ProviderBinding provider,
            CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("sandbox reserve start timed out");
        return journal.reserve(request, provider);
    }

    private static com.miniagent.agent.sandbox.spi.SandboxExecutionRequest sandboxRequest(String purpose, String inputDigest) {
        return sandboxRequest(new com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity("mysql-it-tenant", "mysql-it-owner",
                "session-" + purpose, UUID.randomUUID(), UUID.randomUUID()), inputDigest);
    }

    private static com.miniagent.agent.sandbox.spi.SandboxExecutionRequest sandboxRequest(
            com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity identity, String inputDigest) {
        var limits = new com.miniagent.agent.sandbox.spi.SandboxResourceLimits(
                1_000, 64L * 1024 * 1024, 64L * 1024 * 1024, 4, 30_000, 1024L * 1024);
        var policy = new com.miniagent.agent.sandbox.spi.SandboxExecutionPolicy("mysql-test-policy", "v1",
                java.util.Set.of(com.miniagent.agent.sandbox.spi.SandboxCapability.DISPOSABLE_MICRO_VM,
                        com.miniagent.agent.sandbox.spi.SandboxCapability.NETWORK_ISOLATION),
                java.util.Set.of("python"), java.util.Set.of(), java.util.Set.of(), limits,
                1024L * 1024, 16, false,
                new com.miniagent.agent.sandbox.spi.SandboxEgressPolicy(
                        com.miniagent.agent.sandbox.spi.SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
        return new com.miniagent.agent.sandbox.spi.SandboxExecutionRequest(identity,
                new com.miniagent.agent.sandbox.spi.SandboxInputArtifact("mysql-test-input", inputDigest, 1, 1), policy,
                new com.miniagent.agent.sandbox.spi.SandboxCommand("python",
                        List.of(com.miniagent.agent.sandbox.spi.SandboxCommandArgument.workspacePath("main.py")),
                        "workspace", java.util.Set.of()), limits);
    }

    private static com.miniagent.agent.sandbox.managed.SandboxOperationJournal.ProviderBinding sandboxProviderBinding() {
        return new com.miniagent.agent.sandbox.managed.SandboxOperationJournal.ProviderBinding("mysql-it-local-vm",
                digest("mysql-it-provider-descriptor"), digest("mysql-it-provider-acceptance-evidence"));
    }

    private static AppendOutcome appendWhenReleased(DbActionJournal journal, ActionJournalEntry entry,
                                                     CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("append start timed out");
        try {
            journal.append(entry);
            return new AppendOutcome(true, null);
        } catch (Throwable failure) {
            // Capture the loser so the caller can require the exact stale-CAS
            // failure. Any connection, SQL, or transaction error fails that assertion.
            return new AppendOutcome(false, failure);
        }
    }

    private long connectionId(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             var row = statement.executeQuery("SELECT CONNECTION_ID()")) {
            if (!row.next()) throw new SQLException("No MySQL connection ID");
            return row.getLong(1);
        }
    }

    private void awaitBlockedTransaction(long blockingConnectionId) {
        JdbcTemplate monitor = new JdbcTemplate(firstDataSource);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waits = monitor.queryForObject("SELECT COUNT(*) FROM performance_schema.data_lock_waits w"
                            + " JOIN performance_schema.threads t ON t.THREAD_ID=w.BLOCKING_THREAD_ID"
                            + " WHERE t.PROCESSLIST_ID=?", Integer.class, blockingConnectionId);
            if (waits != null && waits > 0) return;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        throw new AssertionError("No MySQL row lock wait observed for blocker " + blockingConnectionId);
    }

    private int countEvidence(ActionJournalKey operation, ActionJournalKey effect) {
        return new JdbcTemplate(firstDataSource).queryForObject(
                "SELECT COUNT(*) FROM agent_action_effect_observation WHERE receipt_key_digest=? AND effect_key_digest=?",
                Integer.class, receiptId(operation), receiptId(effect));
    }

    private static ActionJournalEntry fileTerminal(ActionJournalKey key, String hash, int attempt) {
        return fileResult(key, "write_file", hash, attempt, ActionExecutionStatus.SUCCEEDED);
    }

    private static ActionJournalEntry fileResult(ActionJournalKey key, String tool, String hash, int attempt,
                                                  ActionExecutionStatus status) {
        return new ActionJournalEntry(key, tool, hash, status,
                attempt, System.currentTimeMillis(), status == ActionExecutionStatus.UNKNOWN ? "OUTCOME_UNKNOWN" : "",
                "", digest("file-result"));
    }

    private static ActionEffectEvidence evidence(ActionJournalKey operation, int operationAttempt,
                                                  ActionJournalKey effect, int effectAttempt, boolean post) {
        return evidenceForTarget(operation, operationAttempt, effect, effectAttempt, post,
                digest("mysql-target-" + receiptId(operation)));
    }

    private static ActionEffectEvidence evidenceForTarget(ActionJournalKey operation, int operationAttempt,
                                                            ActionJournalKey effect, int effectAttempt,
                                                            boolean post, String target) {
        String intent = digest("mysql-intent"), nonce = "mysql_observation_nonce_123456", observer = "mysql_observer";
        EffectObserver.Snapshot before = observation(intent, nonce, observer, target, 1);
        EffectObserver.Snapshot after = post ? observation(intent, nonce, observer, target, 2) : null;
        return new ActionEffectEvidence(operation, operationAttempt, effect, effectAttempt,
                digest("mysql-scope"), intent, nonce, observer, EffectObserver.Authority.AUTHORITATIVE,
                before, after, post ? EffectObserver.Outcome.APPLIED : EffectObserver.Outcome.INDETERMINATE,
                post ? "EXPECTED_POSTCONDITION_OBSERVED" : "PREPARED", true, post);
    }

    private static EffectObserver.Snapshot observation(String intent, String nonce, String observer, String target, long time) {
        return new EffectObserver.Snapshot(observer, "mysql-owner", intent, nonce, digest("mysql-workspace"),
                target, digest("mysql-path-" + target), true, true, "mysql-inode", 17, time,
                digest("mysql-content-" + time), "", time);
    }

    private static boolean prepareWhenReleased(DbActionJournal journal, ActionEffectEvidence evidence,
                                                 CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("target prepare start timed out");
        try {
            journal.recordEffectPre(evidence);
            return true;
        } catch (IllegalStateException occupied) {
            if (!"ACTION_JOURNAL_FILE_TARGET_BUSY".equals(occupied.getMessage())) throw occupied;
            return false;
        }
    }

    private int countReceiptRows(ActionJournalKey key) {
        return new JdbcTemplate(firstDataSource).queryForObject(
                "SELECT COUNT(*) FROM agent_action_receipt WHERE key_digest=?",
                Integer.class, receiptId(key));
    }

    private ActionJournalEntry entry(ActionJournalKey key, String argumentsHash,
                                     ActionExecutionStatus status, int attempt,
                                     String errorCode, String resultDigest) {
        return new ActionJournalEntry(key, "http_post", argumentsHash, status, attempt,
                System.currentTimeMillis(), errorCode, "", resultDigest);
    }

    private ActionJournalKey key(String purpose) {
        return new ActionJournalKey("mysql-it-session-" + UUID.randomUUID(),
                "mysql-it-execution-" + UUID.randomUUID(), "node-" + purpose, "effect-" + UUID.randomUUID());
    }

    private static String receiptId(ActionJournalKey key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : List.of(key.sessionId(), key.planVersion(), key.nodeId(), key.idempotencyKey())) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String env(String name) {
        return System.getenv(name);
    }

    private static String requiredEnv(String name) {
        String value = env(name);
        if (blank(value)) throw new IllegalStateException(name + " is required when " + OPT_IN + "=true");
        return value;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private record AdminEndpoint(String hostPort, String query) {
        String urlFor(String schema) {
            if (!SCHEMA_NAME.matcher(schema).matches()) {
                throw new IllegalArgumentException("Refusing to build JDBC URL for an unvalidated schema");
            }
            return "jdbc:mysql://" + hostPort + "/" + schema + (query == null ? "" : "?" + query);
        }
    }

    private record AppendOutcome(boolean committed, Throwable failure) { }
    private record OutboxDateTimeColumn(String table, String column, String dataType,
                                        int precision, String defaultExpression) { }
}
