package com.miniagent.agent.sandbox.spi;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Ed25519SandboxTrustStoreTest {
    @Test
    void verifiesEvidenceAndReceiptWithOperatorPublicKeysAndSupportsRotationAndRevocation() throws Exception {
        KeyPair oldSigner = newKeyPair();
        KeyPair currentSigner = newKeyPair();
        KeyPair evidenceSigner = newKeyPair();
        byte[] evidencePayload = "canonical platform evidence".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] receiptPayload = "canonical execution receipt".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Ed25519SandboxTrustStore active = new Ed25519SandboxTrustStore(Map.of(
                "receipt-old", encode(oldSigner), "receipt-current", encode(currentSigner)), Set.of(),
                Map.of("evidence-current", encode(evidenceSigner)), Set.of());

        SandboxPlatformEvidenceVerifier evidenceVerifier = active.platformEvidenceVerifier();
        SandboxReceiptSignatureVerifier receiptVerifier = active.receiptVerifier();
        assertThat(evidenceVerifier.verify("evidence-current", evidencePayload, sign(evidenceSigner, evidencePayload))).isTrue();
        assertThat(receiptVerifier.verify("receipt-old", receiptPayload, sign(oldSigner, receiptPayload))).isTrue();
        assertThat(receiptVerifier.verify("receipt-current", receiptPayload, sign(currentSigner, receiptPayload))).isTrue();
        assertThat(evidenceVerifier.verify("receipt-current", receiptPayload, sign(currentSigner, receiptPayload))).isFalse();
        assertThat(receiptVerifier.verify("evidence-current", evidencePayload, sign(evidenceSigner, evidencePayload))).isFalse();
        assertThat(receiptVerifier.verify("unknown-key", receiptPayload, sign(currentSigner, receiptPayload))).isFalse();
        assertThat(receiptVerifier.verify("receipt-current", "tampered".getBytes(), sign(currentSigner, receiptPayload))).isFalse();
        assertThat(receiptVerifier.verify("receipt-current", receiptPayload, "not-base64")).isFalse();

        Ed25519SandboxTrustStore revoked = new Ed25519SandboxTrustStore(Map.of(
                "receipt-old", encode(oldSigner), "receipt-current", encode(currentSigner)), Set.of("receipt-old"),
                Map.of("evidence-current", encode(evidenceSigner)), Set.of());
        assertThat(revoked.receiptVerifier().verify("receipt-old", receiptPayload, sign(oldSigner, receiptPayload))).isFalse();
        assertThat(revoked.receiptVerifier().verify("receipt-current", receiptPayload, sign(currentSigner, receiptPayload))).isTrue();
        assertThat(revoked.platformEvidenceVerifier().verify("evidence-current", evidencePayload,
                sign(evidenceSigner, evidencePayload))).isTrue();
    }

    @Test
    void rejectsInvalidTrustConfigurationAndNonEd25519Keys() throws Exception {
        KeyPair keyPair = newKeyPair();
        assertThatThrownBy(() -> new Ed25519SandboxTrustStore(Map.of(), Set.of(),
                Map.of("evidence-key", encode(keyPair)), Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one");
        assertThatThrownBy(() -> new Ed25519SandboxTrustStore(Map.of("invalid key id", encode(keyPair)), Set.of(),
                Map.of("evidence-key", encode(keyPair)), Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Ed25519SandboxTrustStore(Map.of("receipt-key", "%%%"), Set.of(),
                Map.of("evidence-key", encode(keyPair)), Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid Ed25519");
        assertThatThrownBy(() -> new Ed25519SandboxTrustStore(Map.of("receipt-key",
                Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded())), Set.of(),
                Map.of("evidence-key", encode(keyPair)), Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid Ed25519");
    }

    private static KeyPair newKeyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static String encode(KeyPair keyPair) {
        return Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
    }

    private static String sign(KeyPair keyPair, byte[] payload) throws Exception {
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(keyPair.getPrivate());
        signer.update(payload);
        return Base64.getEncoder().encodeToString(signer.sign());
    }
}
