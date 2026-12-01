package com.miniagent.agent.sandbox.spi;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SandboxProviderContractTest {
    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SandboxResourceLimits PROVIDER_MAX = new SandboxResourceLimits(
            4000, 2_147_483_648L, 2_147_483_648L, 128, 600_000, 1_048_576);
    private static final SandboxResourceLimits REQUEST_LIMITS = new SandboxResourceLimits(
            1000, 536_870_912L, 134_217_728L, 32, 30_000, 65_536);
    private static final Set<SandboxCapability> CAPABILITIES = Set.of(SandboxCapability.values());

    @Test
    void anUnsignedProviderRejectionAfterInvocationCannotGrantSafeReplay() {
        FakeProvider provider = new FakeProvider(descriptor());
        provider.submission = new SandboxSubmission(SandboxSubmission.Disposition.REJECTED_BEFORE_DISPATCH,
                null, NOW, "CLAIMED_REJECTION");
        SandboxProviderRegistry selected = registry("runner-service", List.of(registration(provider)));
        SandboxSubmission result = selected.submit(request());
        assertThat(result.disposition()).isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);
        assertThat(result.rejectionCode()).isNull();
        assertThat(provider.submitCalls).isEqualTo(1);
    }

    @Test
    void noProviderUnknownProviderAndDuplicateProviderFailClosed() {
        assertThatThrownBy(() -> registry(null, List.of(registration()))).isInstanceOf(SandboxProviderUnavailableException.class);
        assertThatThrownBy(() -> registry("unregistered", List.of(registration()))).isInstanceOf(SandboxProviderUnavailableException.class);
        assertThatThrownBy(() -> registry("runner-service", List.of(registration(), registration())))
                .isInstanceOf(SandboxProviderUnavailableException.class);
    }

    @Test
    void providerCannotClaimPlatformWithoutCurrentExternallySignedEvidence() {
        SandboxProviderRegistration missingPlatformEvidence = new SandboxProviderRegistration(new FakeProvider(descriptor()),
                List.of(evidence(SandboxPlatform.LINUX, descriptor(), true)));
        assertThatThrownBy(() -> registry("runner-service", List.of(missingPlatformEvidence)))
                .isInstanceOf(SandboxProviderUnavailableException.class);

        SandboxProviderDescriptor changedDescriptor = new SandboxProviderDescriptor("runner-service", "v2",
                Set.of(SandboxPlatform.WINDOWS), SandboxPlatform.LINUX, "microvm-firecracker", CAPABILITIES, PROVIDER_MAX);
        SandboxProviderRegistration stale = new SandboxProviderRegistration(new FakeProvider(changedDescriptor),
                List.of(evidence(SandboxPlatform.WINDOWS, descriptor(), true)));
        assertThatThrownBy(() -> registry("runner-service", List.of(stale)))
                .isInstanceOf(SandboxProviderUnavailableException.class);

        SandboxProviderRegistration invalidSignature = new SandboxProviderRegistration(new FakeProvider(descriptor()),
                List.of(evidence(SandboxPlatform.WINDOWS, descriptor(), false)));
        assertThatThrownBy(() -> registry("runner-service", List.of(invalidSignature)))
                .isInstanceOf(SandboxProviderUnavailableException.class);
    }

    @Test
    void expiredAcceptanceRejectsNewDispatchWithoutBlockingRecoveryAndCancellation() {
        MutableClock clock = new MutableClock(NOW);
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = lifecycleRegistry(provider, clock, Duration.ofDays(2),
                SandboxProviderContractTest::verifyEvidence);
        SandboxExecutionRequest request = request();
        SandboxOperationHandle operation = operation(request);
        provider.submission = new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, operation, NOW, null);
        assertThat(selected.submit(request).disposition()).isEqualTo(SandboxSubmission.Disposition.ACCEPTED);

        clock.setInstant(NOW.plus(Duration.ofDays(1)).plusSeconds(3));
        assertThatThrownBy(() -> selected.submit(request))
                .isInstanceOf(SandboxProviderUnavailableException.class)
                .hasMessageContaining("no longer current or trusted");
        assertThat(provider.submitCalls).isEqualTo(1);

        SandboxExecutionReceipt untrustedCompletion = receipt(request, operation,
                selected.acceptanceEvidence(), SandboxExecutionState.SUCCEEDED, SandboxCleanupState.CONFIRMED,
                clock.instant(), request.identity(), request.requestDigest(), request.input().sha256(), true, true);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.SUCCEEDED,
                request.identity(), operation, clock.instant(), untrustedCompletion);
        assertThat(selected.status(operation, request).state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(selected.observe(request).state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(selected.cancel(operation, request).state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(provider.statusCalls).isEqualTo(1);
        assertThat(provider.observeCalls).isEqualTo(1);
        assertThat(provider.cancelCalls).isEqualTo(1);
    }

    @Test
    void acceptanceExceedingMaximumAgeRejectsDispatchEvenBeforeExplicitExpiry() {
        MutableClock clock = new MutableClock(NOW);
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = lifecycleRegistry(provider, clock, Duration.ofSeconds(90),
                SandboxProviderContractTest::verifyEvidence);

        clock.setInstant(NOW.plusSeconds(31));
        assertThatThrownBy(() -> selected.submit(request()))
                .isInstanceOf(SandboxProviderUnavailableException.class);
        assertThat(provider.submitCalls).isZero();
    }

    @Test
    void acceptanceIssuedInFutureAfterClockRollbackRejectsDispatch() {
        MutableClock clock = new MutableClock(NOW);
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = lifecycleRegistry(provider, clock, Duration.ofDays(2),
                SandboxProviderContractTest::verifyEvidence);

        clock.setInstant(NOW.minusSeconds(63));
        assertThatThrownBy(() -> selected.submit(request()))
                .isInstanceOf(SandboxProviderUnavailableException.class);
        assertThat(provider.submitCalls).isZero();
    }

    @Test
    void revokedAcceptanceRejectsNewDispatchWhileExistingOperationCanStillBeCancelled() {
        AtomicBoolean trusted = new AtomicBoolean(true);
        SandboxPlatformEvidenceVerifier revocableVerifier = (key, payload, signature) -> trusted.get()
                && verifyEvidence(key, payload, signature);
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = lifecycleRegistry(provider, CLOCK, Duration.ofDays(2), revocableVerifier);
        SandboxExecutionRequest request = request();
        SandboxOperationHandle operation = operation(request);
        SandboxExecutionReceipt completed = receipt(request, operation, selected.acceptanceEvidence(),
                SandboxExecutionState.SUCCEEDED, SandboxCleanupState.CONFIRMED,
                NOW, request.identity(), request.requestDigest(), request.input().sha256(), true, true);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.SUCCEEDED,
                request.identity(), operation, NOW, completed);

        trusted.set(false);
        assertThatThrownBy(() -> selected.submit(request))
                .isInstanceOf(SandboxProviderUnavailableException.class);
        assertThat(provider.submitCalls).isZero();
        SandboxOperationStatus cancelled = selected.cancel(operation, request);
        assertThat(provider.cancelCalls).isEqualTo(1);
        assertThat(cancelled.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(cancelled.receipt()).isNull();
        assertThat(selected.observe(request).state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(provider.observeCalls).isEqualTo(1);
    }

    @Test
    void acceptanceVerificationFailureRejectsDispatchBeforeProviderInvocation() {
        AtomicBoolean available = new AtomicBoolean(true);
        SandboxPlatformEvidenceVerifier changingVerifier = (key, payload, signature) -> {
            if (!available.get()) throw new IllegalStateException("trust policy unavailable");
            return verifyEvidence(key, payload, signature);
        };
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = lifecycleRegistry(provider, CLOCK, Duration.ofDays(2), changingVerifier);

        available.set(false);
        assertThatThrownBy(() -> selected.submit(request()))
                .isInstanceOf(SandboxProviderUnavailableException.class)
                .hasMessageContaining("could not be verified");
        assertThat(provider.submitCalls).isZero();
    }

    @Test
    void incompatibleCapabilitiesAndResourceRequestsAreRejectedBeforeProviderDispatch() {
        SandboxProviderDescriptor weak = new SandboxProviderDescriptor("runner-service", "v1",
                Set.of(SandboxPlatform.WINDOWS), SandboxPlatform.LINUX, "microvm-firecracker",
                Set.of(SandboxCapability.DISPOSABLE_MICRO_VM), PROVIDER_MAX);
        FakeProvider weakProvider = new FakeProvider(weak);
        SandboxProviderRegistry weakRegistry = registry("runner-service", List.of(registration(weakProvider)));
        assertThatThrownBy(() -> weakRegistry.submit(request()))
                .isInstanceOf(SandboxProviderUnavailableException.class)
                .hasMessageContaining("required isolation capability");
        assertThat(weakProvider.submitCalls).isZero();

        SandboxProviderDescriptor small = new SandboxProviderDescriptor("runner-service", "v1",
                Set.of(SandboxPlatform.WINDOWS), SandboxPlatform.LINUX, "microvm-firecracker", CAPABILITIES,
                new SandboxResourceLimits(100, 128_000_000L, 16_000_000L, 8, 10_000, 16_000));
        SandboxProviderRegistry smallRegistry = registry("runner-service", List.of(registration(small)));
        assertThatThrownBy(() -> smallRegistry.submit(request()))
                .isInstanceOf(SandboxProviderUnavailableException.class)
                .hasMessageContaining("attested capacity");
    }

    @Test
    void commandOnlyCarriesProfileBindingsAndValidatedWorkspaceRelativePaths() {
        assertThatThrownBy(() -> SandboxCommandArgument.workspacePath("../escape"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SandboxCommandArgument.workspacePath("C:/host/path"))
                .isInstanceOf(IllegalArgumentException.class);
        SandboxExecutionRequest request = request();
        SandboxCommand disallowedBinding = new SandboxCommand("python", List.of(SandboxCommandArgument.profileBinding("not.allowed")),
                "workspace", Set.of("locale.utc"));
        assertThatThrownBy(() -> new SandboxExecutionRequest(request.identity(), request.input(), request.policy(),
                disallowedBinding, request.requestedLimits()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("argument profile binding");
        assertThatThrownBy(() -> new SandboxCommand("python", List.of(), "../host", Set.of()))
                .isInstanceOf(IllegalArgumentException.class);

        SandboxExecutionRequest safe = request();
        assertThat(safe.command().arguments()).containsExactly(
                SandboxCommandArgument.workspacePath("main.py"), SandboxCommandArgument.profileBinding("python.flag"));
        assertThat(safe.command().environmentBindingIds()).containsExactly("locale.utc");
    }

    @Test
    void submitPreservesUnknownAfterDispatchAndRequiresIdempotentObservation() {
        FakeProvider provider = new FakeProvider(descriptor());
        provider.submission = new SandboxSubmission(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH,
                null, NOW, null);
        SandboxProviderRegistry selected = registry("runner-service", List.of(registration(provider)));
        SandboxSubmission submit = selected.submit(request());
        assertThat(submit.disposition()).isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);
        assertThat(submit.operation()).isNull();

        SandboxOperationHandle recovered = operation(request());
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.UNKNOWN, request().identity(), recovered, NOW, null);
        SandboxOperationStatus observed = selected.observe(request());
        assertThat(observed.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(observed.state().outcomeRequiresReconciliation()).isTrue();
    }

    @Test
    void malformedSubmitResponsesAndPostDispatchExceptionsStayUnknown() {
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = registry("runner-service", List.of(registration(provider)));
        SandboxExecutionRequest request = request();
        SandboxOperationHandle wrongBinding = new SandboxOperationHandle("runner-service", "operation-01",
                request.identity(), "f".repeat(64), NOW);
        List<java.util.function.Supplier<SandboxSubmission>> malformedResponses = List.of(
                () -> null,
                () -> new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, wrongBinding, NOW, null),
                () -> new SandboxSubmission(SandboxSubmission.Disposition.ACCEPTED, null, NOW, null),
                () -> { throw new IllegalStateException("response decoding failed after dispatch"); });

        for (java.util.function.Supplier<SandboxSubmission> response : malformedResponses) {
            provider.submitResponse = response;
            SandboxSubmission result = selected.submit(request);
            assertThat(result.disposition()).isEqualTo(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH);
            assertThat(result.operation()).isNull();
            assertThat(result.rejectionCode()).isNull();
        }
        assertThat(provider.submitCalls).isEqualTo(malformedResponses.size());
    }

    @Test
    void registryRequiresRequestAndTrustedReceiptBeforeAcceptingTerminalSuccess() {
        SandboxExecutionRequest request = request();
        SandboxOperationHandle operation = operation(request);
        SandboxPlatformAcceptanceEvidence evidence = evidence(SandboxPlatform.WINDOWS, descriptor(), true);
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = registry("runner-service", List.of(registration(provider)));

        SandboxExecutionReceipt valid = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, request.identity(), request.requestDigest(),
                request.input().sha256(), true, true);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.SUCCEEDED,
                request.identity(), operation, NOW, valid);
        assertThat(selected.status(operation, request).state())
                .isEqualTo(SandboxExecutionState.SUCCEEDED);

        SandboxExecutionReceipt invalidSignature = receipt(request, operation, evidence,
                SandboxExecutionState.SUCCEEDED, SandboxCleanupState.CONFIRMED, NOW,
                request.identity(), request.requestDigest(), request.input().sha256(), true, false);
        provider.observation = new SandboxOperationStatus(SandboxExecutionState.SUCCEEDED,
                request.identity(), operation, NOW, invalidSignature);
        SandboxOperationStatus rejected = selected.status(operation, request);
        assertThat(rejected.state()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(rejected.receipt()).isNull();

        SandboxExecutionReceipt wrongRequestDigest = receipt(request, operation, evidence,
                SandboxExecutionState.SUCCEEDED, SandboxCleanupState.CONFIRMED, NOW,
                request.identity(), "f".repeat(64), request.input().sha256(), true, true);
        assertThatThrownBy(() -> new SandboxOperationStatus(SandboxExecutionState.SUCCEEDED,
                request.identity(), operation, NOW, wrongRequestDigest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("receipt binding");
    }

    @Test
    void signedCanonicalReceiptBindsIdentityRequestEvidenceAndFreshness() {
        SandboxExecutionRequest request = request();
        SandboxOperationHandle operation = operation(request);
        SandboxPlatformAcceptanceEvidence evidence = evidence(SandboxPlatform.WINDOWS, descriptor(), true);
        SandboxReceiptValidator validator = validator();

        SandboxExecutionReceipt valid = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, request.identity(), request.requestDigest(), request.input().sha256(), true, true);
        SandboxReceiptValidationResult result = validator.validate(valid, request, operation, evidence);
        assertThat(result.trustedObservation()).isTrue();
        assertThat(result.trustedCompletion()).isTrue();
        assertThat(result.observedState()).isEqualTo(SandboxExecutionState.SUCCEEDED);

        SandboxExecutionIdentity wrongIdentity = new SandboxExecutionIdentity("tenant-1", "owner-1", "session-1",
                UUID.randomUUID(), UUID.randomUUID());
        SandboxExecutionReceipt identityMismatch = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, wrongIdentity, request.requestDigest(), request.input().sha256(), true, true);
        assertThat(validator.validate(identityMismatch, request, operation, evidence).identityBound()).isFalse();

        SandboxExecutionReceipt inputMismatch = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, request.identity(), request.requestDigest(), "a".repeat(64), true, true);
        assertThat(validator.validate(inputMismatch, request, operation, evidence).requestBound()).isFalse();

        SandboxExecutionReceipt policyMismatch = receiptWithBindings(request, operation, evidence,
                request.identity(), request.requestDigest(), request.input().sha256(), "f".repeat(64),
                evidence.signedEvidenceDigest(), true, true, Map.of("result-main", "e".repeat(64)), "d".repeat(64));
        assertThat(validator.validate(policyMismatch, request, operation, evidence).requestBound()).isFalse();

        SandboxExecutionReceipt evidenceMismatch = receiptWithBindings(request, operation, evidence,
                request.identity(), request.requestDigest(), request.input().sha256(), request.policy().digest(),
                "f".repeat(64), true, true, Map.of("result-main", "e".repeat(64)), "d".repeat(64));
        assertThat(validator.validate(evidenceMismatch, request, operation, evidence).evidenceBound()).isFalse();

        SandboxExecutionReceipt egressUnproven = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, request.identity(), request.requestDigest(), request.input().sha256(), false, true);
        assertThat(validator.validate(egressUnproven, request, operation, evidence).requestBound()).isFalse();

        SandboxExecutionReceipt noArtifact = receiptWithBindings(request, operation, evidence,
                request.identity(), request.requestDigest(), request.input().sha256(), request.policy().digest(),
                evidence.signedEvidenceDigest(), true, true, Map.of(), "d".repeat(64));
        assertThat(validator.validate(noArtifact, request, operation, evidence).trustedCompletion()).isFalse();

        SandboxOperationHandle wrongOperation = new SandboxOperationHandle("runner-service", "other-operation",
                operation.identity(), operation.requestDigest(), operation.acceptedAt());
        assertThat(validator.validate(valid, request, wrongOperation, evidence).identityBound()).isFalse();

        SandboxExecutionReceipt expired = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW.minusSeconds(120), request.identity(), request.requestDigest(),
                request.input().sha256(), true, true);
        assertThat(validator.validate(expired, request, operation, evidence).withinValidity()).isFalse();

        SandboxExecutionReceipt badSignature = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, request.identity(), request.requestDigest(),
                request.input().sha256(), true, false);
        assertThat(validator.validate(badSignature, request, operation, evidence).signatureTrusted()).isFalse();
        assertThatThrownBy(() -> withoutStart(valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("started, clean zero-exit completion");
    }

    @Test
    void successfulRunMustRespectStricterProviderEnforcedTimeout() {
        SandboxExecutionRequest request = request();
        SandboxOperationHandle operation = operation(request);
        SandboxPlatformAcceptanceEvidence evidence = evidence(SandboxPlatform.WINDOWS, descriptor(), true);
        SandboxExecutionReceipt valid = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, request.identity(), request.requestDigest(),
                request.input().sha256(), true, true);
        SandboxExecutionReceipt exceeded = withEnforcedTimeoutAndDuration(valid, 1_000, Duration.ofSeconds(9));

        assertThat(request.requestedLimits().timeoutMillis()).isEqualTo(30_000);
        SandboxReceiptValidationResult result = validator().validate(exceeded, request, operation, evidence);
        assertThat(result.signatureTrusted()).isTrue();
        assertThat(result.requestBound()).isFalse();
        assertThat(result.trustedCompletion()).isFalse();
        assertThat(result.violations()).contains("successful_run_exceeded_timeout");
    }

    @Test
    void successfulRunCannotExceedEnforcedTimeoutByOneNanosecond() {
        SandboxExecutionRequest request = request();
        SandboxOperationHandle operation = operation(request);
        SandboxPlatformAcceptanceEvidence evidence = evidence(SandboxPlatform.WINDOWS, descriptor(), true);
        SandboxExecutionReceipt valid = receipt(request, operation, evidence, SandboxExecutionState.SUCCEEDED,
                SandboxCleanupState.CONFIRMED, NOW, request.identity(), request.requestDigest(),
                request.input().sha256(), true, true);
        SandboxExecutionReceipt atBoundary = withEnforcedTimeoutAndDuration(valid, 1_000, Duration.ofSeconds(1));
        SandboxExecutionReceipt exceeded = withEnforcedTimeoutAndDuration(valid, 1_000,
                Duration.ofSeconds(1).plusNanos(1));

        assertThat(validator().validate(atBoundary, request, operation, evidence).trustedCompletion()).isTrue();
        SandboxReceiptValidationResult result = validator().validate(exceeded, request, operation, evidence);
        assertThat(result.signatureTrusted()).isTrue();
        assertThat(result.trustedCompletion()).isFalse();
        assertThat(result.violations()).contains("successful_run_exceeded_timeout");
    }

    @Test
    void unknownAndCleanupUnknownRemainUnknownEvenWhenReceiptIsAuthentic() {
        SandboxExecutionRequest request = request();
        SandboxOperationHandle operation = operation(request);
        SandboxPlatformAcceptanceEvidence evidence = evidence(SandboxPlatform.WINDOWS, descriptor(), true);
        SandboxReceiptValidator validator = validator();

        SandboxExecutionReceipt unknown = receipt(request, operation, evidence, SandboxExecutionState.UNKNOWN,
                SandboxCleanupState.UNKNOWN, NOW, request.identity(), request.requestDigest(), request.input().sha256(), true, true);
        SandboxReceiptValidationResult unknownResult = validator.validate(unknown, request, operation, evidence);
        assertThat(unknownResult.trustedObservation()).isTrue();
        assertThat(unknownResult.trustedCompletion()).isFalse();
        assertThat(unknownResult.observedState()).isEqualTo(SandboxExecutionState.UNKNOWN);
        assertThat(unknownResult.requiresReconciliation()).isTrue();

        SandboxExecutionReceipt cleanupUnknown = receipt(request, operation, evidence, SandboxExecutionState.CLEANUP_UNKNOWN,
                SandboxCleanupState.UNKNOWN, NOW, request.identity(), request.requestDigest(), request.input().sha256(), true, true);
        SandboxReceiptValidationResult cleanupResult = validator.validate(cleanupUnknown, request, operation, evidence);
        assertThat(cleanupResult.observedState()).isEqualTo(SandboxExecutionState.CLEANUP_UNKNOWN);
        assertThat(cleanupResult.trustedCompletion()).isFalse();
        assertThat(cleanupResult.requiresReconciliation()).isTrue();
    }

    @Test
    void canonicalPayloadIsDeterministicBoundedAndVersioned() {
        SandboxExecutionPolicy policy = request().policy();
        assertThat(policy.digest()).isEqualTo(request().policy().digest());
        assertThat(SandboxCanonicalizer.CANONICAL_SCHEMA_VERSION).isEqualTo(1);
        assertThat(SandboxCanonicalizer.requestDigest(request())).matches("[a-f0-9]{64}");

        SandboxExecutionRequest normal = request();
        List<SandboxCommandArgument> hugeArgv = java.util.stream.IntStream.range(0, 600)
                .mapToObj(index -> SandboxCommandArgument.workspacePath("p".repeat(1800) + index)).toList();
        SandboxCommand hugeCommand = new SandboxCommand("python", hugeArgv, "workspace", Set.of());
        SandboxExecutionRequest oversized = new SandboxExecutionRequest(normal.identity(), normal.input(), normal.policy(),
                hugeCommand, normal.requestedLimits());
        assertThatThrownBy(oversized::requestDigest).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds byte limit");
        FakeProvider provider = new FakeProvider(descriptor());
        SandboxProviderRegistry selected = registry("runner-service", List.of(registration(provider)));
        assertThatThrownBy(() -> selected.submit(oversized)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds byte limit");
        assertThat(provider.submitCalls).isZero();
    }

    private static SandboxReceiptValidator validator() {
        return validator(CLOCK, SandboxProviderContractTest::verifyEvidence);
    }

    private static SandboxReceiptValidator validator(Clock clock, SandboxPlatformEvidenceVerifier evidenceVerifier) {
        return new SandboxReceiptValidator((key, payload, signature) -> key.equals("receipt-key")
                        && signature.equals(SandboxCanonicalizer.sha256(payload)),
                evidenceVerifier,
                new SandboxReceiptValidationPolicy(Set.of(1), Duration.ofMinutes(5), Duration.ofSeconds(2), Duration.ofDays(2)), clock);
    }

    private static SandboxProviderRegistry lifecycleRegistry(FakeProvider provider, Clock clock,
                                                              Duration evidenceMaxAge,
                                                              SandboxPlatformEvidenceVerifier evidenceVerifier) {
        return new SandboxProviderRegistry("runner-service", List.of(registration(provider)), SandboxPlatform.WINDOWS,
                evidenceVerifier, validator(clock, evidenceVerifier), clock, evidenceMaxAge, Duration.ofSeconds(2));
    }

    private static SandboxProviderRegistry registry(String id, List<SandboxProviderRegistration> registrations) {
        return new SandboxProviderRegistry(id, registrations, SandboxPlatform.WINDOWS,
                SandboxProviderContractTest::verifyEvidence, validator(), CLOCK,
                Duration.ofDays(2), Duration.ofSeconds(2));
    }

    private static SandboxProviderRegistration registration() { return registration(descriptor()); }
    private static SandboxProviderRegistration registration(FakeProvider provider) {
        return new SandboxProviderRegistration(provider, List.of(evidence(SandboxPlatform.WINDOWS, provider.descriptor(), true)));
    }
    private static SandboxProviderRegistration registration(SandboxProviderDescriptor descriptor) {
        return new SandboxProviderRegistration(new FakeProvider(descriptor), List.of(evidence(SandboxPlatform.WINDOWS, descriptor, true)));
    }

    private static SandboxProviderDescriptor descriptor() {
        return new SandboxProviderDescriptor("runner-service", "v1", Set.of(SandboxPlatform.WINDOWS, SandboxPlatform.MACOS, SandboxPlatform.LINUX),
                SandboxPlatform.LINUX, "microvm-firecracker", CAPABILITIES, PROVIDER_MAX);
    }

    private static SandboxPlatformAcceptanceEvidence evidence(SandboxPlatform client,
                                                              SandboxProviderDescriptor descriptor,
                                                              boolean validSignature) {
        Instant issued = NOW.minusSeconds(60);
        SandboxPlatformAcceptanceEvidence unsigned = new SandboxPlatformAcceptanceEvidence("acceptance-run-01",
                descriptor.providerId(), descriptor.providerVersion(), SandboxCanonicalizer.descriptorDigest(descriptor),
                client, descriptor.runnerPlatform(), descriptor.isolationKind(), "b".repeat(64), issued,
                NOW.plus(Duration.ofDays(1)), "acceptance-key", "pending");
        String signature = validSignature ? SandboxCanonicalizer.sha256(unsigned.canonicalPayload()) : "invalid";
        return new SandboxPlatformAcceptanceEvidence(unsigned.evidenceId(), unsigned.providerId(), unsigned.providerVersion(),
                unsigned.descriptorSha256(), unsigned.clientPlatform(), unsigned.runnerPlatform(), unsigned.isolationKind(),
                unsigned.evidenceDigest(), unsigned.issuedAt(), unsigned.expiresAt(), unsigned.signerKeyId(), signature);
    }

    private static boolean verifyEvidence(String key, byte[] payload, String signature) {
        return key.equals("acceptance-key") && signature.equals(SandboxCanonicalizer.sha256(payload));
    }

    private static SandboxExecutionRequest request() {
        SandboxExecutionIdentity identity = new SandboxExecutionIdentity("tenant-1", "owner-1", "session-1",
                UUID.fromString("f06e5209-9864-41b6-934e-8d78edf254ac"),
                UUID.fromString("f7779e41-62d5-4f86-9a0d-f1f2a5bcb3ca"));
        SandboxExecutionPolicy policy = new SandboxExecutionPolicy("code-check", "v3",
                Set.of(SandboxCapability.DISPOSABLE_MICRO_VM, SandboxCapability.IMMUTABLE_INPUT_SNAPSHOT,
                        SandboxCapability.BOUNDED_SCRATCH_STORAGE, SandboxCapability.NETWORK_ISOLATION,
                        SandboxCapability.ENFORCED_CPU_LIMIT, SandboxCapability.ENFORCED_MEMORY_LIMIT,
                        SandboxCapability.ENFORCED_PROCESS_LIMIT, SandboxCapability.ENFORCED_STORAGE_LIMIT,
                        SandboxCapability.ENFORCED_TIMEOUT, SandboxCapability.ENFORCED_OUTPUT_LIMIT,
                        SandboxCapability.DURABLE_OPERATION_STATUS, SandboxCapability.CANCELLATION_AND_CLEANUP,
                        SandboxCapability.SIGNED_RECEIPTS, SandboxCapability.ARTIFACT_DIGESTS),
                Set.of("python"), Set.of("python.flag"), Set.of("locale.utc"), REQUEST_LIMITS,
                10_000_000, 100, true, new SandboxEgressPolicy(SandboxEgressPolicy.Mode.DENY_ALL, null, List.of()), 60_000);
        SandboxCommand command = new SandboxCommand("python",
                List.of(SandboxCommandArgument.workspacePath("main.py"), SandboxCommandArgument.profileBinding("python.flag")),
                "workspace", Set.of("locale.utc"));
        return new SandboxExecutionRequest(identity,
                new SandboxInputArtifact("artifact-main", "c".repeat(64), 1024, 1), policy, command, REQUEST_LIMITS);
    }

    private static SandboxOperationHandle operation(SandboxExecutionRequest request) {
        return new SandboxOperationHandle("runner-service", "operation-01", request.identity(), request.requestDigest(), NOW.minusSeconds(30));
    }

    private static SandboxExecutionReceipt receipt(SandboxExecutionRequest request,
                                                   SandboxOperationHandle operation,
                                                   SandboxPlatformAcceptanceEvidence evidence,
                                                   SandboxExecutionState state,
                                                   SandboxCleanupState cleanup,
                                                   Instant issuedAt,
                                                   SandboxExecutionIdentity identity,
                                                   String requestDigest,
                                                   String inputDigest,
                                                   boolean egressEnforced,
                                                   boolean validSignature) {
        return receiptWithBindings(request, operation, evidence, identity, requestDigest, inputDigest,
                request.policy().digest(), evidence.signedEvidenceDigest(), egressEnforced, validSignature,
                Map.of("result-main", "e".repeat(64)), "d".repeat(64), state, cleanup, issuedAt);
    }

    private static SandboxExecutionReceipt receiptWithBindings(SandboxExecutionRequest request,
                                                                SandboxOperationHandle operation,
                                                                SandboxPlatformAcceptanceEvidence evidence,
                                                                SandboxExecutionIdentity identity,
                                                                String requestDigest,
                                                                String inputDigest,
                                                                String policyDigest,
                                                                String acceptanceDigest,
                                                                boolean egressEnforced,
                                                                boolean validSignature,
                                                                Map<String, String> artifacts,
                                                                String outputDigest) {
        return receiptWithBindings(request, operation, evidence, identity, requestDigest, inputDigest,
                policyDigest, acceptanceDigest, egressEnforced, validSignature, artifacts, outputDigest,
                SandboxExecutionState.SUCCEEDED, SandboxCleanupState.CONFIRMED, NOW);
    }

    private static SandboxExecutionReceipt receiptWithBindings(SandboxExecutionRequest request,
                                                                SandboxOperationHandle operation,
                                                                SandboxPlatformAcceptanceEvidence evidence,
                                                                SandboxExecutionIdentity identity,
                                                                String requestDigest,
                                                                String inputDigest,
                                                                String policyDigest,
                                                                String acceptanceDigest,
                                                                boolean egressEnforced,
                                                                boolean validSignature,
                                                                Map<String, String> artifacts,
                                                                String outputDigest,
                                                                SandboxExecutionState state,
                                                                SandboxCleanupState cleanup,
                                                                Instant issuedAt) {
        boolean unknown = state.outcomeRequiresReconciliation();
        Instant finished = unknown ? null : issuedAt.minusSeconds(1);
        SandboxExecutionReceipt unsigned = new SandboxExecutionReceipt(1,
                operation.providerId(), "v1", operation.operationId(), identity,
                requestDigest, inputDigest, policyDigest, acceptanceDigest,
                evidence.clientPlatform(), evidence.runnerPlatform(), evidence.isolationKind(), "runner-runtime-v7",
                state, issuedAt, issuedAt.plusMillis(request.policy().receiptValidityMillis()),
                issuedAt.minusSeconds(20), issuedAt.minusSeconds(10), finished,
                request.requestedLimits(), request.requestedLimits(), SandboxCanonicalizer.egressDigest(request.policy().egressPolicy()),
                egressEnforced ? "a".repeat(64) : null,
                egressEnforced, cleanup, unknown ? null : 0, false, false, false,
                outputDigest, artifacts, "receipt-key", "pending");
        return signReceipt(unsigned, validSignature);
    }

    private static SandboxExecutionReceipt signReceipt(SandboxExecutionReceipt unsigned, boolean validSignature) {
        String signature = validSignature ? SandboxCanonicalizer.sha256(unsigned.canonicalPayload()) : "invalid";
        return new SandboxExecutionReceipt(unsigned.schemaVersion(), unsigned.providerId(), unsigned.providerVersion(),
                unsigned.operationId(), unsigned.identity(), unsigned.requestDigest(), unsigned.inputSha256(), unsigned.policyDigest(),
                unsigned.platformAcceptanceEvidenceDigest(), unsigned.clientPlatform(), unsigned.runnerPlatform(), unsigned.isolationKind(),
                unsigned.runtimeVersion(), unsigned.state(), unsigned.issuedAt(), unsigned.expiresAt(), unsigned.dispatchedAt(),
                unsigned.startedAt(), unsigned.finishedAt(), unsigned.requestedLimits(), unsigned.enforcedLimits(),
                unsigned.egressPolicyDigest(), unsigned.egressEnforcementEvidenceSha256(), unsigned.egressEnforced(), unsigned.cleanupState(), unsigned.exitCode(),
                unsigned.timedOut(), unsigned.cancelled(), unsigned.oomKilled(), unsigned.outputSha256(),
                unsigned.artifactSha256ById(), unsigned.signatureKeyId(), signature);
    }

    private static SandboxExecutionReceipt withEnforcedTimeoutAndDuration(SandboxExecutionReceipt receipt,
                                                                          long timeoutMillis, Duration duration) {
        SandboxResourceLimits limits = receipt.enforcedLimits();
        SandboxResourceLimits enforced = new SandboxResourceLimits(limits.cpuMillis(), limits.memoryBytes(),
                limits.scratchBytes(), limits.processCount(), timeoutMillis, limits.outputBytes());
        SandboxExecutionReceipt unsigned = new SandboxExecutionReceipt(receipt.schemaVersion(), receipt.providerId(),
                receipt.providerVersion(), receipt.operationId(), receipt.identity(), receipt.requestDigest(),
                receipt.inputSha256(), receipt.policyDigest(), receipt.platformAcceptanceEvidenceDigest(),
                receipt.clientPlatform(), receipt.runnerPlatform(), receipt.isolationKind(), receipt.runtimeVersion(),
                receipt.state(), receipt.issuedAt(), receipt.expiresAt(), receipt.dispatchedAt(), receipt.startedAt(),
                receipt.startedAt().plus(duration), receipt.requestedLimits(), enforced, receipt.egressPolicyDigest(),
                receipt.egressEnforcementEvidenceSha256(), receipt.egressEnforced(), receipt.cleanupState(),
                receipt.exitCode(), receipt.timedOut(), receipt.cancelled(), receipt.oomKilled(), receipt.outputSha256(),
                receipt.artifactSha256ById(), receipt.signatureKeyId(), "pending");
        return signReceipt(unsigned, true);
    }

    private static SandboxExecutionReceipt withoutStart(SandboxExecutionReceipt receipt) {
        return new SandboxExecutionReceipt(receipt.schemaVersion(), receipt.providerId(), receipt.providerVersion(),
                receipt.operationId(), receipt.identity(), receipt.requestDigest(), receipt.inputSha256(),
                receipt.policyDigest(), receipt.platformAcceptanceEvidenceDigest(), receipt.clientPlatform(),
                receipt.runnerPlatform(), receipt.isolationKind(), receipt.runtimeVersion(), receipt.state(),
                receipt.issuedAt(), receipt.expiresAt(), receipt.dispatchedAt(), null, receipt.finishedAt(),
                receipt.requestedLimits(), receipt.enforcedLimits(), receipt.egressPolicyDigest(),
                receipt.egressEnforcementEvidenceSha256(), receipt.egressEnforced(), receipt.cleanupState(),
                receipt.exitCode(), receipt.timedOut(), receipt.cancelled(), receipt.oomKilled(), receipt.outputSha256(),
                receipt.artifactSha256ById(), receipt.signatureKeyId(), receipt.signature());
    }

    private static final class FakeProvider implements SandboxProvider {
        private final SandboxProviderDescriptor descriptor;
        private SandboxSubmission submission;
        private java.util.function.Supplier<SandboxSubmission> submitResponse;
        private SandboxOperationStatus observation;
        private int submitCalls;
        private int statusCalls;
        private int cancelCalls;
        private int observeCalls;

        private FakeProvider(SandboxProviderDescriptor descriptor) { this.descriptor = descriptor; }
        @Override public SandboxProviderDescriptor descriptor() { return descriptor; }
        @Override public SandboxSubmission submit(SandboxExecutionRequest request) {
            submitCalls++;
            if (submitResponse != null) return submitResponse.get();
            return submission == null ? new SandboxSubmission(SandboxSubmission.Disposition.REJECTED_BEFORE_DISPATCH,
                    null, NOW, "not_configured") : submission;
        }
        @Override public SandboxOperationStatus status(SandboxOperationHandle operation) { statusCalls++; return observation; }
        @Override public SandboxOperationStatus cancel(SandboxOperationHandle operation) { cancelCalls++; return observation; }
        @Override public SandboxOperationStatus observe(SandboxExecutionIdentity identity) { observeCalls++; return observation; }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        private MutableClock(Instant initial) { this(new AtomicReference<>(initial), ZoneOffset.UTC); }
        private MutableClock(AtomicReference<Instant> current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }
        private void setInstant(Instant instant) { current.set(instant); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new MutableClock(current, zone); }
        @Override public Instant instant() { return current.get(); }
    }
}
