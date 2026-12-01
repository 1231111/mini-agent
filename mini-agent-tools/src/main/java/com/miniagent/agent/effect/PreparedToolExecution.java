package com.miniagent.agent.effect;

import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolRegistry;
import java.util.Objects;

/** Result of one prepared mutation plus its paired read-only observation. */
public record PreparedToolExecution(ToolResult result, EffectContract contract,
                                    EffectObserver observer, EffectObserver.Snapshot before,
                                    EffectObserver.Snapshot after,
                                    EffectObserver.EffectObservation observation,
                                    ToolRegistry.CompletionHandle completionHandle) {
    public PreparedToolExecution(ToolResult result, EffectContract contract,
                                 EffectObserver observer, EffectObserver.Snapshot before,
                                 EffectObserver.Snapshot after,
                                 EffectObserver.EffectObservation observation) {
        this(result, contract, observer, before, after, observation, null);
    }

    public PreparedToolExecution {
        result = Objects.requireNonNull(result, "result");
        contract = Objects.requireNonNull(contract, "contract");
        observer = Objects.requireNonNull(observer, "observer");
        before = Objects.requireNonNull(before, "before");
        after = Objects.requireNonNull(after, "after");
        observation = Objects.requireNonNull(observation, "observation");
    }
}
