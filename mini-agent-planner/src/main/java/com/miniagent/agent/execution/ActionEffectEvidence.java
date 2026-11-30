package com.miniagent.agent.execution;

import com.miniagent.agent.effect.EffectObserver;
import java.util.Objects;

/** Digest-only file observation evidence bound to the exact durable operation and effect attempt. */
public record ActionEffectEvidence(ActionJournalKey operationKey, int operationAttempt,
                                   ActionJournalKey effectKey, int effectAttempt,
                                   String scopeDigest, String intentDigest, String observationNonce,
                                   String observerId, EffectObserver.Authority authority,
                                   EffectObserver.Snapshot before, EffectObserver.Snapshot after,
                                   EffectObserver.Outcome outcome, String reasonCode,
                                   boolean required, boolean dispatched) {
    public ActionEffectEvidence {
        operationKey = Objects.requireNonNull(operationKey, "operationKey");
        effectKey = Objects.requireNonNull(effectKey, "effectKey");
        if (operationKey.equals(effectKey)) throw new IllegalArgumentException("operation and effect receipts must differ");
        if (operationAttempt < 1 || effectAttempt < 1) throw new IllegalArgumentException("effect attempts must be positive");
        scopeDigest = digest(scopeDigest, "scopeDigest");
        intentDigest = digest(intentDigest, "intentDigest");
        observationNonce = Objects.requireNonNullElse(observationNonce, "");
        if (!observationNonce.matches("[A-Za-z0-9_-]{16,128}")) throw new IllegalArgumentException("invalid observation nonce");
        observerId = Objects.requireNonNullElse(observerId, "");
        if (!observerId.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("invalid observer id");
        authority = Objects.requireNonNull(authority, "authority");
        before = Objects.requireNonNull(before, "before");
        outcome = Objects.requireNonNull(outcome, "outcome");
        reasonCode = Objects.requireNonNullElse(reasonCode, "");
        if (!reasonCode.matches("[A-Z0-9_]{1,128}")) throw new IllegalArgumentException("invalid observation reason code");
        validateBinding(before, intentDigest, observationNonce, observerId);
        if (after != null) {
            validateBinding(after, intentDigest, observationNonce, observerId);
            if (!before.ownerId().equals(after.ownerId())
                    || !before.workspaceIdentity().equals(after.workspaceIdentity())
                    || !before.targetIdentity().equals(after.targetIdentity()))
                throw new IllegalArgumentException("paired observation scope mismatch");
        }
        if (outcome == EffectObserver.Outcome.APPLIED && (!dispatched || after == null
                || authority != EffectObserver.Authority.AUTHORITATIVE || !before.observed() || !after.observed()))
            throw new IllegalArgumentException("APPLIED requires paired authoritative dispatched observations");
        if (after == null && (dispatched || outcome != EffectObserver.Outcome.INDETERMINATE
                || !reasonCode.equals("PREPARED")))
            throw new IllegalArgumentException("only a non-dispatched PREPARED record may omit post observation");
        if (after != null && !dispatched)
            throw new IllegalArgumentException("post observation requires a dispatched operation");
        if (required && !before.observed())
            throw new IllegalArgumentException("required effect evidence needs an authoritative pre-observation");
    }

    /** Validate the exact pre-dispatch record before the journal commits it. */
    public void requirePreObservation() {
        if (after != null || dispatched || outcome != EffectObserver.Outcome.INDETERMINATE
                || !reasonCode.equals("PREPARED") || (authority == EffectObserver.Authority.AUTHORITATIVE) != before.authoritative())
            throw new IllegalArgumentException("invalid pre-observation record");
    }

    public boolean isPreObservation() {
        return after == null && !dispatched && outcome == EffectObserver.Outcome.INDETERMINATE
                && reasonCode.equals("PREPARED");
    }

    /** Validate post evidence against the exact operation snapshot that is being transitioned. */
    public void requireTerminal(ActionJournalEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (!operationKey.equals(entry.key()) || operationAttempt != entry.attempt() || !entry.status().terminal())
            throw new IllegalArgumentException("effect evidence does not match terminal operation receipt");
        if (after == null || !dispatched) throw new IllegalArgumentException("terminal effect evidence requires post observation");
    }

    public void requireTerminals(ActionJournalEntry operationTerminal, ActionJournalEntry effectTerminal) {
        requireTerminal(operationTerminal);
        Objects.requireNonNull(effectTerminal, "effectTerminal");
        if (!effectKey.equals(effectTerminal.key()) || effectAttempt != effectTerminal.attempt()
                || !effectTerminal.status().terminal())
            throw new IllegalArgumentException("effect evidence does not match terminal effect receipt");
        if (operationTerminal.status() != effectTerminal.status())
            throw new IllegalArgumentException("operation and effect receipt terminal states must match");
        if (required && (authority != EffectObserver.Authority.AUTHORITATIVE
                || outcome != EffectObserver.Outcome.APPLIED)
                && (operationTerminal.status() != ActionExecutionStatus.UNKNOWN
                    || effectTerminal.status() != ActionExecutionStatus.UNKNOWN))
            throw new IllegalArgumentException("unverified required effect must remain UNKNOWN");
    }

    /** Effect observation is never execution or retry authority. */
    public boolean grantsRetryAuthority() { return false; }

    private static void validateBinding(EffectObserver.Snapshot snapshot, String intent, String nonce, String observer) {
        if (!intent.equals(snapshot.intentDigest()) || !nonce.equals(snapshot.observationNonce())
                || !observer.equals(snapshot.observerId())) throw new IllegalArgumentException("observation binding mismatch");
    }

    private static String digest(String value, String name) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException(name + " must be a SHA-256 digest");
        return value;
    }
}
