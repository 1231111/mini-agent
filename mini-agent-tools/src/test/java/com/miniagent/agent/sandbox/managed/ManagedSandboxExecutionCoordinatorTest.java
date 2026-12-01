package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.*;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Signature and journal fixtures are intentionally in-process test doubles, not production trust roots. */
class ManagedSandboxExecutionCoordinatorTest {
    private static final Instant NOW = Instant.now();
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SandboxPlatform PLATFORM = SandboxPlatform.detectCurrent();
    private static final SandboxResourceLimits LIMITS = new SandboxResourceLimits(
            10_000, 1_073_741_824, 268_435_456, 64, 30_000, 65_536);
    private static final byte[] OUTPUT = "verified output\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final KeyPair RECEIPT_KEY = fixtureKeyPair();
    private static final KeyPair EVIDENCE_KEY = fixtureKeyPair();
    private static final Ed25519SandboxTrustStore TRUST = new Ed25519SandboxTrustStore(
            Map.of("receipt-key", Base64.getEncoder().encodeToString(RECEIPT_KEY.getPublic().getEncoded())), Set.of(),
            Map.of("evidence-key", Base64.getEncoder().encodeToString(EVIDENCE_KEY.getPublic().getEncoded())), Set.of());
    private OwnerContext previousOwner;
    private String previousSession;

    @BeforeEach
    void bindAuthenticatedScope() {
        previousOwner = OwnerContext.capture();
        previousSession = WorkspaceContext.getSessionOverride();
        OwnerContext.setCurrentUser(41L);
        OwnerContext.setCurrentTenant("tenant-test");
        WorkspaceContext.setSessionOverride("session-test");
    }

    @AfterEach
    void restoreAuthenticatedScope() {
        OwnerContext.setCurrentUser(previousOwner.userId());
        OwnerContext.setCurrentTenant(previousOwner.tenantId());
        WorkspaceContext.setSessionOverride(previousSession);
    }

    @Test
    void dispatchesOnceAndOnlyReturnsCompletionAfterReadingOutputAndArtifacts() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        ManagedSandboxExecutionCoordinator first = fixture.coordinator(journal, fixture.outputVerifier(OUTPUT, fixture.artifactBytes));

        ManagedSandboxExecutionCoordinator.Result result = first.execute(fixture.request, Duration.ofSeconds(3));

        assertThat(result.state()).isEqualTo(SandboxExecutionState.SUCCEEDED);
        assertThat(result.completion()).isPresent();
        assertThat(result.completion().orElseThrow().outputSha256()).isEqualTo(fixture.receipt.outputSha256());
        assertThat(result.completion().orElseThrow().artifactSha256ById()).isEqualTo(fixture.receipt.artifactSha256ById());
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
        assertThat(journal.entries.get(fixture.request.identity()).state()).isEqualTo(SandboxOperationJournal.State.SUCCEEDED);
    }

    @Test
    void aRecoveredReservationObservesTheOriginalOperationAndNeverSubmitsAgain() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        ManagedSandboxExecutionCoordinator firstProcess = fixture.coordinator(journal, fixture.outputVerifier(OUTPUT, fixture.artifactBytes));
        assertThat(firstProcess.execute(fixture.request).completion()).isPresent();

        ManagedSandboxExecutionCoordinator afterRestart = fixture.coordinator(journal, fixture.outputVerifier(OUTPUT, fixture.artifactBytes));
        ManagedSandboxExecutionCoordinator.Result recovered = afterRestart.execute(fixture.request);

        assertThat(recovered.completion()).isPresent();
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
        assertThat(fixture.provider.observeCalls).isEqualTo(1);
    }

    @Test
    void aReservationRecoveredBeforeDispatchIsNeverResubmitted() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        journal.reserve(fixture.request, new SandboxOperationJournal.ProviderBinding(fixture.providerId,
                SandboxCanonicalizer.descriptorDigest(fixture.descriptor), fixture.evidence.signedEvidenceDigest()));

        ManagedSandboxExecutionCoordinator.Result result = fixture.coordinator(journal,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes)).execute(fixture.request);

        assertThat(result.completion()).isPresent();
        assertThat(fixture.provider.observeCalls).isEqualTo(1);
        assertThat(fixture.provider.submitCalls).isZero();
    }

    @Test
    void unconfirmedDispatchIntentCannotReachProviderSubmitOrBeRetriedAfterRestart() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        journal.throwAfterNextDispatchIntentCommit = true;
        ManagedSandboxExecutionCoordinator first = fixture.coordinator(journal,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes));

        assertThat(first.execute(fixture.request).state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(journal.entries.get(fixture.request.identity()).state()).isEqualTo(SandboxOperationJournal.State.DISPATCH_INTENT);
        assertThat(fixture.coordinator(journal, fixture.outputVerifier(OUTPUT, fixture.artifactBytes))
                .execute(fixture.request).completion()).isPresent();
        assertThat(fixture.provider.submitCalls).isZero();
    }

    @Test
    void persistsCancellationIntentBeforeCallingProviderCancellation() {
        Fixture fixture = new Fixture(SandboxExecutionState.CANCELLED);
        MemoryJournal journal = new MemoryJournal();
        fixture.provider.journal = journal;
        java.util.concurrent.atomic.AtomicInteger cancellationChecks = new java.util.concurrent.atomic.AtomicInteger();

        ManagedSandboxExecutionCoordinator.Result result = fixture.coordinator(journal,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes)).execute(fixture.request,
                        () -> cancellationChecks.incrementAndGet() > 2, Duration.ofSeconds(3));

        assertThat(result.state()).isEqualTo(SandboxExecutionState.CANCELLED);
        assertThat(journal.entries.get(fixture.request.identity()).cancellationRequested()).isTrue();
        assertThat(fixture.provider.cancelSawDurableIntent).isTrue();
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
    }

    @Test
    void pollingStopsAtTheConfiguredObservationCountWhileOperationRemainsRunning() {
        Fixture fixture = new Fixture();
        fixture.provider.observation = new SandboxOperationStatus(SandboxExecutionState.RUNNING,
                fixture.request.identity(), fixture.operation, NOW, null);
        ManagedSandboxExecutionCoordinator coordinator = new ManagedSandboxExecutionCoordinator(fixture.registry,
                new MemoryJournal(), request -> { }, fixture.outputVerifier(OUTPUT, fixture.artifactBytes), 2);

        ManagedSandboxExecutionCoordinator.Result result = coordinator.execute(fixture.request);

        assertThat(result.state()).isEqualTo(SandboxExecutionState.RUNNING);
        assertThat(result.reconciliationRequired()).isTrue();
        assertThat(fixture.provider.statusCalls).isEqualTo(2);
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
    }

    @Test
    void lostStorageResponseLeavesAnUnknownResultAndResumeDoesNotResubmit() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        journal.throwAfterNextObservationCommit = true;
        ManagedSandboxExecutionCoordinator coordinator = fixture.coordinator(journal,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes));

        ManagedSandboxExecutionCoordinator.Result uncertain = coordinator.execute(fixture.request);
        ManagedSandboxExecutionCoordinator.Result resumed = coordinator.resume(fixture.request.identity(), () -> false, Duration.ofSeconds(3));

        assertThat(uncertain.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(uncertain.reconciliationRequired()).isTrue();
        assertThat(resumed.completion()).isPresent();
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
    }

    @Test
    void unknownStatusRetainsOperationBindingForLaterReconciliation() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        fixture.provider.observation = new SandboxOperationStatus(SandboxExecutionState.UNKNOWN,
                fixture.request.identity(), fixture.operation, NOW, null);

        ManagedSandboxExecutionCoordinator.Result first = fixture.coordinator(journal,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes)).execute(fixture.request);
        fixture.provider.observation = fixture.status;
        ManagedSandboxExecutionCoordinator.Result recovered = fixture.coordinator(journal,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes)).resume(fixture.request.identity(), () -> false, Duration.ofSeconds(3));

        assertThat(first.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(journal.entries.get(fixture.request.identity()).providerOperationId()).isEqualTo(fixture.operation.operationId());
        assertThat(recovered.completion()).isPresent();
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
    }

    @Test
    void providerClaimedDigestCannotSubstituteForActualOutputBytes() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        ManagedSandboxExecutionCoordinator.Result result = fixture.coordinator(journal,
                fixture.outputVerifier("forged bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8), fixture.artifactBytes))
                .execute(fixture.request);

        assertThat(result.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(result.reasonCode()).isEqualTo("OUTPUT_VERIFICATION_FAILED");
        assertThat(result.completion()).isEmpty();
        assertThat(journal.entries.get(fixture.request.identity()).state()).isEqualTo(SandboxOperationJournal.State.SUCCEEDED);
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
    }

    @Test
    void signedNonzeroExitWithConfirmedCleanupProducesOnlyAFailureCapabilityAndVerifiedOutput() {
        Fixture fixture = new Fixture(SandboxExecutionState.FAILED);
        ManagedSandboxExecutionCoordinator.Result result = fixture.coordinator(new MemoryJournal(),
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes)).execute(fixture.request);

        assertThat(result.state()).isEqualTo(SandboxExecutionState.FAILED);
        assertThat(result.completion()).isEmpty();
        assertThat(result.failure()).isPresent();
        assertThat(result.failure().orElseThrow().receipt().exitCode()).isEqualTo(2);
        assertThat(result.failure().orElseThrow().outputSha256()).isEqualTo(fixture.receipt.outputSha256());
        assertThat(result.failure().orElseThrow().outputPreview()).isEqualTo("verified output\n");
    }

    @Test
    void failedExecutionOutputDigestMismatchCannotProduceRetryCapability() {
        Fixture fixture = new Fixture(SandboxExecutionState.FAILED);
        ManagedSandboxExecutionCoordinator.Result result = fixture.coordinator(new MemoryJournal(),
                fixture.outputVerifier("changed output".getBytes(java.nio.charset.StandardCharsets.UTF_8), fixture.artifactBytes))
                .execute(fixture.request);

        assertThat(result.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(result.reasonCode()).isEqualTo("OUTPUT_VERIFICATION_FAILED");
        assertThat(result.failure()).isEmpty();
    }

    @Test
    void mismatchedTrustPinAndMissingOutputChannelFailClosed() {
        Fixture fixture = new Fixture();
        MemoryJournal wrongPin = new MemoryJournal();
        wrongPin.returnMismatchedBinding = true;
        ManagedSandboxExecutionCoordinator.Result mismatch = fixture.coordinator(wrongPin,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes)).execute(fixture.request);
        assertThat(mismatch.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(fixture.provider.submitCalls).isZero();

        assertThatThrownBy(() -> new ManagedSandboxExecutionCoordinator(
                fixture.registry, new MemoryJournal(), request -> { }, null, 2)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void unavailableInputCasCannotCreateAReservationOrReachTheProvider() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        ManagedSandboxExecutionCoordinator coordinator = new ManagedSandboxExecutionCoordinator(
                fixture.registry, journal, request -> { throw new java.io.IOException("fixture CAS unavailable"); },
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes), 2);

        ManagedSandboxExecutionCoordinator.Result result = coordinator.execute(fixture.request);

        assertThat(result.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(result.reasonCode()).isEqualTo("INPUT_VERIFICATION_FAILED");
        assertThat(journal.entries).isEmpty();
        assertThat(fixture.provider.submitCalls).isZero();
    }

    @Test
    void inputCasOutageCannotPreventRecoveryOfAnExistingOperationOrCauseResubmission() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        assertThat(fixture.coordinator(journal, fixture.outputVerifier(OUTPUT, fixture.artifactBytes))
                .execute(fixture.request).completion()).isPresent();
        ManagedSandboxExecutionCoordinator restarted = new ManagedSandboxExecutionCoordinator(fixture.registry, journal,
                request -> { throw new java.io.IOException("fixture input CAS unavailable during recovery"); },
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes), 2);

        assertThat(restarted.execute(fixture.request).completion()).isPresent();
        assertThat(fixture.provider.submitCalls).isEqualTo(1);
        assertThat(fixture.provider.observeCalls).isEqualTo(1);
    }

    @Test
    void executionMustMatchTheCurrentAuthenticatedTenantUserAndWorkspaceSession() {
        Fixture fixture = new Fixture();
        MemoryJournal journal = new MemoryJournal();
        WorkspaceContext.setSessionOverride("other-session");

        assertThatThrownBy(() -> fixture.coordinator(journal,
                fixture.outputVerifier(OUTPUT, fixture.artifactBytes)).execute(fixture.request))
                .isInstanceOf(SecurityException.class);
        assertThat(journal.entries).isEmpty();
        assertThat(fixture.provider.submitCalls).isZero();
    }

    private static final class Fixture {
        private final String providerId = "local-runner";
        private final String outputDigest = SandboxCanonicalizer.sha256(OUTPUT);
        private final byte[] artifactBytes = "artifact payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        private final String artifactDigest = SandboxCanonicalizer.sha256(artifactBytes);
        private final SandboxExecutionRequest request = request();
        private final SandboxProviderDescriptor descriptor = new SandboxProviderDescriptor(providerId, "fixture-v1",
                Set.of(PLATFORM), PLATFORM, "disposable-microvm-test-fixture", Set.of(SandboxCapability.values()), LIMITS);
        private final SandboxPlatformAcceptanceEvidence evidence = evidence(descriptor);
        private final SandboxOperationHandle operation = new SandboxOperationHandle(providerId, "operation-01",
                request.identity(), request.requestDigest(), NOW);
        private final SandboxExecutionReceipt receipt;
        private final SandboxOperationStatus status;
        private final FakeProvider provider = new FakeProvider();
        private final SandboxProviderRegistry registry;

        private Fixture() { this(SandboxExecutionState.SUCCEEDED); }
        private Fixture(SandboxExecutionState terminalState) {
            receipt = receipt(request, operation, evidence, terminalState, outputDigest, artifactDigest);
            status = new SandboxOperationStatus(terminalState, request.identity(), operation, NOW, receipt);
            provider.observation = status;
            provider.descriptor = descriptor;
            registry = new SandboxProviderRegistry(providerId,
                    List.of(new SandboxProviderRegistration(provider, List.of(evidence))),
                    TRUST.platformEvidenceVerifier(),
                    new SandboxReceiptValidator(TRUST.receiptVerifier(),
                            TRUST.platformEvidenceVerifier(),
                            new SandboxReceiptValidationPolicy(Set.of(1), Duration.ofHours(1), Duration.ofSeconds(2), Duration.ofHours(1)), CLOCK),
                    CLOCK, Duration.ofHours(1), Duration.ofSeconds(2));
            provider.operation = operation;
            provider.submission = new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, operation, NOW, null);
        }

        private ManagedSandboxExecutionCoordinator coordinator(SandboxOperationJournal journal, SandboxOutputVerifier output) {
            return new ManagedSandboxExecutionCoordinator(registry, journal, request -> { }, output, 3);
        }

        private SandboxOutputVerifier outputVerifier(byte[] actualOutput, byte[] actualArtifact) {
            return (ignoredRequest, ignoredReceipt) -> new SandboxOutputVerifier.OutputSnapshot() {
                @Override public InputStream openOutput() { return new ByteArrayInputStream(actualOutput); }
                @Override public Set<String> artifactIds() { return Set.of("result-main"); }
                @Override public InputStream openArtifact(String id) {
                    return "result-main".equals(id) ? new ByteArrayInputStream(actualArtifact) : null;
                }
                @Override public void close() { }
            };
        }

        private static SandboxExecutionRequest request() {
            SandboxExecutionIdentity identity = new SandboxExecutionIdentity("tenant-test", "41", "session-test",
                    UUID.fromString("f06e5209-9864-41b6-934e-8d78edf254ac"),
                    UUID.fromString("f7779e41-62d5-4f86-9a0d-f1f2a5bcb3ca"));
            SandboxExecutionPolicy policy = new SandboxExecutionPolicy("local-check", "v1",
                    Set.of(SandboxCapability.values()),
                    Set.of("python"), Set.of("python.flag"), Set.of("locale.utc"), LIMITS,
                    10_000_000, 100, true, new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
            SandboxCommand command = new SandboxCommand("python",
                    List.of(SandboxCommandArgument.workspacePath("main.py"), SandboxCommandArgument.profileBinding("python.flag")),
                    "workspace", Set.of("locale.utc"));
            return new SandboxExecutionRequest(identity, new SandboxInputArtifact("input-main", "c".repeat(64), 1024, 1),
                    policy, command, LIMITS);
        }

        private static SandboxPlatformAcceptanceEvidence evidence(SandboxProviderDescriptor descriptor) {
            SandboxPlatformAcceptanceEvidence unsigned = new SandboxPlatformAcceptanceEvidence("acceptance-01",
                    descriptor.providerId(), descriptor.providerVersion(), SandboxCanonicalizer.descriptorDigest(descriptor),
                    PLATFORM, PLATFORM, descriptor.isolationKind(), "b".repeat(64), NOW.minusSeconds(1),
                    NOW.plus(Duration.ofMinutes(30)), "evidence-key", "pending");
            return new SandboxPlatformAcceptanceEvidence(unsigned.evidenceId(), unsigned.providerId(), unsigned.providerVersion(),
                    unsigned.descriptorSha256(), unsigned.clientPlatform(), unsigned.runnerPlatform(), unsigned.isolationKind(),
                    unsigned.evidenceDigest(), unsigned.issuedAt(), unsigned.expiresAt(), unsigned.signerKeyId(),
                    fixtureSign(unsigned.canonicalPayload(), EVIDENCE_KEY));
        }

        private static SandboxExecutionReceipt receipt(SandboxExecutionRequest request, SandboxOperationHandle operation,
                                                       SandboxPlatformAcceptanceEvidence evidence, SandboxExecutionState state,
                                                       String outputDigest, String artifactDigest) {
            boolean cancelled = state == SandboxExecutionState.CANCELLED;
            SandboxExecutionReceipt unsigned = new SandboxExecutionReceipt(1, operation.providerId(), "fixture-v1",
                    operation.operationId(), request.identity(), request.requestDigest(), request.input().sha256(),
                    request.policy().digest(), evidence.signedEvidenceDigest(), PLATFORM, PLATFORM,
                    evidence.isolationKind(), "test-runner-v1", state, NOW, NOW.plusMillis(request.policy().receiptValidityMillis()),
                    NOW.minusSeconds(20), NOW.minusSeconds(10), NOW.minusSeconds(1), request.requestedLimits(),
                    request.requestedLimits(), SandboxCanonicalizer.egressDigest(request.policy().egressPolicy()),
                    "a".repeat(64), true, SandboxCleanupState.CONFIRMED,
                    cancelled ? null : state == SandboxExecutionState.FAILED ? 2 : 0,
                    false, cancelled, false, outputDigest, Map.of("result-main", artifactDigest), "receipt-key", "pending");
            return new SandboxExecutionReceipt(unsigned.schemaVersion(), unsigned.providerId(), unsigned.providerVersion(),
                    unsigned.operationId(), unsigned.identity(), unsigned.requestDigest(), unsigned.inputSha256(), unsigned.policyDigest(),
                    unsigned.platformAcceptanceEvidenceDigest(), unsigned.clientPlatform(), unsigned.runnerPlatform(), unsigned.isolationKind(),
                    unsigned.runtimeVersion(), unsigned.state(), unsigned.issuedAt(), unsigned.expiresAt(), unsigned.dispatchedAt(),
                    unsigned.startedAt(), unsigned.finishedAt(), unsigned.requestedLimits(), unsigned.enforcedLimits(), unsigned.egressPolicyDigest(),
                    unsigned.egressEnforcementEvidenceSha256(), unsigned.egressEnforced(), unsigned.cleanupState(), unsigned.exitCode(),
                    unsigned.timedOut(), unsigned.cancelled(), unsigned.oomKilled(), unsigned.outputSha256(), unsigned.artifactSha256ById(),
                    unsigned.signatureKeyId(), fixtureSign(unsigned.canonicalPayload(), RECEIPT_KEY));
        }
    }

    private static final class FakeProvider implements SandboxProvider {
        private SandboxProviderDescriptor descriptor;
        private SandboxOperationHandle operation;
        private SandboxSubmission submission;
        private SandboxOperationStatus observation;
        private int submitCalls;
        private int statusCalls;
        private int cancelCalls;
        private int observeCalls;
        private boolean cancelSawDurableIntent;
        private MemoryJournal journal;
        private FakeProvider() { }
        @Override public SandboxProviderDescriptor descriptor() { return descriptor; }
        @Override public SandboxSubmission submit(SandboxExecutionRequest request) {
            submitCalls++;
            return submission;
        }
        @Override public SandboxOperationStatus status(SandboxOperationHandle operation) {
            statusCalls++;
            return observation;
        }
        @Override public SandboxOperationStatus cancel(SandboxOperationHandle operation) {
            cancelCalls++;
            cancelSawDurableIntent = journal == null || journal.entries.get(operation.identity()).cancellationRequested();
            return observation;
        }
        @Override public SandboxOperationStatus observe(SandboxExecutionIdentity identity) { observeCalls++; return observation; }
    }

    private static final class MemoryJournal implements SandboxOperationJournal {
        private final Map<SandboxExecutionIdentity, Entry> entries = new HashMap<>();
        private boolean throwAfterNextObservationCommit;
        private boolean throwAfterNextDispatchIntentCommit;
        private boolean returnMismatchedBinding;

        @Override public Reservation reserve(SandboxExecutionRequest request, ProviderBinding provider) {
            Entry existing = entries.get(request.identity());
            if (existing != null) return new Reservation(false, existing);
            ProviderBinding stored = returnMismatchedBinding
                    ? new ProviderBinding(provider.providerId(), "0".repeat(64), provider.acceptanceEvidenceSha256()) : provider;
            Entry created = new Entry(0, State.RESERVED, request, stored, null, null, false, NOW, NOW);
            entries.put(request.identity(), created);
            return new Reservation(true, created);
        }

        @Override public Optional<Entry> find(SandboxExecutionIdentity identity) { return Optional.ofNullable(entries.get(identity)); }
        @Override public Entry markDispatchIntent(Entry expected) {
            Entry committed = update(expected, State.DISPATCH_INTENT, expected.submission(), expected.observation(), false);
            if (throwAfterNextDispatchIntentCommit) {
                throwAfterNextDispatchIntentCommit = false;
                throw new IllegalStateException("simulated lost dispatch-intent response after commit");
            }
            return committed;
        }
        @Override public Entry recordSubmission(Entry expected, SandboxSubmission submission) {
            return update(expected, submission.disposition() == SandboxSubmission.Disposition.ACCEPTED ? State.SUBMITTED : State.UNKNOWN,
                    submission, expected.observation(), expected.cancellationRequested());
        }
        @Override public Entry recordObservation(Entry expected, SandboxProviderRegistry.VerifiedObservation verified) {
            if (verified == null) throw new IllegalArgumentException("test fixture requires a registry-issued observation");
            SandboxOperationStatus status = verified.status();
            State state = switch (status.state()) {
                case QUEUED -> State.QUEUED;
                case RUNNING -> State.RUNNING;
                case SUCCEEDED -> State.SUCCEEDED;
                case FAILED -> State.FAILED;
                case CANCELLED -> State.CANCELLED;
                case EXPIRED -> State.EXPIRED;
                case CLEANUP_UNKNOWN -> State.CLEANUP_UNKNOWN;
                case UNKNOWN -> State.UNKNOWN;
            };
            Entry stored = update(expected, state, expected.submission(), status, expected.cancellationRequested());
            if (throwAfterNextObservationCommit) {
                throwAfterNextObservationCommit = false;
                throw new IllegalStateException("simulated lost storage response after commit");
            }
            return stored;
        }
        @Override public Entry requestCancellation(Entry expected) {
            return update(expected, State.CANCEL_INTENT, expected.submission(), expected.observation(), true);
        }

        private Entry update(Entry expected, State state, SandboxSubmission submission,
                             SandboxOperationStatus observation, boolean cancellationRequested) {
            Entry actual = entries.get(expected.request().identity());
            if (actual == null || actual.version() != expected.version()) throw new IllegalStateException("stale fixture version");
            Entry updated = new Entry(actual.version() + 1, state, actual.request(), actual.provider(), submission,
                    observation, cancellationRequested, actual.createdAt(), NOW);
            entries.put(actual.request().identity(), updated);
            return updated;
        }
    }

    private static KeyPair fixtureKeyPair() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
        catch (GeneralSecurityException failure) { throw new IllegalStateException(failure); }
    }

    private static String fixtureSign(byte[] payload, KeyPair key) {
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(key.getPrivate());
            signature.update(payload);
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException failure) { throw new IllegalStateException(failure); }
    }
}
