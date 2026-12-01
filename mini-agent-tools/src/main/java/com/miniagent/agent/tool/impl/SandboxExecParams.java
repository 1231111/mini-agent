package com.miniagent.agent.tool.impl;

import com.miniagent.agent.tool.ToolParamSchema;
import com.miniagent.agent.tool.ToolParams;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** Python source executes in a no-preopen WASI instance, never in a host shell. */
@Data
@EqualsAndHashCode(callSuper = true)
public class SandboxExecParams extends ToolParams {
    public static final String TOOL_NAME = "sandbox_exec";
    public static final int DEFAULT_TIMEOUT_SECONDS = 120;
    public static final int MAX_TIMEOUT_SECONDS = 300;
    public static final int OUTER_MARGIN_SECONDS = 60;
    @ToolParamSchema(description = "完整Python源代码，使用Wasmtime/WASI离线执行；不是shell命令。没有宿主文件、网络或进程权限；所需代码和数据须显式包含，结果写到stdout", required = true)
    private String command;
    @ToolParamSchema(description = "可选Python候选源码，供冻结的command验收程序通过candidate命名空间调用；纠错时只改candidate，不能改验收程序。仅支持WASI执行。", required = false)
    private String candidate;
    @ToolParamSchema(description = "总调用预算秒数，默认120，最大300；当前Wasmtime执行（含排队）最多60秒，超出部分不会扩大沙箱上限", defaultValue = "120")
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
