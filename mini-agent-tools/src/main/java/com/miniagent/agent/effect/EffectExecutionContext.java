package com.miniagent.agent.effect;

import com.miniagent.agent.effect.EffectContract.AuthorizedWorkspace;
import java.util.Objects;

/** Trusted per-dispatch context installed by the planner after authorization and resource locking. */
public record EffectExecutionContext(boolean required, AuthorizedWorkspace workspace,
                                     EffectObserver observer, String scopeDigest,
                                     PreObservationCommitter preObservationCommitter) {
    @FunctionalInterface
    public interface PreObservationCommitter {
        void commit(EffectContract contract, EffectObserver.Snapshot before) throws Exception;
    }

    public EffectExecutionContext {
        workspace = Objects.requireNonNull(workspace, "workspace");
        observer = Objects.requireNonNull(observer, "observer");
        preObservationCommitter = Objects.requireNonNull(preObservationCommitter, "preObservationCommitter");
        if (scopeDigest == null || !scopeDigest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("scopeDigest must be a SHA-256 digest");
    }
}
