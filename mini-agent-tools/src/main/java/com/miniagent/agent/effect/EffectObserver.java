package com.miniagent.agent.effect;

/**
 * Read-only observer SPI. Implementations report evidence, never grant tool
 * execution or replay permission.
 */
public interface EffectObserver {
    enum Outcome { APPLIED, NOT_APPLIED, INDETERMINATE }
    enum Authority { AUTHORITATIVE, NON_AUTHORITATIVE }

    String observerId();

    Authority authority();

    /** Capture a pre- or post-effect world snapshot. Failed captures are explicit. */
    Snapshot capture(EffectContract contract);

    /** Classify only the paired observations for this exact contract. */
    EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after);

    /** Digest-only state; no path, file bytes, raw arguments, or provider response is retained. */
    record Snapshot(String observerId, String ownerId, String intentDigest, String observationNonce,
                    String workspaceIdentity, String targetIdentity, String pathIdentity,
                    boolean authoritative, boolean exists, String fileIdentity,
                    long sizeBytes, long modifiedAtMillis, String contentSha256,
                    String failureCode, long capturedAtMonotonicNanos) {
        public Snapshot {
            observerId = java.util.Objects.requireNonNullElse(observerId, "");
            ownerId = java.util.Objects.requireNonNullElse(ownerId, "");
            intentDigest = normalizedDigest(intentDigest);
            observationNonce = java.util.Objects.requireNonNullElse(observationNonce, "");
            workspaceIdentity = normalizedDigest(workspaceIdentity);
            targetIdentity = normalizedDigest(targetIdentity);
            pathIdentity = normalizedDigest(pathIdentity);
            fileIdentity = java.util.Objects.requireNonNullElse(fileIdentity, "");
            contentSha256 = normalizedDigest(contentSha256);
            failureCode = java.util.Objects.requireNonNullElse(failureCode, "");
            if (sizeBytes < 0) {
                throw new IllegalArgumentException("snapshot size must be nonnegative");
            }
        }

        public boolean observed() { return failureCode.isEmpty() && authoritative; }

        private static String normalizedDigest(String value) {
            String digest = java.util.Objects.requireNonNullElse(value, "").toLowerCase(java.util.Locale.ROOT);
            if (!digest.isEmpty() && !digest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("snapshot digest must be a SHA-256 digest");
            }
            return digest;
        }
    }

    /** Observation has no retry capability by design. */
    record EffectObservation(Outcome outcome, Authority authority,
                             Snapshot before, Snapshot after, String reasonCode) {
        public EffectObservation {
            outcome = java.util.Objects.requireNonNull(outcome, "outcome");
            authority = java.util.Objects.requireNonNull(authority, "authority");
            reasonCode = java.util.Objects.requireNonNullElse(reasonCode, "");
        }
    }
}
