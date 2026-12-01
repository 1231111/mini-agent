package com.miniagent.agent.sandbox.spi;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Explicit provider selection with externally verified client-platform acceptance; never auto-selects a provider. */
public final class SandboxProviderRegistry {
    public enum Assurance { EXTERNAL_PLATFORM_ACCEPTANCE, LOCAL_RUNTIME_POLICY }
    private Assurance assurance = Assurance.EXTERNAL_PLATFORM_ACCEPTANCE;
    private final SandboxProvider selectedProvider;
    private final SandboxProviderDescriptor descriptor;
    private final SandboxPlatformAcceptanceEvidence acceptanceEvidence;
    private final SandboxPlatformEvidenceVerifier evidenceVerifier;
    private final SandboxReceiptValidator receiptValidator;
    private final Clock clock;
    private final Duration evidenceMaxAge;
    private final Duration clockSkew;

    public SandboxProviderRegistry(String selectedProviderId,
                                   Collection<SandboxProviderRegistration> registrations,
                                   SandboxPlatformEvidenceVerifier evidenceVerifier,
                                   SandboxReceiptValidator receiptValidator,
                                   Clock clock, Duration evidenceMaxAge, Duration clockSkew) {
        this(selectedProviderId, registrations, SandboxPlatform.detectCurrent(), evidenceVerifier,
                receiptValidator, clock, evidenceMaxAge, clockSkew);
    }

    SandboxProviderRegistry(String selectedProviderId,
                                   Collection<SandboxProviderRegistration> registrations,
                                   SandboxPlatform clientPlatform,
                                   SandboxPlatformEvidenceVerifier evidenceVerifier,
                                   SandboxReceiptValidator receiptValidator,
                                   Clock clock, Duration evidenceMaxAge, Duration clockSkew) {
        if (!SandboxValidation.identifier(selectedProviderId))
            throw new SandboxProviderUnavailableException("an explicit sandbox provider id is required; execution remains disabled");
        Objects.requireNonNull(clientPlatform, "client platform is required");
        this.evidenceVerifier = Objects.requireNonNull(evidenceVerifier, "external platform evidence verifier is required");
        this.receiptValidator = Objects.requireNonNull(receiptValidator, "trusted receipt validator is required");
        Objects.requireNonNull(clock, "clock is required");
        this.clock = clock;
        requirePositive(evidenceMaxAge, "platform evidence max age");
        requireNonNegative(clockSkew, "clock skew");
        this.evidenceMaxAge = evidenceMaxAge;
        this.clockSkew = clockSkew;
        Map<String, SandboxProviderRegistration> byId = new HashMap<>();
        if (registrations != null) {
            for (SandboxProviderRegistration registration : registrations) {
                if (registration == null || registration.provider() == null || registration.provider().descriptor() == null)
                    throw new SandboxProviderUnavailableException("sandbox provider registration is incomplete");
                String id = registration.provider().descriptor().providerId();
                if (byId.putIfAbsent(id, registration) != null)
                    throw new SandboxProviderUnavailableException("duplicate sandbox provider registration");
            }
        }
        SandboxProviderRegistration registration = byId.get(selectedProviderId);
        if (registration == null)
            throw new SandboxProviderUnavailableException("configured sandbox provider is unknown; execution remains disabled");
        SandboxProvider provider = registration.provider();
        SandboxProviderDescriptor providerDescriptor = provider.descriptor();
        if (!providerDescriptor.clientPlatforms().contains(clientPlatform))
            throw new SandboxProviderUnavailableException("provider has no attested support for the current client platform");
        String descriptorDigest = SandboxCanonicalizer.descriptorDigest(providerDescriptor);
        Instant now = clock.instant();
        SandboxPlatformAcceptanceEvidence matched = null;
        for (SandboxPlatformAcceptanceEvidence evidence : registration.platformEvidence()) {
            if (evidence.clientPlatform() != clientPlatform) continue;
            if (!evidence.providerId().equals(providerDescriptor.providerId())
                    || !evidence.providerVersion().equals(providerDescriptor.providerVersion())
                    || !evidence.descriptorSha256().equals(descriptorDigest)
                    || evidence.runnerPlatform() != providerDescriptor.runnerPlatform()
                    || !evidence.isolationKind().equals(providerDescriptor.isolationKind())) continue;
            if (evidence.issuedAt().isAfter(now.plus(clockSkew))
                    || evidence.issuedAt().isBefore(now.minus(evidenceMaxAge))
                    || !now.minus(clockSkew).isBefore(evidence.expiresAt())) continue;
            boolean signatureValid;
            try {
                signatureValid = evidenceVerifier.verify(evidence.signerKeyId(), evidence.canonicalPayload(), evidence.signature());
            } catch (RuntimeException verificationFailure) {
                signatureValid = false;
            }
            if (signatureValid) { matched = evidence; break; }
        }
        if (matched == null)
            throw new SandboxProviderUnavailableException("provider platform support lacks current externally verified acceptance evidence");
        this.selectedProvider = provider;
        this.descriptor = providerDescriptor;
        this.acceptanceEvidence = matched;
    }

    public SandboxProviderDescriptor descriptor() { return descriptor; }
    public SandboxPlatformAcceptanceEvidence acceptanceEvidence() { return acceptanceEvidence; }
    public Assurance assurance() { return assurance; }

    /** Local installation trust is explicit and must never be presented as independent platform certification. */
    public static SandboxProviderRegistry localRuntimePolicy(String providerId,
            Collection<SandboxProviderRegistration> registrations, SandboxPlatformEvidenceVerifier evidenceVerifier,
            SandboxReceiptValidator receiptValidator, Clock clock, Duration evidenceMaxAge, Duration clockSkew) {
        SandboxProviderRegistry result = new SandboxProviderRegistry(providerId, registrations, evidenceVerifier,
                receiptValidator, clock, evidenceMaxAge, clockSkew);
        result.assurance = Assurance.LOCAL_RUNTIME_POLICY;
        return result;
    }

    /** Opaque observation capability issued only after this registry verifies the provider response. */
    public static final class VerifiedObservation {
        private final SandboxExecutionRequest request;
        private final String providerId;
        private final String descriptorSha256;
        private final String acceptanceEvidenceSha256;
        private final SandboxOperationStatus status;
        private VerifiedObservation(SandboxExecutionRequest request, String providerId, String descriptorSha256,
                                    String acceptanceEvidenceSha256, SandboxOperationStatus status) {
            this.request = request;
            this.providerId = providerId;
            this.descriptorSha256 = descriptorSha256;
            this.acceptanceEvidenceSha256 = acceptanceEvidenceSha256;
            this.status = status;
        }
        public SandboxExecutionRequest request() { return request; }
        public String providerId() { return providerId; }
        public String descriptorSha256() { return descriptorSha256; }
        public String acceptanceEvidenceSha256() { return acceptanceEvidenceSha256; }
        public SandboxOperationStatus status() { return status; }
    }

    public VerifiedObservation statusVerified(SandboxOperationHandle operation, SandboxExecutionRequest request) {
        return verified(request, status(operation, request));
    }

    public VerifiedObservation cancelVerified(SandboxOperationHandle operation, SandboxExecutionRequest request) {
        return verified(request, cancel(operation, request));
    }

    public VerifiedObservation observeVerified(SandboxExecutionRequest request) {
        return verified(request, observe(request));
    }

    private VerifiedObservation verified(SandboxExecutionRequest request, SandboxOperationStatus status) {
        return new VerifiedObservation(request, descriptor.providerId(), SandboxCanonicalizer.descriptorDigest(descriptor),
                acceptanceEvidence.signedEvidenceDigest(), status);
    }

    public SandboxSubmission submit(SandboxExecutionRequest request) {
        ensureDescriptorStable();
        requireCompatible(request);
        // Complete canonical validation before crossing the dispatch boundary.
        // A structurally valid request may still exceed the canonical byte limit.
        String requestDigest = request.requestDigest();
        requireCurrentAcceptanceEvidence();
        try {
            SandboxSubmission result = selectedProvider.submit(request);
            if (result == null) return unknownSubmission();
            // After entering an arbitrary provider we have no independent
            // pre-dispatch proof. Its unsigned rejection cannot grant replay.
            if (result.disposition() == SandboxSubmission.Disposition.REJECTED_BEFORE_DISPATCH)
                return unknownSubmission();
            if (result.operation() != null && (!result.operation().providerId().equals(descriptor.providerId())
                    || !result.operation().identity().equals(request.identity())
                    || !result.operation().requestDigest().equals(requestDigest)))
                return unknownSubmission();
            return result;
        } catch (RuntimeException afterPossibleDispatch) {
            // Response decoding/validation is also after possible dispatch and
            // cannot establish that executing the request had no effect.
            return unknownSubmission();
        }
    }

    /**
     * Fetches provider status and accepts terminal evidence only after the exact
     * request, signed receipt, and externally attested platform evidence validate.
     * A failed validation is returned as UNKNOWN so callers cannot accidentally
     * treat an untrusted provider claim as completion.
     */
    public SandboxOperationStatus status(SandboxOperationHandle operation,
                                         SandboxExecutionRequest request) {
        validateOperation(operation);
        requireRequestBinding(operation, request);
        try {
            return validateObservedStatus(selectedProvider.status(operation), request,
                    operation.identity(), operation, operation.operationId(), operation.requestDigest());
        }
        catch (RuntimeException unavailable) { return unknown(operation.identity(), operation); }
    }

    /** Cancellation is a request only; only verified provider evidence establishes its result. */
    public SandboxOperationStatus cancel(SandboxOperationHandle operation,
                                         SandboxExecutionRequest request) {
        validateOperation(operation);
        requireRequestBinding(operation, request);
        try {
            return validateObservedStatus(selectedProvider.cancel(operation), request,
                    operation.identity(), operation, operation.operationId(), operation.requestDigest());
        }
        catch (RuntimeException unavailable) { return unknown(operation.identity(), operation); }
    }

    /** Recovers an uncertain dispatch using its full original request and verification context. */
    public SandboxOperationStatus observe(SandboxExecutionRequest request) {
        if (request == null) throw new IllegalArgumentException("original sandbox request is required");
        ensureDescriptorStable();
        SandboxExecutionIdentity identity = request.identity();
        try {
            return validateObservedStatus(selectedProvider.observe(identity), request,
                    identity, null, null, request.requestDigest());
        } catch (RuntimeException unavailable) { return unknown(identity, null); }
    }

    /** Validates capability and resource claims before dispatch, using only claims bound by the signed evidence. */
    public void requireCompatible(SandboxExecutionRequest request) {
        ensureDescriptorStable();
        if (request == null) throw new SandboxPolicyException("sandbox request is required");
        request.policy().validateInput(request.input());
        request.policy().validateCommand(request.command(), request.requestedLimits());
        if (!descriptor.capabilities().containsAll(request.policy().requiredCapabilities()))
            throw new SandboxProviderUnavailableException("selected provider lacks a required isolation capability");
        if (!request.requestedLimits().isWithin(descriptor.maximumLimits()))
            throw new SandboxProviderUnavailableException("requested limits exceed the selected provider's attested capacity");
    }

    private void validateOperation(SandboxOperationHandle operation) {
        ensureDescriptorStable();
        if (operation == null || !descriptor.providerId().equals(operation.providerId()))
            throw new SandboxProviderUnavailableException("operation belongs to a different or unknown provider");
    }

    private SandboxOperationStatus validateStatus(SandboxOperationStatus status, SandboxExecutionIdentity identity,
                                                  SandboxOperationHandle expectedOperation,
                                                  String expectedOperationId, String expectedRequestDigest) {
        if (status == null || !status.identity().equals(identity)) return unknown(identity, expectedOperation);
        if (status.operation() == null) return expectedOperation == null ? status : unknown(identity, expectedOperation);
        if (!status.operation().providerId().equals(descriptor.providerId())
                || expectedOperationId != null && !expectedOperationId.equals(status.operation().operationId())
                || expectedRequestDigest != null && !expectedRequestDigest.equals(status.operation().requestDigest()))
            return unknown(identity, expectedOperation);
        return status;
    }

    private SandboxOperationStatus validateObservedStatus(SandboxOperationStatus status,
                                                           SandboxExecutionRequest request,
                                                           SandboxExecutionIdentity identity,
                                                           SandboxOperationHandle expectedOperation,
                                                           String expectedOperationId,
                                                           String expectedRequestDigest) {
        SandboxOperationStatus bound = validateStatus(status, identity, expectedOperation,
                expectedOperationId, expectedRequestDigest);
        if (bound.receipt() == null) return bound;

        SandboxReceiptValidationResult validation;
        try {
            validation = receiptValidator.validate(bound.receipt(), request, bound.operation(), acceptanceEvidence);
        } catch (RuntimeException invalidEvidence) {
            return unknown(identity, bound.operation());
        }
        if (!validation.trustedObservation()) return unknown(identity, bound.operation());
        if (bound.state().terminal() && !bound.state().outcomeRequiresReconciliation()
                && !validation.cleanupConfirmed()) return unknown(identity, bound.operation());
        if (bound.state() == SandboxExecutionState.SUCCEEDED && !validation.trustedCompletion())
            return unknown(identity, bound.operation());
        return bound;
    }

    private static void requireRequestBinding(SandboxOperationHandle operation,
                                              SandboxExecutionRequest request) {
        if (request == null || !operation.identity().equals(request.identity())
                || !operation.requestDigest().equals(request.requestDigest()))
            throw new SandboxPolicyException("original request does not match the provider operation");
    }

    private SandboxOperationStatus unknown(SandboxExecutionIdentity identity, SandboxOperationHandle operation) {
        return new SandboxOperationStatus(SandboxExecutionState.UNKNOWN, identity, operation, clock.instant(), null);
    }

    private SandboxSubmission unknownSubmission() {
        return new SandboxSubmission(SandboxSubmission.Disposition.UNKNOWN_AFTER_DISPATCH, null, clock.instant(), null);
    }

    private void ensureDescriptorStable() {
        try {
            if (!SandboxCanonicalizer.descriptorDigest(descriptor).equals(
                    SandboxCanonicalizer.descriptorDigest(selectedProvider.descriptor())))
                throw new SandboxProviderUnavailableException("provider descriptor changed after external acceptance verification");
        } catch (RuntimeException invalid) {
            if (invalid instanceof SandboxProviderUnavailableException unavailable) throw unavailable;
            throw new SandboxProviderUnavailableException("provider descriptor is no longer valid");
        }
    }

    /**
     * Acceptance is a dispatch authorization with a finite lifetime. Recheck it
     * against the current verifier on every new dispatch so revocation and time
     * expiry take effect without replacing this registry. Observation and cleanup
     * of existing operations deliberately remain available when acceptance lapses.
     */
    private void requireCurrentAcceptanceEvidence() {
        try {
            Instant now = clock.instant();
            if (acceptanceEvidence.issuedAt().isAfter(now.plus(clockSkew))
                    || acceptanceEvidence.issuedAt().isBefore(now.minus(evidenceMaxAge))
                    || !now.minus(clockSkew).isBefore(acceptanceEvidence.expiresAt())
                    || !evidenceVerifier.verify(acceptanceEvidence.signerKeyId(),
                        acceptanceEvidence.canonicalPayload(), acceptanceEvidence.signature())) {
                throw new SandboxProviderUnavailableException("sandbox platform acceptance evidence is no longer current or trusted; new dispatch remains disabled");
            }
        } catch (RuntimeException verificationFailure) {
            if (verificationFailure instanceof SandboxProviderUnavailableException unavailable) throw unavailable;
            throw new SandboxProviderUnavailableException("sandbox platform acceptance evidence could not be verified; new dispatch remains disabled");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) throw new IllegalArgumentException(name + " must be positive");
    }

    private static void requireNonNegative(Duration value, String name) {
        if (value == null || value.isNegative()) throw new IllegalArgumentException(name + " cannot be negative");
    }
}
