package com.miniagent.agent.sandbox.spi;

/** Verifies evidence signatures against trust roots configured outside the provider process. */
@FunctionalInterface
public interface SandboxPlatformEvidenceVerifier {
    boolean verify(String signerKeyId, byte[] canonicalPayload, String signature);
}
