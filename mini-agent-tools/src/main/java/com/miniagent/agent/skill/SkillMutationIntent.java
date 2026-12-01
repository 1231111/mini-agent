package com.miniagent.agent.skill;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** Immutable proposed input only. This value grants no filesystem or mutation authority. */
public record SkillMutationIntent(String action, String name, String description, String content,
                                  String category, String oldText, String newText) {
    public SkillMutationIntent {
        action = Objects.requireNonNullElse(action, "").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("create", "edit", "patch", "delete").contains(action))
            throw new IllegalArgumentException("unknown skill mutation action");
        String nameError = SkillContentPolicy.validateName(name);
        if (nameError != null) throw new IllegalArgumentException(nameError);
        requireBounded(description, SkillContentPolicy.MAX_DESCRIPTION_CHARS, "description");
        requireBounded(content, SkillContentPolicy.MAX_SKILL_BYTES, "content");
        requireBounded(oldText, SkillContentPolicy.MAX_PATCH_TEXT_CHARS, "old_text");
        requireBounded(newText, SkillContentPolicy.MAX_PATCH_TEXT_CHARS, "new_text");
        if (category != null && !category.isBlank() && !com.miniagent.common.SafeSegments.isValid(category))
            throw new IllegalArgumentException("skill category must be a single safe path segment");
    }

    private static void requireBounded(String value, int maxChars, String field) {
        if (value != null && value.length() > maxChars)
            throw new IllegalArgumentException("skill " + field + " exceeds input budget");
    }
}
