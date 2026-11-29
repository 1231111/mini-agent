package com.miniagent.agent.permission;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Server-owned safety policy. Session settings and model output cannot override it. */
@Component
public class ToolRiskPolicy {
    public static final String DEFAULT_HUMAN_TOOLS = "exec_command,http_post,browser_click,browser_type,browser_press,browser_select,browser_set_checked,browser_upload,browser_evaluate,desktop_act,song_generate,delegate_task,skill_manage";
    private Set<String> alwaysHuman = parse(DEFAULT_HUMAN_TOOLS);

    @Value("${agent.permissions.always-human-tools:" + DEFAULT_HUMAN_TOOLS + "}")
    public void configure(String csv) { alwaysHuman = parse(csv); }

    public boolean requiresHuman(String tool) {
        return tool != null && (tool.startsWith("mcp__") || alwaysHuman.contains(tool.trim()));
    }

    public static Set<String> parse(String csv) {
        if (csv == null || csv.isBlank()) return Set.of();
        return Arrays.stream(csv.split("[,;]"))
                .map(String::trim).filter(value -> !value.isBlank()).collect(Collectors.toUnmodifiableSet());
    }
}
