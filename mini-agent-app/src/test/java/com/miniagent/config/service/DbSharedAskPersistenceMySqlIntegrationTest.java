package com.miniagent.config.service;

import com.miniagent.agent.permission.AskGrant;
import com.miniagent.agent.tool.RegistrationIdentity;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.config.entity.ChatConversation;
import org.hibernate.cfg.Configuration;
import org.hibernate.cfg.AvailableSettings;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.permission.SharedAskPersistence;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real MySQL 8.4 coverage for cross-instance, one-shot invocation approvals. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DbSharedAskPersistenceMySqlIntegrationTest {
    private static final String OPT_IN = "MINIAGENT_SCHEMA_TEST";
    private static final String ADMIN_URL = "SCHEMA_DB_ADMIN_URL";
    private static final String ADMIN_USERNAME = "SCHEMA_DB_ADMIN_USERNAME";
    private static final String ADMIN_PASSWORD = "SCHEMA_DB_ADMIN_PASSWORD";
    private static final Pattern LOOPBACK_ADMIN_URL = Pattern.compile(
            "(?i)^jdbc:mysql://(localhost|127\\.0\\.0\\.1)(?::([0-9]{1,5}))?/?(?:\\?([^#]*))?$");
    private static final Pattern SCHEMA_NAME = Pattern.compile(
            "miniagent_it_shared_approval_[0-9a-f]{32}");

    private String schemaName;
    private boolean ownsSchema;
    private boolean schemaReady;
    private DataSource adminDataSource;
    private DataSource firstDataSource;
    private DataSource secondDataSource;
    private JdbcTemplate firstJdbc;
    private JdbcTemplate secondJdbc;
    private DbSharedAskPersistence firstPersistence;
    private DbSharedAskPersistence secondPersistence;
    private SessionPermissionStore executionNode;
    private SessionPermissionStore approvalNode;
    private OwnerContext owner;
    private OwnerContext.Scope ownerScope;

    @BeforeEach
    void createOwnedSchemaAndRunCompleteMigrationChain() throws Exception {
        Assumptions.assumeTrue("true".equalsIgnoreCase(env(OPT_IN)),
                "MySQL approval integration requires explicit MINIAGENT_SCHEMA_TEST=true opt-in");

        String adminUrl = requiredEnv(ADMIN_URL);
        String username = requiredEnv(ADMIN_USERNAME);
        String password = requiredEnv(ADMIN_PASSWORD);

        if (schemaReady) { ownerScope = OwnerContext.bind(owner); return; }
        if (ownsSchema) throw new IllegalStateException("Previous test-owned schema cleanup has not completed");

        AdminEndpoint endpoint = parseAdminEndpoint(adminUrl);
        adminDataSource = dataSource(adminUrl, username, password);
        schemaName = "miniagent_it_shared_approval_" + UUID.randomUUID().toString().replace("-", "");
        if (!SCHEMA_NAME.matcher(schemaName).matches()) {
            throw new IllegalStateException("Generated isolated schema name failed validation");
        }

        // Deliberately omit IF NOT EXISTS. Ownership is established only after
        // this exact random CREATE DATABASE statement succeeds.
        try (Connection connection = adminDataSource.getConnection();
             Statement statement = connection.createStatement()) {
            assertMySql84(connection);
            statement.execute("CREATE DATABASE `" + schemaName
                    + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
            ownsSchema = true;
        }

        try {
            String targetUrl = endpoint.urlFor(schemaName);
            firstDataSource = dataSource(targetUrl, username, password);
            secondDataSource = dataSource(targetUrl, username, password);
            Flyway flyway = configureFlyway(firstDataSource);
            flyway.migrate();
            assertAllMigrationsApplied(flyway);
            assertSharedApprovalTable(firstDataSource);

            firstJdbc = new JdbcTemplate(firstDataSource);
            secondJdbc = new JdbcTemplate(secondDataSource);
            Long tenantId = firstJdbc.queryForObject("SELECT id FROM tenants ORDER BY id LIMIT 1", Long.class);
            firstJdbc.update("INSERT INTO users(id,username,password_hash,tenant_id,role,enabled) VALUES(?,?,?,?,?,TRUE)",
                    7L, "approval-fixture", "fixture-hash", tenantId, "USER");
            owner = new OwnerContext(7L, String.valueOf(tenantId));
            firstPersistence = new DbSharedAskPersistence(firstJdbc);
            secondPersistence = new DbSharedAskPersistence(secondJdbc);
            executionNode = new SessionPermissionStore(null, firstPersistence);
            approvalNode = new SessionPermissionStore(null, secondPersistence);
            schemaReady = true;
            ownerScope = OwnerContext.bind(owner);
        } catch (Throwable failure) {
            try {
                dropOwnedSchema();
            } catch (Throwable cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @AfterEach void releaseOwner() { if (ownerScope != null) { ownerScope.close(); ownerScope = null; } }

    @AfterAll
    void dropOnlyTheSchemaCreatedByThisTest() throws SQLException {
        dropOwnedSchema();
    }

    @Test
    void onlyOriginalWaiterConsumesOneApprovalForTheImmutableArgumentDigest() throws Exception {
        String session = sessionId();
        String arguments = "{\"cmd\":\"status\",\"target\":\"owned-test-resource\"}";
        String tool = "exec_command";
        AskGrant issued = executionNode.issueAskGrantUntil(session, tool, arguments,
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity());
        assertThat(issued).isNotNull();
        assertThat(executionNode.attachAskResume(session, issued.token())).isTrue();
        assertThat(approvalNode.attachAskResume(session, issued.token())).isFalse();

        SharedAskPersistence.State pending = firstPersistence.load(session, issued.token()).orElseThrow();
        assertThat(pending.status()).isEqualTo(SharedAskPersistence.Status.PENDING);
        assertThat(pending.waiterToken()).isNotBlank();
        assertThat(pending.live(System.currentTimeMillis())).isTrue();

        // A tool-name mismatch cannot approve the pending invocation.
        assertThat(approvalNode.grantAskTokenForResume(session, issued.token(), "http_post")).isEmpty();
        assertThat(secondPersistence.load(session, issued.token()).orElseThrow().status())
                .isEqualTo(SharedAskPersistence.Status.PENDING);

        // The persisted AskGrant is immutable across a state transition; a caller
        // cannot swap the approved argument digest while reusing the same token.
        AskGrant tampered = new AskGrant(issued.token(), issued.toolName(),
                SessionPermissionStore.argumentDigest(tool, "{\"cmd\":\"delete\"}"),
                issued.expiresAtEpochMillis());
        SharedAskPersistence.State tamperedNext = new SharedAskPersistence.State(tampered,
                SharedAskPersistence.Status.APPROVED, pending.waiterToken(),
                pending.leaseUntilMillis(), pending.version() + 1);
        assertThatThrownBy(() -> firstPersistence.compareAndSet(session, pending, tamperedNext, owner))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid approval transition");
        assertThat(secondPersistence.load(session, issued.token()).orElseThrow().grant())
                .isEqualTo(issued);

        // Two independent approval instances race with the same durable state.
        // Only one may change PENDING to APPROVED and return the bound grant.
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<java.util.Optional<AskGrant>> firstDecision = workers.submit(() -> {
                ready.countDown();
                awaitStart(start);
                return approvalNode.grantAskTokenForResume(session, issued.token(), tool, owner);
            });
            Future<java.util.Optional<AskGrant>> secondDecision = workers.submit(() -> {
                ready.countDown();
                awaitStart(start);
                return new SessionPermissionStore(null,
                        new DbSharedAskPersistence(new JdbcTemplate(secondDataSource)))
                        .grantAskTokenForResume(session, issued.token(), tool, owner);
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<java.util.Optional<AskGrant>> results = List.of(
                    firstDecision.get(20, TimeUnit.SECONDS), secondDecision.get(20, TimeUnit.SECONDS));
            assertThat(results.stream().filter(java.util.Optional::isPresent)).hasSize(1);
            assertThat(results.stream().filter(java.util.Optional::isEmpty)).hasSize(1);
            assertThat(results.stream().filter(java.util.Optional::isPresent).findFirst().orElseThrow().orElseThrow())
                    .isEqualTo(issued);
        }

        SharedAskPersistence.State approved = firstPersistence.load(session, issued.token()).orElseThrow();
        assertThat(approved.status()).isEqualTo(SharedAskPersistence.Status.APPROVED);
        assertThat(approved.version()).isEqualTo(pending.version() + 1);
        assertThat(approved.grant().argumentsDigest())
                .isEqualTo(SessionPermissionStore.argumentDigest(tool, arguments))
                .isNotEqualTo(SessionPermissionStore.argumentDigest(tool, "{\"cmd\":\"delete\"}"));

        // Database approval is not execution authority on a second/restarted node.
        SessionPermissionStore restartedNode = new SessionPermissionStore(null,
                new DbSharedAskPersistence(new JdbcTemplate(secondDataSource)));
        assertThat(restartedNode.awaitAskApproval(session, issued.token(), 20)).isEmpty();

        assertThat(executionNode.awaitAskApproval(session, issued.token(), 2000))
                .contains(issued.withDecisionSource(SharedAskPersistence.DecisionSource.HUMAN));
        assertThat(firstPersistence.load(session, issued.token()).orElseThrow().status())
                .isEqualTo(SharedAskPersistence.Status.CONSUMED);
        assertThat(executionNode.awaitAskApproval(session, issued.token(), 20)).isEmpty();
        assertThat(approvalNode.grantAskTokenForResume(session, issued.token(), tool)).isEmpty();
        assertThat(countRows(session, issued.token())).isEqualTo(1);
    }

    @Test
    void anotherInstanceRevocationCannotBeApprovedOrConsumedLater() throws Exception {
        String session = sessionId();
        AskGrant issued = executionNode.issueAskGrantUntil(session, "http_post", "{\"body\":\"owned\"}",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity());
        assertThat(executionNode.attachAskResume(session, issued.token())).isTrue();

        assertThat(approvalNode.denyAskToken(session, issued.token(), "http_post")).isTrue();
        assertThat(executionNode.awaitAskApproval(session, issued.token(), 100)).isEmpty();
        assertThat(approvalNode.grantAskTokenForResume(session, issued.token(), "http_post")).isEmpty();
        assertThat(firstPersistence.load(session, issued.token()).orElseThrow().status())
                .isEqualTo(SharedAskPersistence.Status.DENIED);
    }

    @Test
    void expiredGrantAndWaiterLeaseCannotBeApprovedOrInheritedAfterRestart() throws Exception {
        String session = sessionId();
        AskGrant issued = executionNode.issueAskGrantUntil(session, "exec_command", "{\"cmd\":\"status\"}",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity());
        assertThat(executionNode.attachAskResume(session, issued.token())).isTrue();

        // Simulate expiry only for this newly generated token inside the test-owned
        // schema. The ordinary application's/shared database is never addressed.
        int expired = firstJdbc.update("UPDATE agent_invocation_approvals SET expires_at_ms = ?"
                        + " WHERE session_id = ? AND grant_token = ? AND ask_status = 'PENDING'",
                System.currentTimeMillis() - 1, session, issued.token());
        assertThat(expired).isEqualTo(1);

        assertThat(approvalNode.grantAskTokenForResume(session, issued.token(), "exec_command")).isEmpty();
        SessionPermissionStore restartedNode = new SessionPermissionStore(null,
                new DbSharedAskPersistence(new JdbcTemplate(secondDataSource)));
        assertThat(restartedNode.awaitAskApproval(session, issued.token(), 50)).isEmpty();
        assertThat(firstPersistence.load(session, issued.token()).orElseThrow().status())
                .isEqualTo(SharedAskPersistence.Status.PENDING);

        // The original waiter lease is no longer live, but the old waiter token
        // remains as a tombstone. Neither a new process nor another replica adopts it.
        int expiredLease = secondJdbc.update("UPDATE agent_invocation_approvals SET lease_until_ms = ?"
                        + " WHERE session_id = ? AND grant_token = ? AND waiter_token IS NOT NULL",
                System.currentTimeMillis() - 1, session, issued.token());
        assertThat(expiredLease).isEqualTo(1);
        assertThat(restartedNode.attachAskResume(session, issued.token())).isFalse();
        assertThat(approvalNode.grantAskTokenForResume(session, issued.token(), "exec_command")).isEmpty();
        assertThat(firstPersistence.load(session, issued.token()).orElseThrow().status())
                .isEqualTo(SharedAskPersistence.Status.PENDING);
    }

    @Test
    void concurrentCompareAndSetApproversProduceOneVersionTransition() throws Exception {
        String session = sessionId();
        AskGrant issued = executionNode.issueAskGrantUntil(session, "http_post", "{\"value\":1}",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity());
        assertThat(executionNode.attachAskResume(session, issued.token())).isTrue();
        SharedAskPersistence.State expected = firstPersistence.load(session, issued.token()).orElseThrow();
        SharedAskPersistence.State next = expected.next(SharedAskPersistence.Status.APPROVED,
                expected.waiterToken(), expected.leaseUntilMillis(), SharedAskPersistence.DecisionSource.HUMAN);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<Boolean> firstCas = workers.submit(() -> casWhenReleased(
                    firstPersistence, session, expected, next, ready, start));
            Future<Boolean> secondCas = workers.submit(() -> casWhenReleased(
                    secondPersistence, session, expected, next, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(firstCas.get(20, TimeUnit.SECONDS), secondCas.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }

        SharedAskPersistence.State persisted = firstPersistence.load(session, issued.token()).orElseThrow();
        assertThat(persisted.status()).isEqualTo(SharedAskPersistence.Status.APPROVED);
        assertThat(persisted.version()).isEqualTo(expected.version() + 1);
        assertThat(persisted.grant()).isEqualTo(issued);
    }

    @Test
    void standingApprovalIsOwnerBoundAndRevocationFencesOlderPendingRequest() {
        String session = sessionId();
        RegistrationIdentity identity = identity();
        AskGrant first = executionNode.issueAskGrantUntil(session, "file_write", "{\"n\":1}",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity, owner);
        assertThat(executionNode.attachAskResume(session, first.token(), owner)).isTrue();
        assertThat(secondPersistence.approveWithStanding(session, first.token(), "file_write", owner)).isPresent();
        assertThat(firstPersistence.hasStanding(session, "file_write", identity, owner)).isTrue();
        assertThat(firstPersistence.hasStanding(session, "file_write", identity(), owner)).isFalse();

        AskGrant older = executionNode.issueAskGrantUntil(session, "file_write", "{\"n\":2}",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity, owner);
        assertThat(executionNode.attachAskResume(session, older.token(), owner)).isTrue();
        assertThat(secondPersistence.revokeStanding(session, "file_write", owner)).isTrue();
        assertThat(firstPersistence.approveWithStanding(session, older.token(), "file_write", owner)).isEmpty();
        assertThat(firstPersistence.hasStanding(session, "file_write", identity, owner)).isFalse();
        assertThatThrownBy(() -> firstPersistence.hasStanding(session, "file_write", identity,
                new OwnerContext(owner.userId() + 1, owner.tenantId())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("OWNER_MISMATCH");
    }

    @Test
    void sessionErasureRollsBackWithItsCallerAndDeletedSessionCannotRecreateApproval() {
        String session = sessionId();
        RegistrationIdentity identity = identity();
        AskGrant issued = executionNode.issueAskGrantUntil(session, "file_write", "{}",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity, owner);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(firstDataSource));
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            assertThat(firstPersistence.eraseSession(session, owner)).isTrue();
            throw new IllegalStateException("rollback fixture");
        })).hasMessage("rollback fixture");
        assertThat(firstPersistence.load(session, issued.token(), owner)).isPresent();
        tx.executeWithoutResult(status -> {
            assertThat(firstPersistence.eraseSession(session, owner)).isTrue();
            assertThat(firstJdbc.update("UPDATE chat_conversations SET deleted=TRUE WHERE id=? AND user_id=?",
                    session, owner.userId())).isEqualTo(1);
        });
        assertThat(firstPersistence.load(session, issued.token())).isEmpty();
        assertThatThrownBy(() -> executionNode.issueAskGrantUntil(session, "file_write", "{}",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity, owner))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("OWNER_MISMATCH");
        Boolean erasedAgain = tx.execute(status -> firstPersistence.eraseSession(session, owner));
        assertThat(erasedAgain).isFalse();
    }

    @Test
    void staleHibernateEntityCannotRestoreConversationAfterConcurrentDeletion() {
        String session = sessionId();
        var configuration = new Configuration().addAnnotatedClass(ChatConversation.class);
        configuration.getProperties().put(AvailableSettings.JAKARTA_NON_JTA_DATASOURCE, firstDataSource);
        try (var factory = configuration.buildSessionFactory();
             var stale = factory.createEntityManager(); var deleter = factory.createEntityManager()) {
            stale.getTransaction().begin();
            ChatConversation old = stale.find(ChatConversation.class, session);
            assertThat(old).isNotNull();
            deleter.getTransaction().begin();
            ChatConversation current = deleter.find(ChatConversation.class, session);
            current.setDeleted(true);
            deleter.getTransaction().commit();
            old.setTitle("stale update");
            assertThatThrownBy(stale::flush).isInstanceOf(jakarta.persistence.OptimisticLockException.class);
            if (stale.getTransaction().isActive()) stale.getTransaction().rollback();
        }
        assertThat(firstJdbc.queryForObject("SELECT deleted FROM chat_conversations WHERE id=?", Boolean.class, session)).isTrue();
    }

    @Test
    void concurrentInitialApprovalsSerializeGateCreationWithoutDeadlock() throws Exception {
        String firstSession = sessionId(), secondSession = sessionId();
        firstJdbc.update("DELETE FROM memory_subject_erasure WHERE tenant_id=? AND user_id=?", owner.tenantId(), owner.userId());
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<Boolean> first = workers.submit(() -> insertWhenReleased(firstPersistence, firstSession, ready, start));
            Future<Boolean> second = workers.submit(() -> insertWhenReleased(secondPersistence, secondSession, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(first.get(20, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(20, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(firstJdbc.queryForObject("SELECT COUNT(*) FROM memory_subject_erasure WHERE tenant_id=? AND user_id=?",
                Integer.class, owner.tenantId(), owner.userId())).isEqualTo(1);
    }

    @Test
    void disabledOwnersCannotAuthorizeButCanTakeErasureGate() {
        String session = sessionId();
        try {
            firstJdbc.update("UPDATE users SET enabled=FALSE WHERE id=?", owner.userId());
            assertThatThrownBy(() -> firstPersistence.insert(session, pendingGrant(), owner))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("OWNER_DISABLED");
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(firstDataSource));
            assertThat(tx.execute(status -> SubjectErasureGate.lock(firstJdbc, owner.tenantId(), owner.userId())).enabled()).isFalse();
            firstJdbc.update("UPDATE users SET enabled=TRUE WHERE id=?", owner.userId());
            firstJdbc.update("UPDATE tenants SET enabled=FALSE WHERE id=?", Long.parseLong(owner.tenantId()));
            assertThatThrownBy(() -> firstPersistence.insert(session, pendingGrant(), owner))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("OWNER_DISABLED");
            assertThat(tx.execute(status -> SubjectErasureGate.lock(firstJdbc, owner.tenantId(), owner.userId())).enabled()).isFalse();
        } finally {
            firstJdbc.update("UPDATE users SET enabled=TRUE WHERE id=?", owner.userId());
            firstJdbc.update("UPDATE tenants SET enabled=TRUE WHERE id=?", Long.parseLong(owner.tenantId()));
        }
    }

    @Test
    void erasureGateCommitPreventsConcurrentApprovalCreation() throws Exception {
        String session = sessionId();
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1), started = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(firstDataSource));
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<?> erasure = workers.submit(() -> tx.executeWithoutResult(status -> {
                SubjectErasureGate.lock(firstJdbc, owner.tenantId(), owner.userId());
                firstJdbc.update("UPDATE memory_subject_erasure SET status='PENDING_LOCAL' WHERE tenant_id=? AND user_id=?",
                        owner.tenantId(), owner.userId());
                locked.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Boolean> approval = workers.submit(() -> {
                started.countDown();
                return secondPersistence.insert(session, pendingGrant(), owner);
            });
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            erasure.get(20, TimeUnit.SECONDS);
            assertThatThrownBy(() -> approval.get(20, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("APPROVAL_OWNER_ERASED");
            assertThat(countRowsForSession(session)).isZero();
        } finally {
            release.countDown();
            firstJdbc.update("UPDATE memory_subject_erasure SET status='ACTIVE' WHERE tenant_id=? AND user_id=?",
                    owner.tenantId(), owner.userId());
        }
    }

    private int countRowsForSession(String session) {
        Integer count = firstJdbc.queryForObject("SELECT COUNT(*) FROM agent_invocation_approvals WHERE session_id=?",
                Integer.class, session);
        return count == null ? 0 : count;
    }

    private boolean insertWhenReleased(DbSharedAskPersistence persistence, String session,
                                       CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        awaitStart(start);
        return persistence.insert(session, pendingGrant(), owner);
    }

    private static SharedAskPersistence.State pendingGrant() {
        AskGrant grant = new AskGrant(UUID.randomUUID().toString(), "file_write", "digest",
                System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2), identity());
        return new SharedAskPersistence.State(grant, SharedAskPersistence.Status.PENDING, null, 0, 0);
    }

    private void dropOwnedSchema() throws SQLException {
        if (!ownsSchema) return;
        if (schemaName == null || !SCHEMA_NAME.matcher(schemaName).matches()) {
            throw new IllegalStateException("Refusing to drop an unvalidated schema name");
        }
        try (Connection connection = adminDataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE `" + schemaName + "`");
            ownsSchema = false;
        }
    }

    private static Flyway configureFlyway(DataSource target) {
        Properties publicMigrationSettings = loadPublicFlywayProperties();
        String rawLocations = publicMigrationSettings.getProperty("spring.flyway.locations");
        if (blank(rawLocations)) throw new IllegalStateException("Public Flyway locations are not configured");
        String[] locations = Arrays.stream(rawLocations.split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).toArray(String[]::new);
        if (locations.length == 0) throw new IllegalStateException("Public Flyway locations are empty");
        boolean cleanDisabled = Boolean.parseBoolean(
                publicMigrationSettings.getProperty("spring.flyway.clean-disabled", "true"));
        if (!cleanDisabled) throw new IllegalStateException("Flyway clean must remain disabled");

        var configuration = Flyway.configure().dataSource(target).locations(locations)
                .cleanDisabled(true);
        applyBoolean(publicMigrationSettings, "spring.flyway.baseline-on-migrate",
                configuration::baselineOnMigrate);
        applyBoolean(publicMigrationSettings, "spring.flyway.out-of-order", configuration::outOfOrder);
        applyBoolean(publicMigrationSettings, "spring.flyway.validate-on-migrate",
                configuration::validateOnMigrate);
        return configuration.load();
    }

    private static Properties loadPublicFlywayProperties() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties all = yaml.getObject();
        if (all == null) throw new IllegalStateException("Unable to load public Flyway settings");
        Properties migration = new Properties();
        for (String property : List.of("locations", "baseline-on-migrate", "out-of-order",
                "validate-on-migrate", "clean-disabled")) {
            String value = all.getProperty("spring.flyway." + property);
            if (value != null) migration.setProperty("spring.flyway." + property, value);
        }
        // Datasource URLs, usernames/passwords, imported config, and model secrets
        // are not copied into Flyway's configuration.
        return migration;
    }

    private static void applyBoolean(Properties properties, String key,
                                     java.util.function.Consumer<Boolean> setter) {
        String value = properties.getProperty(key);
        if (value != null) setter.accept(Boolean.parseBoolean(value));
    }

    private static void assertAllMigrationsApplied(Flyway flyway) {
        MigrationInfo current = flyway.info().current();
        MigrationVersion latestResolved = Arrays.stream(flyway.info().all())
                .map(MigrationInfo::getVersion).filter(java.util.Objects::nonNull)
                .max(MigrationVersion::compareTo)
                .orElseThrow(() -> new AssertionError("No Flyway migrations were resolved"));
        assertThat(current).isNotNull();
        assertThat(current.getVersion()).isEqualTo(latestResolved);
        assertThat(flyway.info().pending()).isEmpty();
    }

    private static void assertSharedApprovalTable(DataSource target) {
        Boolean exists = new JdbcTemplate(target).queryForObject(
                "SELECT COUNT(*) > 0 FROM information_schema.tables"
                        + " WHERE table_schema = DATABASE() AND table_name = ?",
                Boolean.class, "agent_invocation_approvals");
        assertThat(exists).isTrue();
    }

    private static void assertMySql84(Connection connection) throws SQLException {
        assertThat(connection.getMetaData().getDatabaseProductName()).isEqualToIgnoringCase("MySQL");
        assertThat(connection.getMetaData().getDatabaseProductVersion()).startsWith("8.4");
    }

    private static AdminEndpoint parseAdminEndpoint(String url) {
        Matcher matcher = LOOPBACK_ADMIN_URL.matcher(url);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    "Admin JDBC URL must be a loopback MySQL server URL without a schema path");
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

    private int countRows(String session, String token) {
        return firstJdbc.queryForObject("SELECT COUNT(*) FROM agent_invocation_approvals"
                        + " WHERE session_id = ? AND grant_token = ?",
                Integer.class, session, token);
    }

    private Boolean casWhenReleased(DbSharedAskPersistence persistence, String session,
                                           SharedAskPersistence.State expected,
                                           SharedAskPersistence.State next,
                                           CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        awaitStart(start);
        return persistence.compareAndSet(session, expected, next, owner);
    }

    private static void awaitStart(CountDownLatch start) throws InterruptedException {
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Approval race start timed out");
        }
    }

    private static RegistrationIdentity identity() {
        return new RegistrationIdentity(UUID.randomUUID().toString(), UUID.randomUUID().toString());
    }

    private String sessionId() {
        String session = "mysql-it-approval-session-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        firstJdbc.update("INSERT INTO chat_conversations(id,user_id,created_at,updated_at,deleted) VALUES(?,?,?,?,FALSE)",
                session, owner.userId(), now, now);
        return session;
    }

    private static String env(String name) { return System.getenv(name); }
    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private static String requiredEnv(String name) {
        String value = env(name);
        if (blank(value)) throw new IllegalStateException(name + " is required when " + OPT_IN + "=true");
        return value;
    }

    private record AdminEndpoint(String hostPort, String query) {
        String urlFor(String schema) {
            if (!SCHEMA_NAME.matcher(schema).matches()) {
                throw new IllegalArgumentException("Refusing to build JDBC URL for an unvalidated schema");
            }
            return "jdbc:mysql://" + hostPort + "/" + schema + (query == null ? "" : "?" + query);
        }
    }
}
