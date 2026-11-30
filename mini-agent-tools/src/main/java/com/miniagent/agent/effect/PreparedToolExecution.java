package com.miniagent.agent.effect;

import com.miniagent.agent.tool.ToolResult;
import java.util.Objects;

/** Result of one prepared mutation plus its paired read-only observation. */
public record PreparedToolExecution(ToolResult result, EffectContract contract,
                                    EffectObserver observer, EffectObserver.Snapshot before,
                                    EffectObserver.Snapshot after,
                                    EffectObserver.EffectObservation observation) {
    public PreparedToolExecution {
        result = Objects.requireNonNull(result, "result");
        contract = Objects.requireNonNull(contract, "contract");
        observer = Objects.requireNonNull(observer, "observer");
        before = Objects.requireNonNull(before, "before");
        after = Objects.requireNonNull(after, "after");
        observation = Objects.requireNonNull(observation, "observation");
    }
}
