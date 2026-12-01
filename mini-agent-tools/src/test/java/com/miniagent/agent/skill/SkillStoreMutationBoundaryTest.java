package com.miniagent.agent.skill;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolErrorCode;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** Skill CRUD contract; verifies bounded canonical writes and safe deletion. */
class SkillStoreMutationBoundaryTest {
    @TempDir Path root;

    @Test
    void crudUsesAtomicFilePublicationAndKeepsPathTraversalOut() throws Exception {
        SkillStore store = new SkillStore(root);
        var created = store.createSkill("demo-skill", "demo", "# Demo\n\nUse this skill.", null);
        assertThat(created.get("success")).isEqualTo(true);
        Path target = root.resolve("demo-skill").resolve("SKILL.md");
        assertThat(Files.readString(target)).contains("Use this skill.");

        var edited = store.editSkill("demo-skill", "# Updated\n\nUpdated body.");
        assertThat(edited.get("success")).isEqualTo(true);
        assertThat(Files.readString(target)).contains("Updated body.");

        var patched = store.patchSkill("demo-skill", "Updated body.", "Patched body.");
        assertThat(patched.get("success")).isEqualTo(true);
        assertThat(Files.readString(target)).contains("Patched body.");

        assertThat(store.editSkill("../demo-skill", "# must reject").get("success")).isEqualTo(false);
        assertThat(store.deleteSkill("../demo-skill").get("success")).isEqualTo(false);
        assertThat(Files.exists(target)).isTrue();

        var deleted = store.deleteSkill("demo-skill");
        assertThat(deleted.get("success")).isEqualTo(true);
        assertThat(Files.exists(target)).isFalse();
    }

    @Test
    void modelFacingMutationAlwaysFailsClosedWhileListAndViewRemainAvailable() throws Exception {
        SkillStore store = new SkillStore(root);
        assertThat(store.createSkill("existing", "demo", "# Existing\n\nOriginal body.", null).get("success"))
                .isEqualTo(true);
        Map<String, String> before = snapshot();
        ToolRegistry registry = new ToolRegistry();
        BuiltinTools tools = new BuiltinTools();
        ReflectionTestUtils.setField(tools, "registry", registry);
        ReflectionTestUtils.setField(tools, "skillStore", store);
        ReflectionTestUtils.invokeMethod(tools, "registerSkillTools");
        for (String action : new String[]{"create", "edit", "patch", "delete"}) {
            var result = registry.executeResult("skill_manage", "{\"action\":\"" + action
                    + "\",\"name\":\"existing\",\"content\":\"new body\",\"old_text\":\"Original\",\"new_text\":\"New\"}");
            assertThat(result.errorCode()).as(action).isEqualTo(ToolErrorCode.DEPENDENCY_UNAVAILABLE);
            assertThat(result.isSuccess()).isFalse();
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(registry.executeResult("skill_list", "{}").isSuccess()).isTrue();
        assertThat(registry.executeResult("skill_view", "{\"name\":\"existing\"}").legacyText()).contains("Original body.");
        assertThat(java.util.Arrays.stream(SkillStore.class.getDeclaredMethods())
                .filter(method -> java.util.Set.of("createSkill", "editSkill", "patchSkill", "deleteSkill").contains(method.getName())))
                .allSatisfy(method -> assertThat(Modifier.isPublic(method.getModifiers())).isFalse());
    }

    private Map<String, String> snapshot() throws Exception {
        Map<String, String> result = new TreeMap<>();
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(Files::isRegularFile).toList())
                result.put(root.relativize(path).toString(), Files.readString(path));
        }
        return result;
    }
}
