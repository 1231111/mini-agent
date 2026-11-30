package com.miniagent.agent.sandbox.spi;

/** Verifies provider receipt signatures using trusted key IDs configured by the deployment. */
@FunctionalInterface
public interface SandboxReceiptSignatureVerifier {
    boolean verify(String keyId, byte[] canonicalPayload, String signature);
}
