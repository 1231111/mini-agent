package com.miniagent.agent.skill;

import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolResult;

/**
 * Boundary for a future prepared skill-root publisher. No implementation may
 * directly call legacy CRUD without modeling directory and audit effects. The
 * installed default is deliberately unavailable and has no configuration flag
 * or model-supplied capability that can enable mutation.
 */
@FunctionalInterface
public interface SkillMutationPublisher {
    ToolResult publish(SkillMutationIntent intent);

    static SkillMutationPublisher unavailable() { return Unavailable.INSTANCE; }

    final class Unavailable implements SkillMutationPublisher {
        private static final Unavailable INSTANCE = new Unavailable();
        private Unavailable() { }
        @Override public ToolResult publish(SkillMutationIntent intent) {
            return ToolResult.failure(ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                    "skill_manage requires a prepared skill publisher; no mutation was attempted", false);
        }
    }
}
