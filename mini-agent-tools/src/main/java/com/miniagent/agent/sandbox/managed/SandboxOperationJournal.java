package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxExecutionState;
import com.miniagent.agent.sandbox.spi.SandboxCleanupState;
import com.miniagent.agent.sandbox.spi.SandboxOperationStatus;
import com.miniagent.agent.sandbox.spi.SandboxProviderRegistry;
import com.miniagent.agent.sandbox.spi.SandboxSubmission;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Durable authority for provider dispatch. Reservation and dispatch intent are
 * distinct; once either is recovered, a crash must not submit that identity again.
 * Implementations commit independently of any surrounding application transaction.
 */
public interface SandboxOperationJournal {
    enum State {
        RESERVED, DISPATCH_INTENT, SUBMITTED, UNKNOWN, CANCEL_INTENT,
        QUEUED, RUNNING, CLEANUP_UNKNOWN, SUCCEEDED, FAILED, CANCELLED, EXPIRED;

        public boolean definitive() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == EXPIRED;
        }
    }
    record ProviderBinding(String providerId, String descriptorSha256, String acceptanceEvidenceSha256) {
        public ProviderBinding {
            if (providerId == null || !providerId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
                    || descriptorSha256 == null || !descriptorSha256.matches("[a-f0-9]{64}")
                    || acceptanceEvidenceSha256 == null || !acceptanceEvidenceSha256.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("sandbox provider binding is invalid");
        }
    }

    record Entry(long version, State state, SandboxExecutionRequest request, ProviderBinding provider,
                 String providerOperationId,
                 SandboxSubmission submission, SandboxOperationStatus observation,
                 boolean cancellationRequested, Instant createdAt, Instant updatedAt) {
        /** Source-compatible constructor for callers that do not provide a persisted operation binding. */
        public Entry(long version, State state, SandboxExecutionRequest request, ProviderBinding provider,
                     SandboxSubmission submission, SandboxOperationStatus observation,
                     boolean cancellationRequested, Instant createdAt, Instant updatedAt) {
            this(version, state, request, provider, operationId(submission, observation), submission, observation,
                    cancellationRequested, createdAt, updatedAt);
        }

        public Entry {
            if (version < 0 || state == null || request == null || provider == null || createdAt == null || updatedAt == null
                    || updatedAt.isBefore(createdAt)) throw new IllegalArgumentException("sandbox journal entry is invalid");
            if (submission != null && submission.operation() != null
                    && (!request.identity().equals(submission.operation().identity())
                    || !request.requestDigest().equals(submission.operation().requestDigest())
                    || !provider.providerId().equals(submission.operation().providerId())
                    || !submission.operation().operationId().equals(providerOperationId)))
                throw new IllegalArgumentException("sandbox submission differs from its durable request");
            if (observation != null && (!request.identity().equals(observation.identity())
                    || observation.operation() != null && (!provider.providerId().equals(observation.operation().providerId())
                    || !request.requestDigest().equals(observation.operation().requestDigest())
                    || !observation.operation().operationId().equals(providerOperationId))))
                throw new IllegalArgumentException("sandbox observation differs from its durable request");
            if (providerOperationId != null && !providerOperationId.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"))
                throw new IllegalArgumentException("sandbox provider operation id is invalid");
            boolean inconsistentState = switch (state) {
                case RESERVED, DISPATCH_INTENT -> submission != null || observation != null
                        || cancellationRequested || providerOperationId != null;
                case SUBMITTED -> submission == null || submission.disposition() != SandboxSubmission.Disposition.ACCEPTED
                        || observation != null || cancellationRequested;
                case CANCEL_INTENT -> !cancellationRequested;
                case UNKNOWN -> observation != null && observation.state() != SandboxExecutionState.UNKNOWN;
                default -> observation == null || !state.name().equals(observation.state().name());
            };
            if (inconsistentState)
                throw new IllegalArgumentException("sandbox journal state differs from its durable evidence");
        }
        public boolean definitive() {
            return state.definitive() && observation != null && observation.state().terminal()
                    && !observation.state().outcomeRequiresReconciliation()
                    && observation.receipt() != null && observation.receipt().cleanupState() == SandboxCleanupState.CONFIRMED;
        }

        private static String operationId(SandboxSubmission submission, SandboxOperationStatus observation) {
            if (observation != null && observation.operation() != null) return observation.operation().operationId();
            return submission == null || submission.operation() == null ? null : submission.operation().operationId();
        }
    }

    record Reservation(boolean newlyReserved, Entry entry) {
        public Reservation { Objects.requireNonNull(entry, "entry"); }
    }

    /** Unique idempotency key; a conflicting identity, request or provider is rejected. */
    Reservation reserve(SandboxExecutionRequest request, ProviderBinding provider);

    /** Only the complete original identity may retrieve a record. */
    Optional<Entry> find(SandboxExecutionIdentity identity);

    /** Commit the sole RESERVED→DISPATCH_INTENT transition before a new provider submit. */
    Entry markDispatchIntent(Entry expected);

    /** Compare-and-set; uncertain storage outcomes must fail closed. Never repeats provider submit. */
    Entry recordSubmission(Entry expected, SandboxSubmission submission);

    /** Recovered reservations may be observed; only a registry-issued request-bound observation can close a record. */
    Entry recordObservation(Entry expected, SandboxProviderRegistry.VerifiedObservation observation);

    /** Persist intent before contacting the provider; repeating the current intent is an idempotent read. */
    Entry requestCancellation(Entry expected);
}
