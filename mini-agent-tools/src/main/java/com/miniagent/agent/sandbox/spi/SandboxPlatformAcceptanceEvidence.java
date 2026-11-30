package com.miniagent.agent.sandbox.spi;

import java.time.Instant;

/** Externally signed deployment/CI evidence; provider declarations alone do not establish platform support. */
public record SandboxPlatformAcceptanceEvidence(String evidenceId,
                                                String providerId, String providerVersion,
                                                String descriptorSha256,
                                                SandboxPlatform clientPlatform,
                                                SandboxPlatform runnerPlatform,
                                                String isolationKind,
                                                String evidenceDigest,
                                                Instant issuedAt, Instant expiresAt,
                                                String signerKeyId, String signature) {
    public SandboxPlatformAcceptanceEvidence {
        if (!SandboxValidation.identifier(evidenceId) || !SandboxValidation.identifier(providerId)
                || !SandboxValidation.identifier(providerVersion) || !SandboxValidation.hash(descriptorSha256)
                || clientPlatform == null || runnerPlatform == null || !SandboxValidation.identifier(isolationKind)
                || !SandboxValidation.hash(evidenceDigest) || issuedAt == null || expiresAt == null
                || !expiresAt.isAfter(issuedAt) || !SandboxValidation.identifier(signerKeyId))
            throw new IllegalArgumentException("platform acceptance evidence is incomplete");
        SandboxValidation.required(signature, "platform evidence signature", 2048);
    }

    public byte[] canonicalPayload() { return SandboxCanonicalizer.platformEvidencePayload(this); }
    public String signedEvidenceDigest() { return SandboxCanonicalizer.platformEvidenceDigest(this); }
}
