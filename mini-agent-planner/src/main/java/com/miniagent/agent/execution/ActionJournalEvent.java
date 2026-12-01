package com.miniagent.agent.execution;

import java.util.Objects;

/** A privacy-safe immutable state transition emitted by an ActionJournal. */
public record ActionJournalEvent(long eventId, String receiptId, int attempt,
                                 ActionExecutionStatus fromStatus,
                                 ActionExecutionStatus toStatus,
                                 Source source, String errorCode,
                                 String resultDigest, long timestampEpochMillis) {
    public enum Source {
        CLAIM,
        EFFECT_CLAIM,
        RETRY_CLAIM,
        EFFECT_RETRY_CLAIM,
        TERMINAL_APPEND,
        MANAGED_SANDBOX_RECONCILE,
        HUMAN_RECONCILE,
        LEGACY_IMPORT
    }

    public ActionJournalEvent {
        if (eventId < 0) throw new IllegalArgumentException("eventId must be nonnegative");
        if (receiptId == null || !receiptId.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("receiptId must be a lowercase SHA-256 digest");
        if (attempt < 0) throw new IllegalArgumentException("attempt must be nonnegative");
        toStatus = Objects.requireNonNull(toStatus, "toStatus");
        source = Objects.requireNonNull(source, "source");
        errorCode = safeCode(errorCode);
        resultDigest = safeDigest(resultDigest);
        if (timestampEpochMillis <= 0) throw new IllegalArgumentException("timestamp must be positive");
    }

    private static String safeCode(String value) {
        String code = Objects.requireNonNullElse(value, "");
        return code.matches("[A-Z0-9_]{0,64}") ? code : "UNCLASSIFIED";
    }

    private static String safeDigest(String value) {
        String digest = Objects.requireNonNullElse(value, "");
        return digest.matches("[a-f0-9]{64}") ? digest : "";
    }
}
