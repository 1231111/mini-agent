package com.miniagent.agent.sandbox.spi;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Operator-configured Ed25519 trust roots for sandbox platform evidence and
 * execution receipts. Only X.509-encoded public keys are accepted; private key
 * material must remain in the signer/KMS and must never be sent to this process.
 * Unknown and revoked key IDs fail closed. Multiple active IDs support rotation.
 */
public final class Ed25519SandboxTrustStore {
    private static final int ED25519_SIGNATURE_BYTES = 64;
    private static final int MAX_PUBLIC_KEY_BASE64_CHARS = 4096;
    private static final int MAX_CANONICAL_PAYLOAD_BYTES = 1_048_576;
    private final Map<String, PublicKey> receiptPublicKeys;
    private final Set<String> revokedReceiptKeyIds;
    private final Map<String, PublicKey> evidencePublicKeys;
    private final Set<String> revokedEvidenceKeyIds;

    /**
     * @param receiptPublicKeysBase64 operator-provisioned receipt public keys, indexed by stable key ID
     * @param revokedReceiptKeyIds receipt key IDs revoked by operator policy
     * @param evidencePublicKeysBase64 separately provisioned platform-evidence public keys
     * @param revokedEvidenceKeyIds platform-evidence key IDs revoked by operator policy
     */
    public Ed25519SandboxTrustStore(Map<String, String> receiptPublicKeysBase64,
                                    Set<String> revokedReceiptKeyIds,
                                    Map<String, String> evidencePublicKeysBase64,
                                    Set<String> revokedEvidenceKeyIds) {
        this.receiptPublicKeys = parseKeys(receiptPublicKeysBase64, "receipt");
        this.evidencePublicKeys = parseKeys(evidencePublicKeysBase64, "platform evidence");
        this.revokedReceiptKeyIds = validateRevocations(revokedReceiptKeyIds);
        this.revokedEvidenceKeyIds = validateRevocations(revokedEvidenceKeyIds);
    }

    public SandboxReceiptSignatureVerifier receiptVerifier() {
        return (keyId, payload, signature) -> verify(receiptPublicKeys, revokedReceiptKeyIds,
                keyId, payload, signature);
    }

    public SandboxPlatformEvidenceVerifier platformEvidenceVerifier() {
        return (keyId, payload, signature) -> verify(evidencePublicKeys, revokedEvidenceKeyIds,
                keyId, payload, signature);
    }

    private static Map<String, PublicKey> parseKeys(Map<String, String> x509PublicKeysBase64, String usage) {
        Objects.requireNonNull(x509PublicKeysBase64, usage + " public keys are required");
        Map<String, PublicKey> parsed = new HashMap<>();
        x509PublicKeysBase64.forEach((keyId, encoded) -> {
            if (!SandboxValidation.identifier(keyId) || encoded == null || encoded.isBlank()
                    || encoded.length() > MAX_PUBLIC_KEY_BASE64_CHARS) {
                throw new IllegalArgumentException("sandbox " + usage + " public key configuration is invalid");
            }
            try {
                byte[] der = Base64.getDecoder().decode(encoded);
                PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
                if (!"EdDSA".equalsIgnoreCase(key.getAlgorithm())
                        && !"Ed25519".equalsIgnoreCase(key.getAlgorithm())) {
                    throw new IllegalArgumentException("sandbox " + usage + " key is not Ed25519");
                }
                parsed.put(keyId, key);
            } catch (GeneralSecurityException | IllegalArgumentException invalidKey) {
                throw new IllegalArgumentException("sandbox " + usage + " public key is not a valid Ed25519 X.509 key", invalidKey);
            }
        });
        if (parsed.isEmpty()) throw new IllegalArgumentException("at least one sandbox " + usage + " public key is required");
        return Map.copyOf(parsed);
    }

    private static Set<String> validateRevocations(Set<String> keyIds) {
        Set<String> revoked = Set.copyOf(keyIds == null ? Set.of() : keyIds);
        if (revoked.stream().anyMatch(keyId -> !SandboxValidation.identifier(keyId))) {
            throw new IllegalArgumentException("revoked sandbox key ID is invalid");
        }
        return revoked;
    }

    private static boolean verify(Map<String, PublicKey> publicKeys, Set<String> revokedKeyIds,
                                  String keyId, byte[] canonicalPayload, String signatureBase64) {
        if (!SandboxValidation.identifier(keyId) || revokedKeyIds.contains(keyId)
                || canonicalPayload == null || canonicalPayload.length == 0
                || canonicalPayload.length > MAX_CANONICAL_PAYLOAD_BYTES
                || signatureBase64 == null || signatureBase64.isBlank()
                || signatureBase64.length() > 256) return false;
        PublicKey publicKey = publicKeys.get(keyId);
        if (publicKey == null) return false;
        try {
            byte[] signatureBytes = Base64.getDecoder().decode(signatureBase64);
            if (signatureBytes.length != ED25519_SIGNATURE_BYTES) return false;
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(canonicalPayload.clone());
            return verifier.verify(signatureBytes);
        } catch (GeneralSecurityException | IllegalArgumentException invalidSignature) {
            return false;
        }
    }
}
