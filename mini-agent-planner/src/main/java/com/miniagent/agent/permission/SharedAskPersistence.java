package com.miniagent.agent.permission;

import com.miniagent.agent.tool.RegistrationIdentity;
import com.miniagent.common.context.OwnerContext;

import java.util.List;
import java.util.Optional;

/** Shared single-invocation approvals. Durable state never resumes a dead execution. */
public interface SharedAskPersistence {
    enum Status { PENDING, APPROVED, DENIED, CONSUMED, EXPIRED }
    enum DecisionSource { NONE, HUMAN, AUTO_RELEASE }
    record State(AskGrant grant, Status status, String waiterToken, long leaseUntilMillis, long version,
                 DecisionSource decisionSource) {
        public State(AskGrant grant, Status status, String waiterToken, long leaseUntilMillis, long version) {
            this(grant, status, waiterToken, leaseUntilMillis, version, DecisionSource.NONE);
        }
        public State { decisionSource = decisionSource == null ? DecisionSource.NONE : decisionSource; }
        public boolean live(long now) {
            return !grant.expired(now) && waiterToken != null && leaseUntilMillis > now;
        }
        public State next(Status nextStatus, String owner, long lease) {
            return new State(grant, nextStatus, owner, lease, version + 1, decisionSource);
        }
        public State next(Status nextStatus, String owner, long lease, DecisionSource source) {
            return new State(grant, nextStatus, owner, lease, version + 1, source);
        }
    }
    boolean insert(String sessionId, State initial);
    Optional<State> load(String sessionId, String grantToken);
    boolean compareAndSet(String sessionId, State expected, State next);
    List<State> pending(String sessionId);
    void delete(String sessionId);

    default boolean insert(String sessionId, State initial, OwnerContext owner) {
        throw new UnsupportedOperationException("OWNER_BOUND_APPROVAL_REQUIRED");
    }
    default Optional<State> load(String sessionId, String grantToken, OwnerContext owner) {
        throw new UnsupportedOperationException("OWNER_BOUND_APPROVAL_REQUIRED");
    }
    default boolean compareAndSet(String sessionId, State expected, State next, OwnerContext owner) {
        throw new UnsupportedOperationException("OWNER_BOUND_APPROVAL_REQUIRED");
    }
    default List<State> pending(String sessionId, OwnerContext owner) {
        throw new UnsupportedOperationException("OWNER_BOUND_APPROVAL_REQUIRED");
    }

    record StandingGrant(String toolName, RegistrationIdentity identity) {
        public StandingGrant {
            if (toolName == null || toolName.isBlank() || identity == null)
                throw new IllegalArgumentException("standing grant binding is required");
        }
    }

    /** Atomically approve the live waiter and persist its bound standing grant. */
    default Optional<AskGrant> approveWithStanding(String sessionId, String token, String expectedTool, OwnerContext owner) {
        throw new UnsupportedOperationException("ATOMIC_STANDING_APPROVAL_REQUIRED");
    }
    default boolean hasStanding(String sessionId, String tool, RegistrationIdentity identity, OwnerContext owner) {
        throw new UnsupportedOperationException("BOUND_STANDING_APPROVAL_REQUIRED");
    }
    default boolean revokeStanding(String sessionId, String tool, OwnerContext owner) {
        throw new UnsupportedOperationException("BOUND_STANDING_APPROVAL_REQUIRED");
    }
    default List<StandingGrant> standing(String sessionId, OwnerContext owner) {
        throw new UnsupportedOperationException("BOUND_STANDING_APPROVAL_REQUIRED");
    }
}
