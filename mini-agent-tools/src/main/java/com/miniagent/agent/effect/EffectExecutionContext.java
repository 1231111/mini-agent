package com.miniagent.agent.effect;

import com.miniagent.agent.effect.EffectContract.AuthorizedWorkspace;
import java.util.Objects;

/** Trusted per-dispatch context installed by the planner after authorization and resource locking. */
public record EffectExecutionContext(boolean required, AuthorizedWorkspace workspace,
                                     EffectObserver observer, String scopeDigest,
                                     PreObservationCommitter preObservationCommitter,
                                     PreparationDispatchBoundary preparationDispatchBoundary) {
    @FunctionalInterface
    public interface PreObservationCommitter {
        void commit(EffectContract contract, EffectObserver.Snapshot before) throws Exception;
    }

    @FunctionalInterface
    public interface PreparationDispatchBoundary {
        /** Mark that an external preparation may have crossed its provider boundary. */
        void begin();

        static PreparationDispatchBoundary reject() {
            return () -> { throw new IllegalStateException("EXTERNAL_PREPARATION_BOUNDARY_UNAVAILABLE"); };
        }
    }

    public EffectExecutionContext(boolean required, AuthorizedWorkspace workspace,
                                  EffectObserver observer, String scopeDigest,
                                  PreObservationCommitter preObservationCommitter) {
        this(required, workspace, observer, scopeDigest, preObservationCommitter,
                PreparationDispatchBoundary.reject());
    }

    public EffectExecutionContext {
        workspace = Objects.requireNonNull(workspace, "workspace");
        observer = Objects.requireNonNull(observer, "observer");
        preObservationCommitter = Objects.requireNonNull(preObservationCommitter, "preObservationCommitter");
        preparationDispatchBoundary = Objects.requireNonNull(preparationDispatchBoundary,
                "preparationDispatchBoundary");
        if (scopeDigest == null || !scopeDigest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("scopeDigest must be a SHA-256 digest");
    }

    /** Enter the caller-supplied boundary; the trusted caller owns one-shot admission. */
    public void beginExternalPreparation() {
        preparationDispatchBoundary.begin();
    }
}
