package com.miniagent.agent.sandbox.spi;

/** UNKNOWN is a first-class remote outcome; callers must reconcile it and must never infer non-dispatch. */
public enum SandboxExecutionState {
    QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED, EXPIRED, UNKNOWN, CLEANUP_UNKNOWN;

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == EXPIRED
                || this == UNKNOWN || this == CLEANUP_UNKNOWN;
    }

    public boolean outcomeRequiresReconciliation() { return this == UNKNOWN || this == CLEANUP_UNKNOWN; }
}
