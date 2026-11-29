package com.miniagent.agent.permission;

import java.util.List;
import java.util.Optional;

/** Shared single-invocation approvals. Durable state never resumes a dead execution. */
public interface SharedAskPersistence {
    enum Status { PENDING, APPROVED, DENIED, CONSUMED, EXPIRED }
    record State(AskGrant grant, Status status, String waiterToken, long leaseUntilMillis, long version) {
        public boolean live(long now) {
            return !grant.expired(now) && waiterToken != null && leaseUntilMillis > now;
        }
        public State next(Status nextStatus, String owner, long lease) {
            return new State(grant, nextStatus, owner, lease, version + 1);
        }
    }
    boolean insert(String sessionId, State initial);
    Optional<State> load(String sessionId, String grantToken);
    boolean compareAndSet(String sessionId, State expected, State next);
    List<State> pending(String sessionId);
    void delete(String sessionId);
}
