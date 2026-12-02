package com.miniagent.agent.planner;

import com.miniagent.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GoalCompilerRequiredToolsTest {
    private final GoalCompiler compiler = new GoalCompiler(new PlannerProperties());

    private String graph(String extra) {
        return "{\"nodes\":[{\"id\":\"inspect\",\"name\":\"Inspect source\",\"capability\":\"file_read\","
                + "\"doneWhen\":{\"type\":\"note_required\"}" + extra + "}]}";
    }

    @Test
    void parsesBothSpellingsAndPreservesRequirementsInCorrectionContext() throws Exception {
        for (String field : List.of("requiredTools", "required_tools")) {
            TaskGraph parsed = compiler.parseGraph(graph(",\"" + field + "\":[\"inspect_symbol\",\"mcp__repo__lookup\",\"inspect_symbol\"]"));
            assertThat(parsed.byId("inspect").requiredTools()).containsExactly("inspect_symbol", "mcp__repo__lookup");
            assertThat(GoalCompiler.rejectedGraphPrompt(parsed)).contains("requiredTools", "inspect_symbol");
        }
        assertThat(compiler.parseGraph(graph("")).byId("inspect").requiredTools()).isEmpty();
        assertThat(compiler.parseGraph(graph(",\"requiredTools\":[]")).byId("inspect").requiredTools()).isEmpty();
    }

    @Test
    void rejectsMalformedDeclarationsInsteadOfCoercingOrDroppingThem() {
        for (String extra : List.of(",\"requiredTools\":null", ",\"requiredTools\":\"read_file\"",
                ",\"requiredTools\":{}", ",\"requiredTools\":[1]", ",\"requiredTools\":[null]",
                ",\"requiredTools\":[\"\"]", ",\"requiredTools\":[\"搜索\"]",
                ",\"requiredTools\":[\"read file\"]", ",\"requiredTools\":[],\"required_tools\":[]",
                ",\"requiredTools\":null,\"required_tools\":[]",
                ",\"requiredTools\":[" + String.join(",", java.util.Collections.nCopies(17, "\"read_file\"")) + "]")) {
            assertThatThrownBy(() -> compiler.parseGraph(graph(extra))).as(extra)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void compilerSeesActualRegisteredNamesAndExplainsThatRequirementsDoNotGrantPermissions() {
        ToolRegistry registry = new ToolRegistry();
        registry.register("inspect_symbol", "Locate a symbol\nwithout modifying files", Map.of(), ignored -> "ok");
        ReflectionTestUtils.setField(compiler, "toolRegistry", registry);
        assertThat(compiler.registeredToolCatalogPrompt()).contains("inspect_symbol", "Locate a symbol", "sideEffect")
                .doesNotContain("\"name\":\"search_code\"");
        assertThat(GoalCompiler.compilerSystem()).contains("requiredTools", "最多16个", "不授予权限", "完整工具需求");
        assertThat((String) ReflectionTestUtils.invokeMethod(compiler, "compilerSystemForCurrentTime"))
                .contains("inspect_symbol", "requiredTools");
    }
}
