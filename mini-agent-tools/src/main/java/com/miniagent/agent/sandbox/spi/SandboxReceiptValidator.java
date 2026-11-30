package com.miniagent.agent.sandbox.spi;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Validates authenticity and bindings without rewriting provider-observed execution state. */
public final class SandboxReceiptValidator {
    private final SandboxReceiptSignatureVerifier signatureVerifier;
    private final SandboxPlatformEvidenceVerifier platformEvidenceVerifier;
    private final SandboxReceiptValidationPolicy validationPolicy;
    private final Clock clock;

    public SandboxReceiptValidator(SandboxReceiptSignatureVerifier signatureVerifier,
                                   SandboxPlatformEvidenceVerifier platformEvidenceVerifier,
                                   SandboxReceiptValidationPolicy validationPolicy, Clock clock) {
        this.signatureVerifier = Objects.requireNonNull(signatureVerifier, "receipt signature verifier is required");
        this.platformEvidenceVerifier = Objects.requireNonNull(platformEvidenceVerifier, "platform evidence verifier is required");
        this.validationPolicy = Objects.requireNonNull(validationPolicy, "receipt validation policy is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    public SandboxReceiptValidationResult validate(SandboxExecutionReceipt receipt,
                                                   SandboxExecutionRequest request,
                                                   SandboxOperationHandle operation,
                                                   SandboxPlatformAcceptanceEvidence platformEvidence) {
        if (receipt == null || request == null || operation == null || platformEvidence == null)
            throw new IllegalArgumentException("receipt validation inputs are required");
        List<String> violations = new ArrayList<>();
        Instant now = clock.instant();
        boolean identityBound = receipt.providerId().equals(operation.providerId())
                && receipt.operationId().equals(operation.operationId())
                && receipt.identity().equals(operation.identity())
                && receipt.identity().equals(request.identity())
                && operation.requestDigest().equals(request.requestDigest());
        if (!identityBound) violations.add("identity_mismatch");

        boolean requestBound = receipt.requestDigest().equals(request.requestDigest())
                && operation.requestDigest().equals(receipt.requestDigest())
                && receipt.inputSha256().equals(request.input().sha256())
                && receipt.policyDigest().equals(request.policy().digest())
                && receipt.requestedLimits().equals(request.requestedLimits())
                && receipt.enforcedLimits().isWithin(request.requestedLimits())
                && receipt.egressPolicyDigest().equals(SandboxCanonicalizer.egressDigest(request.policy().egressPolicy()))
                && receipt.egressEnforced() && SandboxValidation.hash(receipt.egressEnforcementEvidenceSha256());
        if (!requestBound) violations.add("request_binding_mismatch");

        boolean evidenceSignatureTrusted;
        try {
            evidenceSignatureTrusted = platformEvidenceVerifier.verify(platformEvidence.signerKeyId(),
                    platformEvidence.canonicalPayload(), platformEvidence.signature());
        } catch (RuntimeException invalidEvidence) { evidenceSignatureTrusted = false; }
        boolean evidenceCurrent = !platformEvidence.issuedAt().isAfter(now.plus(validationPolicy.allowedClockSkew()))
                && !platformEvidence.issuedAt().isBefore(now.minus(validationPolicy.platformEvidenceMaximumAge()))
                && now.minus(validationPolicy.allowedClockSkew()).isBefore(platformEvidence.expiresAt());
        boolean evidenceBound = evidenceSignatureTrusted && evidenceCurrent
                && receipt.platformAcceptanceEvidenceDigest().equals(platformEvidence.signedEvidenceDigest())
                && receipt.providerId().equals(platformEvidence.providerId())
                && receipt.providerVersion().equals(platformEvidence.providerVersion())
                && receipt.clientPlatform() == platformEvidence.clientPlatform()
                && receipt.runnerPlatform() == platformEvidence.runnerPlatform()
                && receipt.isolationKind().equals(platformEvidence.isolationKind());
        if (!evidenceBound) violations.add("platform_evidence_mismatch");

        boolean withinValidity = validationPolicy.supportedSchemaVersions().contains(receipt.schemaVersion())
                && !receipt.issuedAt().isAfter(now.plus(validationPolicy.allowedClockSkew()))
                && !receipt.issuedAt().isBefore(now.minus(validationPolicy.maximumAge()))
                && now.minus(validationPolicy.allowedClockSkew()).isBefore(receipt.expiresAt());
        try {
            withinValidity &= receipt.expiresAt().equals(receipt.issuedAt().plusMillis(request.policy().receiptValidityMillis()));
        } catch (RuntimeException overflow) { withinValidity = false; }
        if (!withinValidity) violations.add("receipt_expired_or_unsupported");

        boolean signatureTrusted;
        try { signatureTrusted = signatureVerifier.verify(receipt.signatureKeyId(), receipt.canonicalPayload(), receipt.signature()); }
        catch (RuntimeException invalidSignature) { signatureTrusted = false; }
        if (!signatureTrusted) violations.add("receipt_signature_invalid");

        if (receipt.state() == SandboxExecutionState.SUCCEEDED && receipt.startedAt() != null && receipt.finishedAt() != null) {
            if (Duration.between(receipt.startedAt(), receipt.finishedAt())
                    .compareTo(Duration.ofMillis(receipt.enforcedLimits().timeoutMillis())) > 0) {
                violations.add("successful_run_exceeded_timeout");
                requestBound = false;
            }
        }
        if (receipt.state() == SandboxExecutionState.SUCCEEDED
                && (receipt.outputSha256() == null
                || request.policy().requireArtifactOutput() && receipt.artifactSha256ById().isEmpty())) {
            violations.add("completion_evidence_incomplete");
            requestBound = false;
        }

        return new SandboxReceiptValidationResult(receipt.state(), signatureTrusted, identityBound,
                requestBound, evidenceBound, withinValidity,
                receipt.cleanupState() == SandboxCleanupState.CONFIRMED, violations);
    }
}
