package com.miniagent.agent.tool.impl;

import com.miniagent.agent.tool.ToolParamSchema;
import com.miniagent.agent.tool.ToolParams;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** The shell text runs only inside the configured offline worker, never on the host. */
@Data
@EqualsAndHashCode(callSuper = true)
public class SandboxExecParams extends ToolParams {
    public static final String TOOL_NAME = "sandbox_exec";
    public static final int DEFAULT_TIMEOUT_SECONDS = 120;
    public static final int MAX_TIMEOUT_SECONDS = 300;
    public static final int OUTER_MARGIN_SECONDS = 60;
    @ToolParamSchema(description = "在隔离Linux工作区副本内执行的sh命令；无网络、无宿主环境，修改不会回写原工作区", required = true)
    private String command;
    @ToolParamSchema(description = "总执行预算秒数，默认120，最大300；包括准备与执行", defaultValue = "120")
    private Integer timeout;
    @ToolParamSchema(description = "本次构建或测试的目的，用于审计，不授予额外权限")
    private String description;

    public int requestedTimeoutSeconds() {
        return Math.max(1, Math.min(MAX_TIMEOUT_SECONDS, timeout == null ? DEFAULT_TIMEOUT_SECONDS : timeout));
    }
    public static long timeoutOf(String json) {
        try { return fromJson(json, SandboxExecParams.class).requestedTimeoutSeconds(); }
        catch (Exception malformed) { return DEFAULT_TIMEOUT_SECONDS; }
    }
    public static long outerGateSecondsOf(String json) { return timeoutOf(json) + OUTER_MARGIN_SECONDS; }
}
