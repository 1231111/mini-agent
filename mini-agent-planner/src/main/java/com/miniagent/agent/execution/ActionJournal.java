package com.miniagent.agent.execution;

import java.util.List;
import java.util.Optional;

public interface ActionJournal {
    String EFFECT_RETRY_NO_DISPATCH = "EFFECT_RETRY_NO_DISPATCH";
    String EFFECT_RETRY_VERIFIED_SANDBOX = "EFFECT_RETRY_VERIFIED_SANDBOX";
    int MAX_HISTORY_PAGE_SIZE = 200;
    int MAX_HISTORY_OFFSET = 1_000_000;

    /** Returns an execution permit only after its RUNNING receipt has durably committed. */
    record Claim(boolean acquired, ActionJournalEntry entry) {
        public Claim {
            java.util.Objects.requireNonNull(entry, "entry");
        }
    }

    /** Exact durable queue ownership to validate in the same transaction as admission. */
    record GoalClaim(String goalId, String leaseToken, String sessionId, long userId, String tenantId,
                     long taskId, String executionId, String roundId) {
        public GoalClaim {
            if (goalId == null || goalId.isBlank() || leaseToken == null || leaseToken.isBlank()
                    || sessionId == null || sessionId.isBlank() || userId <= 0 || tenantId == null || tenantId.isBlank()
                    || taskId < 0 || executionId == null || executionId.isBlank() || roundId == null || roundId.isBlank())
                throw new IllegalArgumentException("GOAL_DISPATCH_IDENTITY_REQUIRED");
        }
    }

    record GoalAdmission(Claim operation, Claim effect, String admissionId) {
        public GoalAdmission {
            java.util.Objects.requireNonNull(operation, "operation");
            if (admissionId == null || admissionId.isBlank()) throw new IllegalArgumentException("GOAL_ADMISSION_ID_REQUIRED");
        }
    }

    /** The claim was checked under lock and no receipt or handler was admitted. */
    final class GoalClaimRevokedException extends RuntimeException {
        public GoalClaimRevokedException() { super("GOAL_CLAIM_REVOKED"); }
    }

    /** Atomically verify the queue claim and commit the operation/effect receipts and admission. */
    default GoalAdmission claimForGoal(GoalClaim goal, ActionJournalKey operation, String tool,
                                       String argumentsHash, boolean allowRetry,
                                       ActionJournalKey effect, String effectHash) {
        throw new UnsupportedOperationException("ATOMIC_GOAL_ADMISSION_REQUIRED");
    }

    /** Commit all receipts and admission status together; uncertain or live workers stay quarantined. */
    default void finishGoal(GoalAdmission admission, ActionJournalEntry operation, ActionJournalEntry effect,
                            ActionEffectEvidence evidence, boolean handlerExitedOrNeverStarted) {
        throw new UnsupportedOperationException("ATOMIC_GOAL_COMPLETION_REQUIRED");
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

    /** Persist a pre-observation only for the exact RUNNING operation/effect attempts before mutation dispatch. */
    default void recordEffectPre(ActionEffectEvidence evidence) {
        throw new UnsupportedOperationException("ACTION_JOURNAL_EFFECT_EVIDENCE_REQUIRED");
    }

    /** Atomically commit operation terminal snapshot, transition event and its paired post-observation evidence. */
    default void appendWithEffectEvidence(ActionJournalEntry operationTerminal,
                                          ActionJournalEntry effectTerminal,
                                          ActionEffectEvidence evidence) {
        throw new UnsupportedOperationException("ACTION_JOURNAL_EFFECT_EVIDENCE_REQUIRED");
    }
    Optional<ActionJournalEntry> latest(ActionJournalKey key);
    List<ActionJournalEntry> unresolved();

    /** Link the exact two committed RUNNING attempts before the sandbox provider can be dispatched. */
    default void bindSandboxOperation(SandboxOperationCorrelation correlation) {
        throw new UnsupportedOperationException("SANDBOX_CORRELATION_PERSISTENCE_REQUIRED");
    }

    /** Resolve only the original identity for one trusted effect attempt; the selector grants no authority. */
    default Optional<SandboxOperationCorrelation> sandboxOperation(ActionJournalKey effect, int effectAttempt) {
        throw new UnsupportedOperationException("SANDBOX_CORRELATION_PERSISTENCE_REQUIRED");
    }

    default Optional<SandboxOperationCorrelation> sandboxOperationByReceipt(String effectReceiptId, int effectAttempt) {
        throw new UnsupportedOperationException("SANDBOX_CORRELATION_PERSISTENCE_REQUIRED");
    }

    /** Atomically settle the paired original attempts using coordinator-issued, freshly revalidated authority. */
    default void resolveManagedSandboxOutcome(SandboxOperationResolution resolution) {
        throw new UnsupportedOperationException("SANDBOX_RECONCILIATION_ATOMIC_SETTLEMENT_REQUIRED");
    }

    /**
     * Return an SQL-bounded, append-only view of state transitions for a receipt.
     * Production implementations must validate the opaque receipt digest and enforce
     * both bounds in the backing query. Implementations that cannot provide durable
     * history fail closed instead of manufacturing a partial view.
     */
    default List<ActionJournalEvent> history(String receiptId, int limit, int offset) {
        throw new UnsupportedOperationException("ACTION_JOURNAL_HISTORY_UNSUPPORTED");
    }

    /**
     * Explicit operator reconciliation for an unresolved receipt.  Implementations
     * must only allow a human decision to move UNKNOWN to a terminal non-success
     * state. RUNNING can still have a live worker and cannot be reconciled without
     * a separate, verifiable worker termination and fencing protocol.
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
