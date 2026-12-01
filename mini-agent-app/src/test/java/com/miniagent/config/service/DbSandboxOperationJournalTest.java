package com.miniagent.config.service;

import com.miniagent.agent.sandbox.managed.SandboxOperationJournal;
import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.migration.V59__SandboxOperationJournal;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DbSandboxOperationJournalTest {
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SandboxPlatform PLATFORM = SandboxPlatform.detectCurrent();
    private DataSource dataSource;
    private DataSourceTransactionManager transactions;
    private JdbcTemplate jdbc;
    private DbSandboxOperationJournal journal;
    private SandboxProviderDescriptor descriptor;
    private SandboxPlatformAcceptanceEvidence acceptance;
    private SandboxOperationJournal.ProviderBinding binding;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = database("sandbox-journal-" + UUID.randomUUID());
        try (Connection connection = dataSource.getConnection()) {
            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V59__SandboxOperationJournal().migrate(context);
        }
        transactions = new DataSourceTransactionManager(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        journal = new DbSandboxOperationJournal(dataSource, transactions);
        descriptor = descriptor();
        acceptance = acceptance(descriptor);
        binding = binding(descriptor, acceptance);
    }

    @Test
    void v59CreatesSnapshotAndAppendOnlyEventTables() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES"
                + " WHERE TABLE_NAME IN ('AGENT_SANDBOX_EXECUTION','AGENT_SANDBOX_EXECUTION_EVENT')", Integer.class))
                .isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                + " WHERE TABLE_NAME='AGENT_SANDBOX_EXECUTION'", String.class))
                .contains("PROVIDER_OPERATION_ID", "ENTRY_VERSION", "REQUEST_PAYLOAD_DIGEST");
    }

    @Test
    void concurrentReservationsHaveExactlyOneWinnerAndOneInitialEvent() throws Exception {
        var second = new DbSandboxOperationJournal(dataSource, transactions);
        SandboxExecutionRequest request = request("same-reservation", "a".repeat(64));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> reserveWhenReleased(journal, request, ready, start));
            var other = workers.submit(() -> reserveWhenReleased(second, request, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), other.get(10, TimeUnit.SECONDS)))
                    .extracting(SandboxOperationJournal.Reservation::newlyReserved)
                    .containsExactlyInAnyOrder(true, false);
        }
        String digest = DbSandboxOperationJournal.executionDigest(request.identity());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution WHERE execution_digest=?",
                Integer.class, digest)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution_event WHERE execution_digest=?",
                Integer.class, digest)).isEqualTo(1);
    }

    @Test
    void idempotencyRejectsDifferentRequestAndTrustPins() {
        SandboxExecutionRequest original = request("pin-conflict", "a".repeat(64));
        journal.reserve(original, binding);

        assertThatThrownBy(() -> journal.reserve(request(original.identity(), "b".repeat(64)), binding))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_IDEMPOTENCY_REQUEST_OR_TRUST_CONFLICT");
        var changedPin = new SandboxOperationJournal.ProviderBinding(binding.providerId(),
                binding.descriptorSha256(), "c".repeat(64));
        assertThatThrownBy(() -> journal.reserve(original, changedPin))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_IDEMPOTENCY_REQUEST_OR_TRUST_CONFLICT");
        var otherOwner = new SandboxExecutionIdentity(original.identity().tenantId(), "different-owner", "session-1",
                original.identity().executionId(), original.identity().idempotencyKey());
        assertThatThrownBy(() -> journal.reserve(request(otherOwner, original.input().sha256()), binding))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_IDEMPOTENCY_REQUEST_OR_TRUST_CONFLICT");
        assertThat(journal.find(original.identity()).orElseThrow().version()).isZero();
    }

    @Test
    void dispatchIntentSurvivesAnOuterTransactionRollback() {
        SandboxExecutionRequest request = request("requires-new", "a".repeat(64));
        new TransactionTemplate(transactions).executeWithoutResult(outer -> {
            jdbc.queryForObject("SELECT 1", Integer.class);
            var reserved = journal.reserve(request, binding).entry();
            journal.markDispatchIntent(reserved);
            outer.setRollbackOnly();
        });

        var recovered = journal.find(request.identity()).orElseThrow();
        assertThat(recovered.state()).isEqualTo(SandboxOperationJournal.State.DISPATCH_INTENT);
        assertThat(recovered.version()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution_event WHERE execution_digest=?",
                Integer.class, DbSandboxOperationJournal.executionDigest(request.identity()))).isEqualTo(2);
    }

    @Test
    void staleCompareAndSetIsRejectedAndUncertainSubmissionCannotBeRedispatched() {
        SandboxExecutionRequest request = request("unknown-no-replay", "a".repeat(64));
        var reserved = journal.reserve(request, binding).entry();
        var dispatch = journal.markDispatchIntent(reserved);
        var unknown = journal.recordSubmission(dispatch, new SandboxSubmission(
                SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH, null, NOW, null));

        assertThat(unknown.state()).isEqualTo(SandboxOperationJournal.State.UNKNOWN);
        assertThatThrownBy(() -> journal.markDispatchIntent(reserved))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_JOURNAL_STALE_VERSION");
        assertThatThrownBy(() -> journal.markDispatchIntent(unknown))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_DISPATCH_INTENT_ALREADY_USED");
        assertThat(journal.find(request.identity()).orElseThrow().version()).isEqualTo(2);
    }

    @Test
    void submissionAcceptanceAndUnsignedRejectionNeverGrantCompletion() {
        SandboxExecutionRequest acceptedRequest = request("accepted-unverified", "a".repeat(64));
        var dispatch = journal.markDispatchIntent(journal.reserve(acceptedRequest, binding).entry());
        var submitted = journal.recordSubmission(dispatch, new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED,
                operation(acceptedRequest, "accepted-operation"), NOW, null));
        assertThat(submitted.state()).isEqualTo(SandboxOperationJournal.State.SUBMITTED);
        assertThat(submitted.definitive()).isFalse();
        assertThat(journal.find(acceptedRequest.identity()).orElseThrow()).isEqualTo(submitted);

        SandboxExecutionRequest rejectedRequest = request("rejected-unverified", "a".repeat(64));
        var secondDispatch = journal.markDispatchIntent(journal.reserve(rejectedRequest, binding).entry());
        var rejected = journal.recordSubmission(secondDispatch, new SandboxSubmission(
                SandboxSubmission.Disposition.REJECTED_BEFORE_DISPATCH, null, NOW, "unsigned-rejection"));
        assertThat(rejected.state()).isEqualTo(SandboxOperationJournal.State.UNKNOWN);
        assertThat(rejected.definitive()).isFalse();
        assertThatThrownBy(() -> journal.recordSubmission(rejected, new SandboxSubmission(
                SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH, null, NOW, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_SUBMISSION_ALREADY_RECORDED");
    }

    @Test
    void eventAppendFailureRollsBackItsSnapshotTransition() {
        SandboxExecutionRequest request = request("event-atomicity", "a".repeat(64));
        var reserved = journal.reserve(request, binding).entry();
        jdbc.execute("ALTER TABLE agent_sandbox_execution_event ADD CONSTRAINT ck_test_dispatch_event"
                + " CHECK (event_type<>'DISPATCH_INTENT')");

        assertThatThrownBy(() -> journal.markDispatchIntent(reserved)).isInstanceOf(RuntimeException.class);
        assertThat(journal.find(request.identity()).orElseThrow()).isEqualTo(reserved);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution_event WHERE execution_digest=?",
                Integer.class, DbSandboxOperationJournal.executionDigest(request.identity()))).isEqualTo(1);
    }

    @Test
    void cancellationIntentIsIdempotentForItsCurrentVersionAndBlocksDispatch() {
        SandboxExecutionRequest request = request("cancel-before-dispatch", "a".repeat(64));
        var reserved = journal.reserve(request, binding).entry();
        var cancelled = journal.requestCancellation(reserved);
        var repeated = journal.requestCancellation(cancelled);

        assertThat(repeated).isEqualTo(cancelled);
        assertThat(repeated.version()).isEqualTo(1);
        assertThatThrownBy(() -> journal.markDispatchIntent(cancelled))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_DISPATCH_INTENT_ALREADY_USED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution_event WHERE execution_digest=?",
                Integer.class, DbSandboxOperationJournal.executionDigest(request.identity()))).isEqualTo(2);
    }

    @Test
    void oversizedCanonicalJsonRequestIsRejectedBeforeReservation() {
        SandboxExecutionRequest ordinary = request("oversized-json", "a".repeat(64));
        List<SandboxCommandArgument> escaped = new ArrayList<>();
        String quoteHeavyPath = "\"".repeat(1024);
        for (int index = 0; index < 600; index++) escaped.add(SandboxCommandArgument.workspacePath(quoteHeavyPath));
        SandboxExecutionRequest oversized = new SandboxExecutionRequest(ordinary.identity(), ordinary.input(), ordinary.policy(),
                new SandboxCommand("python", escaped, "workspace", Set.of()), ordinary.requestedLimits());

        assertThat(oversized.requestDigest()).hasSize(64); // Its canonical binary form remains bounded.
        assertThatThrownBy(() -> journal.reserve(oversized, binding))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_JOURNAL_PAYLOAD_TOO_LARGE");
        assertThat(journal.find(ordinary.identity())).isEmpty();
    }

    @Test
    void oversizedStoredSubmissionAndObservationFailClosedBeforeJsonParsing() {
        SandboxExecutionRequest request = request("stored-response-limit", "a".repeat(64));
        journal.reserve(request, binding);
        String oversizedJson = " ".repeat(DbSandboxOperationJournal.MAX_RESPONSE_BYTES) + "null";
        String digest = DbSandboxOperationJournal.executionDigest(request.identity());
        jdbc.update("UPDATE agent_sandbox_execution SET submission_json=? WHERE execution_digest=?", oversizedJson, digest);
        assertThatThrownBy(() -> journal.find(request.identity()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_JOURNAL_STORED_PAYLOAD_INVALID");
        jdbc.update("UPDATE agent_sandbox_execution SET submission_json=NULL,observation_json=? WHERE execution_digest=?",
                oversizedJson, digest);
        assertThatThrownBy(() -> journal.find(request.identity()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_JOURNAL_STORED_PAYLOAD_INVALID");
    }

    @Test
    void payloadIntegrityAndCanonicalRequestBindingAreBothCheckedOnReload() {
        SandboxExecutionRequest request = request("payload-corruption", "a".repeat(64));
        journal.reserve(request, binding);
        String key = DbSandboxOperationJournal.executionDigest(request.identity());
        String original = jdbc.queryForObject("SELECT request_payload FROM agent_sandbox_execution WHERE execution_digest=?",
                String.class, key);
        String changed = original.replace("a".repeat(64), "c".repeat(64));
        jdbc.update("UPDATE agent_sandbox_execution SET request_payload=? WHERE execution_digest=?", changed, key);
        assertThatThrownBy(() -> journal.find(request.identity()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_REQUEST_PAYLOAD_DIGEST_MISMATCH");
        jdbc.update("UPDATE agent_sandbox_execution SET request_payload_digest=? WHERE execution_digest=?",
                SandboxCanonicalizer.sha256(changed.getBytes(StandardCharsets.UTF_8)), key);
        assertThatThrownBy(() -> journal.find(request.identity()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_REQUEST_BINDING_MISMATCH");
    }

    @Test
    void verifiedObservationCanRecoverReservedAndUnknownWithoutTrustingTransportTimestamp() {
        SandboxExecutionRequest request = request("observe-recovery", "a".repeat(64));
        var reserved = journal.reserve(request, binding).entry();
        var provider = new FakeProvider(descriptor);
        var registry = registry(provider, descriptor, acceptance);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.UNKNOWN,
                request.identity(), null, NOW, null);

        var unknown = journal.recordObservation(reserved, registry.observeVerified(request));
        assertThat(unknown.state()).isEqualTo(SandboxOperationJournal.State.UNKNOWN);
        assertThat(unknown.definitive()).isFalse();

        var operation = operation(request, "recovered-operation");
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.RUNNING,
                request.identity(), operation, NOW, null);
        var running = journal.recordObservation(unknown, registry.observeVerified(request));
        assertThat(running.state()).isEqualTo(SandboxOperationJournal.State.RUNNING);
        assertThat(running.providerOperationId()).isEqualTo("recovered-operation");
        assertThat(running.observation().observedAt()).isEqualTo(unknown.observation().observedAt());
    }

    @Test
    void verifiedObservationRejectsRequestTrustAndOperationPinMismatchesAtomically() {
        SandboxExecutionRequest request = request("verified-pins", "a".repeat(64));
        var reserved = journal.reserve(request, binding).entry();
        var provider = new FakeProvider(descriptor);
        var registry = registry(provider, descriptor, acceptance);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.UNKNOWN,
                request.identity(), null, NOW, null);
        var wrongRequest = request(request.identity(), "b".repeat(64));
        var wrongRequestVerified = registry.observeVerified(wrongRequest);
        assertThatThrownBy(() -> journal.recordObservation(reserved, wrongRequestVerified))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_OBSERVATION_TRUST_PIN_MISMATCH");

        List<SandboxOperationJournal.ProviderBinding> wrongPins = List.of(
                new SandboxOperationJournal.ProviderBinding(binding.providerId(), "d".repeat(64), binding.acceptanceEvidenceSha256()),
                new SandboxOperationJournal.ProviderBinding(binding.providerId(), binding.descriptorSha256(), "e".repeat(64)),
                new SandboxOperationJournal.ProviderBinding("different-provider", binding.descriptorSha256(), binding.acceptanceEvidenceSha256()));
        for (var pin : wrongPins) {
            var wrongPinEntry = journal.reserve(request("different-execution", "a".repeat(64)), pin).entry();
            assertThatThrownBy(() -> journal.recordObservation(wrongPinEntry, registry.observeVerified(wrongPinEntry.request())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("SANDBOX_OBSERVATION_TRUST_PIN_MISMATCH");
        }

        var operation = operation(request, "first-operation");
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.RUNNING,
                request.identity(), operation, NOW, null);
        var first = journal.recordObservation(reserved, registry.observeVerified(request));
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.UNKNOWN,
                request.identity(), null, NOW, null);
        var uncertain = journal.recordObservation(first, registry.observeVerified(request));
        assertThat(uncertain.providerOperationId()).isEqualTo("first-operation");
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.RUNNING,
                request.identity(), operation(request, "different-operation"), NOW, null);
        var latest = journal.find(request.identity()).orElseThrow();
        assertThatThrownBy(() -> journal.recordObservation(latest, registry.observeVerified(request)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SANDBOX_OBSERVATION_OPERATION_MISMATCH");
        assertThat(journal.find(request.identity()).orElseThrow().version()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sandbox_execution_event WHERE execution_digest=?",
                Integer.class, DbSandboxOperationJournal.executionDigest(request.identity()))).isEqualTo(3);
    }

    @Test
    void staleVersionsCannotCommitAnObservationAfterCancellation() {
        SandboxExecutionRequest request = request("stale-observation", "a".repeat(64));
        var reserved = journal.reserve(request, binding).entry();
        var provider = new FakeProvider(descriptor);
        var registry = registry(provider, descriptor, acceptance);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.UNKNOWN,
                request.identity(), null, NOW, null);
        var verified = registry.observeVerified(request);
        var cancelled = journal.requestCancellation(reserved);

        assertThatThrownBy(() -> journal.recordObservation(reserved, verified))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_JOURNAL_STALE_VERSION");
        assertThat(journal.find(request.identity()).orElseThrow()).isEqualTo(cancelled);
    }

    @Test
    void onlyVerifiedTerminalReceiptClosesAndSurvivesJournalReload() {
        SandboxExecutionRequest request = request("verified-terminal", "a".repeat(64));
        var reserved = journal.reserve(request, binding).entry();
        var provider = new FakeProvider(descriptor);
        var registry = registry(provider, descriptor, acceptance);
        var operation = operation(request, "terminal-operation");
        var receipt = signedSuccessReceipt(request, operation, acceptance);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.UNKNOWN,
                request.identity(), null, NOW.plus(Duration.ofDays(365)), null);
        var unknown = journal.recordObservation(reserved, registry.observeVerified(request));
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.SUCCEEDED,
                request.identity(), operation, NOW, receipt);

        var completed = journal.recordObservation(unknown, registry.observeVerified(request));
        assertThat(completed.state()).isEqualTo(SandboxOperationJournal.State.SUCCEEDED);
        assertThat(completed.definitive()).isTrue();
        var reloaded = new DbSandboxOperationJournal(dataSource, transactions).find(request.identity()).orElseThrow();
        assertThat(reloaded).isEqualTo(completed);
        assertThat(reloaded.observation().receipt().signature()).isEqualTo(receipt.signature());
        assertThatThrownBy(() -> journal.recordObservation(reloaded, registry.observeVerified(request)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SANDBOX_OBSERVATION_STATE_CLOSED");
    }

    private SandboxOperationJournal.Reservation reserveWhenReleased(DbSandboxOperationJournal journal,
                                                                   SandboxExecutionRequest request,
                                                                   CountDownLatch ready,
                                                                   CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start barrier timed out");
        return journal.reserve(request, binding);
    }

    private static DataSource database(String name) {
        return new DriverManagerDataSource("jdbc:h2:mem:" + name + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static SandboxExecutionRequest request(String suffix, String inputDigest) {
        return request(new SandboxExecutionIdentity("tenant-" + suffix, "owner-1", "session-1",
                UUID.randomUUID(), UUID.randomUUID()), inputDigest);
    }

    private static SandboxExecutionRequest request(SandboxExecutionIdentity identity, String inputDigest) {
        SandboxResourceLimits limits = new SandboxResourceLimits(1_000, 64 * 1024 * 1024,
                64 * 1024 * 1024, 4, 30_000, 1024 * 1024);
        Set<SandboxCapability> required = Set.of(SandboxCapability.DISPOSABLE_MICRO_VM,
                SandboxCapability.NETWORK_ISOLATION);
        var policy = new SandboxExecutionPolicy("test-policy", "v1", required,
                Set.of("python"), Set.of(), Set.of(), limits,
                1024 * 1024, 16, false,
                new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
        return new SandboxExecutionRequest(identity, new SandboxInputArtifact("input", inputDigest, 1, 1), policy,
                new SandboxCommand("python", List.of(SandboxCommandArgument.workspacePath("main.py")), "workspace", Set.of()), limits);
    }

    private static SandboxProviderDescriptor descriptor() {
        SandboxResourceLimits maximum = new SandboxResourceLimits(10_000, 1024L * 1024 * 1024,
                1024L * 1024 * 1024, 64, 600_000, 16L * 1024 * 1024);
        return new SandboxProviderDescriptor("local-test-provider", "v1", Set.of(PLATFORM), PLATFORM,
                "local-test-vm", Set.of(SandboxCapability.DISPOSABLE_MICRO_VM,
                SandboxCapability.NETWORK_ISOLATION), maximum);
    }

    private static SandboxPlatformAcceptanceEvidence acceptance(SandboxProviderDescriptor descriptor) {
        var unsigned = new SandboxPlatformAcceptanceEvidence("acceptance-test", descriptor.providerId(),
                descriptor.providerVersion(), SandboxCanonicalizer.descriptorDigest(descriptor), PLATFORM, PLATFORM,
                descriptor.isolationKind(), "b".repeat(64), NOW.minusSeconds(30), NOW.plus(Duration.ofHours(2)),
                "acceptance-test-key", "pending");
        return new SandboxPlatformAcceptanceEvidence(unsigned.evidenceId(), unsigned.providerId(), unsigned.providerVersion(),
                unsigned.descriptorSha256(), unsigned.clientPlatform(), unsigned.runnerPlatform(), unsigned.isolationKind(),
                unsigned.evidenceDigest(), unsigned.issuedAt(), unsigned.expiresAt(), unsigned.signerKeyId(),
                SandboxCanonicalizer.sha256(unsigned.canonicalPayload()));
    }

    private static SandboxOperationJournal.ProviderBinding binding(SandboxProviderDescriptor descriptor,
                                                                   SandboxPlatformAcceptanceEvidence acceptance) {
        return new SandboxOperationJournal.ProviderBinding(descriptor.providerId(),
                SandboxCanonicalizer.descriptorDigest(descriptor), acceptance.signedEvidenceDigest());
    }

    private static SandboxProviderRegistry registry(FakeProvider provider, SandboxProviderDescriptor descriptor,
                                                   SandboxPlatformAcceptanceEvidence acceptance) {
        var signatureVerifier = (SandboxPlatformEvidenceVerifier) (key, payload, signature) ->
                key.equals("acceptance-test-key") && signature.equals(SandboxCanonicalizer.sha256(payload));
        var receiptValidator = new SandboxReceiptValidator((key, payload, signature) ->
                key.equals("receipt-test-key") && signature.equals(SandboxCanonicalizer.sha256(payload)),
                signatureVerifier, new SandboxReceiptValidationPolicy(Set.of(1), Duration.ofHours(2),
                Duration.ofSeconds(2), Duration.ofHours(2)), CLOCK);
        return new SandboxProviderRegistry(descriptor.providerId(), List.of(new SandboxProviderRegistration(provider,
                List.of(acceptance))), signatureVerifier, receiptValidator, CLOCK,
                Duration.ofHours(2), Duration.ofSeconds(2));
    }

    private static SandboxOperationHandle operation(SandboxExecutionRequest request, String id) {
        return new SandboxOperationHandle("local-test-provider", id, request.identity(),
                request.requestDigest(), NOW.minusSeconds(30));
    }

    private static SandboxExecutionReceipt signedSuccessReceipt(SandboxExecutionRequest request,
                                                                SandboxOperationHandle operation,
                                                                SandboxPlatformAcceptanceEvidence acceptance) {
        var unsigned = new SandboxExecutionReceipt(1, operation.providerId(), "v1", operation.operationId(),
                request.identity(), request.requestDigest(), request.input().sha256(), request.policy().digest(),
                acceptance.signedEvidenceDigest(), PLATFORM, PLATFORM, "local-test-vm", "runtime-v1",
                SandboxExecutionState.SUCCEEDED, NOW, NOW.plusMillis(request.policy().receiptValidityMillis()),
                NOW.minusSeconds(30), NOW.minusSeconds(10), NOW.minusSeconds(5), request.requestedLimits(),
                request.requestedLimits(), SandboxCanonicalizer.egressDigest(request.policy().egressPolicy()),
                "e".repeat(64), true, SandboxCleanupState.CONFIRMED, 0, false, false, false,
                "f".repeat(64), Map.of(), "receipt-test-key", "pending");
        return new SandboxExecutionReceipt(unsigned.schemaVersion(), unsigned.providerId(), unsigned.providerVersion(),
                unsigned.operationId(), unsigned.identity(), unsigned.requestDigest(), unsigned.inputSha256(),
                unsigned.policyDigest(), unsigned.platformAcceptanceEvidenceDigest(), unsigned.clientPlatform(),
                unsigned.runnerPlatform(), unsigned.isolationKind(), unsigned.runtimeVersion(), unsigned.state(),
                unsigned.issuedAt(), unsigned.expiresAt(), unsigned.dispatchedAt(), unsigned.startedAt(),
                unsigned.finishedAt(), unsigned.requestedLimits(), unsigned.enforcedLimits(), unsigned.egressPolicyDigest(),
                unsigned.egressEnforcementEvidenceSha256(), unsigned.egressEnforced(), unsigned.cleanupState(),
                unsigned.exitCode(), unsigned.timedOut(), unsigned.cancelled(), unsigned.oomKilled(), unsigned.outputSha256(),
                unsigned.artifactSha256ById(), unsigned.signatureKeyId(),
                SandboxCanonicalizer.sha256(unsigned.canonicalPayload()));
    }

    private static final class FakeProvider implements SandboxProvider {
        private final SandboxProviderDescriptor descriptor;
        private SandboxOperationStatus observation;
        private FakeProvider(SandboxProviderDescriptor descriptor) { this.descriptor = descriptor; }
        @Override public SandboxProviderDescriptor descriptor() { return descriptor; }
        @Override public SandboxSubmission submit(SandboxExecutionRequest request) { throw new AssertionError("unexpected submit"); }
        @Override public SandboxOperationStatus status(SandboxOperationHandle operation) { return observation; }
        @Override public SandboxOperationStatus cancel(SandboxOperationHandle operation) { return observation; }
        @Override public SandboxOperationStatus observe(SandboxExecutionIdentity identity) { return observation; }
    }
}
