package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectObserver;
import java.util.Objects;
import java.util.concurrent.Callable;

/** Internal mutation; callers outside the registry package never receive this object. */
final class PreparedEffectAction {
    private final EffectContract contract;
    private final EffectObserver observer;
    private final EffectObserver.Snapshot before;
    private final Callable<ToolResult> dispatch;
    private final ToolResult rejected;
    private final Runnable discard;

    PreparedEffectAction(EffectContract contract, EffectObserver observer, EffectObserver.Snapshot before,
                         Callable<ToolResult> dispatch, ToolResult rejected, Runnable discard) {
        this.observer = Objects.requireNonNull(observer, "observer");
        if (rejected == null) {
            this.contract = Objects.requireNonNull(contract, "contract");
            this.before = Objects.requireNonNull(before, "before");
            this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        } else {
            if (dispatch != null) throw new IllegalArgumentException("rejected effect cannot dispatch");
            this.contract = contract;
            this.before = before;
            this.dispatch = null;
        }
        this.rejected = rejected;
        this.discard = Objects.requireNonNullElse(discard, () -> { });
    }

    static PreparedEffectAction reject(EffectObserver observer, ToolResult result) {
        return new PreparedEffectAction(null, observer, null, null,
                Objects.requireNonNull(result, "result"), () -> { });
    }
    boolean rejected() { return rejected != null; }
    ToolResult rejection() { return rejected; }
    EffectContract contract() { return contract; }
    EffectObserver observer() { return observer; }
    EffectObserver.Snapshot before() { return before; }
    ToolResult dispatch() throws Exception { return dispatch.call(); }
    void discard() { discard.run(); }
}
