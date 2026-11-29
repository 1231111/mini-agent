package com.miniagent.agent.execution;

import java.util.List;
import java.util.Optional;

public interface ActionJournal {
    String EFFECT_RETRY_NO_DISPATCH = "EFFECT_RETRY_NO_DISPATCH";
    String EFFECT_RETRY_VERIFIED_SANDBOX = "EFFECT_RETRY_VERIFIED_SANDBOX";

    /** Returns an execution permit only after its RUNNING receipt has durably committed. */
    record Claim(boolean acquired, ActionJournalEntry entry) {
        public Claim {
            java.util.Objects.requireNonNull(entry, "entry");
        }
    }

    /**
     * Atomically owns a new action or one explicitly retryable FAILED/TIMEOUT attempt.
     * Implementations without atomic ownership must fail closed, never emulate this
     * with latest()/append() outside a shared transaction or process lock.
     */
    default Claim claim(ActionJournalKey key, String toolName, String argumentsHash, boolean allowRetry) {
        throw new UnsupportedOperationException("ACTION_JOURNAL_ATOMIC_CLAIM_REQUIRED");
    }

    /**
     * Atomically quarantines the same side effect across different model call IDs.
     * Only a durably recorded no-dispatch result or an explicitly verified isolated
     * sandbox receipt may be retried. Host success and unverified failure require readback.
     */
    default Claim claimEffect(ActionJournalKey key, String toolName, String argumentsHash) {
        throw new UnsupportedOperationException("ACTION_JOURNAL_ATOMIC_EFFECT_CLAIM_REQUIRED");
    }

    static boolean permitsEffectRetry(ActionJournalEntry previous) {
        return previous != null
                && (previous.status() == ActionExecutionStatus.FAILED
                    && EFFECT_RETRY_NO_DISPATCH.equals(previous.errorCode())
                    || (previous.status() == ActionExecutionStatus.FAILED
                        || previous.status() == ActionExecutionStatus.SUCCEEDED)
                    && EFFECT_RETRY_VERIFIED_SANDBOX.equals(previous.errorCode()));
    }

    void append(ActionJournalEntry entry);
    Optional<ActionJournalEntry> latest(ActionJournalKey key);
    List<ActionJournalEntry> unresolved();

    /**
     * Explicit operator reconciliation for an unresolved receipt.  Implementations
     * must only allow a human decision to move RUNNING/UNKNOWN to a terminal
     * non-success state; this never replays the side effect automatically.
     */
    default Optional<ActionJournalEntry> reconcile(String receiptId,
                                                    ActionExecutionStatus resolution,
                                                    String note) {
        throw new UnsupportedOperationException("ACTION_JOURNAL_RECONCILIATION_UNSUPPORTED");
    }

    /** Bounded view for operator review; implementations should bound the query itself. */
    default List<ActionJournalEntry> unresolved(int limit) {
        int bounded = Math.max(1, Math.min(500, limit));
        return unresolved().stream().limit(bounded).toList();
    }

    /** Bounded page for operator review; database implementations should page in SQL. */
    default List<ActionJournalEntry> unresolved(int limit, int offset) {
        int boundedLimit = Math.max(1, Math.min(500, limit));
        int boundedOffset = Math.max(0, Math.min(1_000_000, offset));
        return unresolved().stream().skip(boundedOffset).limit(boundedLimit).toList();
    }
}
