package com.miniagent.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class BuiltinCapabilityDiscoveryTest {
    private final ObjectMapper json = new ObjectMapper();

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.register("search_code", "bounded source search", Map.of(), ignored -> "hit");
        registry.register("write_file", "write artifact", Map.of(), ignored -> "written");
        BuiltinTools tools = new BuiltinTools();
        ReflectionTestUtils.setField(tools, "registry", registry);
        ReflectionTestUtils.setField(tools, "capabilityRegistry", new CapabilityRegistry(registry));
        ReflectionTestUtils.invokeMethod(tools, "registerCapabilityDiscovery");
        return registry;
    }

    @Test
    void exactDemandAndCapabilityReturnRegisteredCandidatesWithRealSchema() throws Exception {
        ToolRegistry registry = registry();
        ToolResult exact = registry.executeResult("capability_discover", "{\"tools\":[\"search_code\"]}");
        assertThat(exact.isSuccess()).isTrue();
        assertThat(json.readTree(exact.rawText()).path("tools").get(0).asText()).isEqualTo("search_code");
        ToolResult family = registry.executeResult("capability_discover", "{\"capability\":\"file_read\"}");
        assertThat(family.isSuccess()).isTrue();
        assertThat(family.rawText()).contains("search_code").doesNotContain("write_file");
    }

    @Test
    void unknownDemandNeverFallsBackToGeneralAndMalformedNamesFail() {
        ToolRegistry registry = registry();
        for (String args : new String[]{"{}", "{\"capability\":\"made_up\"}",
                "{\"tools\":[\"missing\"]}", "{\"tools\":[]}", "{\"tools\":[1]}"}) {
            ToolResult result = registry.executeResult("capability_discover", args);
            assertThat(result.isSuccess()).as(args).isFalse();
            assertThat(result.rawText()).doesNotContain("\"tools\":[\"write_file\"");
        }
    }
}
