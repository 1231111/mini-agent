package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectExecutionContext;

/** Registration-time factory; only the registry can retain or invoke this reference. */
@FunctionalInterface
interface PreparedEffectActionFactory {
    PreparedEffectAction prepare(String argumentsJson, EffectExecutionContext context) throws Exception;
}
