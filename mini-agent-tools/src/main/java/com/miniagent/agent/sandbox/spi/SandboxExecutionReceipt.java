package com.miniagent.agent.sandbox.spi;

import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;

/** Signed observation from the isolation provider. It describes observed state and never infers non-dispatch. */
public record SandboxExecutionReceipt(int schemaVersion,
                                      String providerId, String providerVersion, String operationId,
                                      SandboxExecutionIdentity identity,
                                      String requestDigest, String inputSha256, String policyDigest,
                                      String platformAcceptanceEvidenceDigest,
                                      SandboxPlatform clientPlatform, SandboxPlatform runnerPlatform,
                                      String isolationKind, String runtimeVersion,
                                      SandboxExecutionState state,
                                      Instant issuedAt, Instant expiresAt,
                                      Instant dispatchedAt, Instant startedAt, Instant finishedAt,
                                      SandboxResourceLimits requestedLimits, SandboxResourceLimits enforcedLimits,
                                      String egressPolicyDigest, String egressEnforcementEvidenceSha256,
                                      boolean egressEnforced,
                                      SandboxCleanupState cleanupState,
                                      Integer exitCode, boolean timedOut, boolean cancelled, boolean oomKilled,
                                      String outputSha256, Map<String, String> artifactSha256ById,
                                      String signatureKeyId, String signature) {
    public SandboxExecutionReceipt {
        if (schemaVersion <= 0 || !SandboxValidation.identifier(providerId)
                || !SandboxValidation.identifier(providerVersion) || !SandboxValidation.identifier(operationId)
                || identity == null || !SandboxValidation.hash(requestDigest) || !SandboxValidation.hash(inputSha256)
                || !SandboxValidation.hash(policyDigest) || !SandboxValidation.hash(platformAcceptanceEvidenceDigest)
                || clientPlatform == null || runnerPlatform == null || state == null
                || !SandboxValidation.hash(egressPolicyDigest) || cleanupState == null
                || requestedLimits == null || enforcedLimits == null
                || !SandboxValidation.identifier(signatureKeyId))
            throw new IllegalArgumentException("sandbox execution receipt is incomplete");
        SandboxValidation.required(isolationKind, "receipt isolation kind", 128);
        SandboxValidation.required(runtimeVersion, "receipt runtime version", 256);
        if (issuedAt == null || expiresAt == null || !expiresAt.isAfter(issuedAt))
            throw new IllegalArgumentException("receipt validity interval is invalid");
        if (dispatchedAt == null || dispatchedAt.isAfter(issuedAt))
            throw new IllegalArgumentException("receipt dispatch time is invalid");
        if (startedAt != null && (startedAt.isBefore(dispatchedAt) || startedAt.isAfter(issuedAt)))
            throw new IllegalArgumentException("receipt start time is outside its execution interval");
        if (finishedAt != null && ((startedAt != null && finishedAt.isBefore(startedAt)) || finishedAt.isAfter(issuedAt)))
            throw new IllegalArgumentException("receipt finish time is outside its execution interval");
        if (!enforcedLimits.isWithin(requestedLimits))
            throw new IllegalArgumentException("provider-enforced limits cannot exceed requested limits");
        if (outputSha256 != null && !SandboxValidation.hash(outputSha256))
            throw new IllegalArgumentException("receipt output digest is invalid");
        if (egressEnforced && !SandboxValidation.hash(egressEnforcementEvidenceSha256))
            throw new IllegalArgumentException("enforced egress requires a verifiable enforcement evidence digest");
        if (!egressEnforced && egressEnforcementEvidenceSha256 != null
                && !SandboxValidation.hash(egressEnforcementEvidenceSha256))
            throw new IllegalArgumentException("egress enforcement evidence digest is invalid");
        TreeMap<String, String> artifacts = new TreeMap<>(artifactSha256ById == null ? Map.of() : artifactSha256ById);
        if (artifacts.size() > 1024 || artifacts.entrySet().stream().anyMatch(entry ->
                !SandboxValidation.identifier(entry.getKey()) || !SandboxValidation.hash(entry.getValue())))
            throw new IllegalArgumentException("receipt artifact digest map is invalid");
        artifactSha256ById = Map.copyOf(artifacts);
        if (state == SandboxExecutionState.SUCCEEDED
                && (startedAt == null || finishedAt == null || exitCode == null || exitCode != 0
                || cleanupState != SandboxCleanupState.CONFIRMED
                || timedOut || cancelled || oomKilled))
            throw new IllegalArgumentException("success receipt must prove a started, clean zero-exit completion");
        if (state == SandboxExecutionState.CLEANUP_UNKNOWN && cleanupState != SandboxCleanupState.UNKNOWN)
            throw new IllegalArgumentException("cleanup-unknown receipt must retain unknown cleanup state");
        if (state == SandboxExecutionState.UNKNOWN && finishedAt != null && cleanupState == SandboxCleanupState.CONFIRMED
                && !timedOut && !cancelled && exitCode != null)
            throw new IllegalArgumentException("a definitive outcome cannot be labeled unknown");
        SandboxValidation.required(signature, "receipt signature", 2048);
    }

    public byte[] canonicalPayload() { return SandboxCanonicalizer.receiptPayload(this); }
}
