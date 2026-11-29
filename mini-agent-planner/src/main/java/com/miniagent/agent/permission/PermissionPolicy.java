package com.miniagent.agent.permission;

import com.miniagent.agent.tool.impl.SongGenerateParams;
import com.miniagent.common.permission.ExecPolicy;

import java.util.Set;
import java.util.Objects;

/**
 * 权限策略：Plan 只读工具集、Ask 危险工具集、exec_command 三档策略。
 */
public final class PermissionPolicy {

    private PermissionPolicy() {}

    /** 终端命令执行工具名。多处判定要用，抽出来免得拼错。 */
    public static final String EXEC_TOOL = "exec_command";

    /** Plan 未批准前允许的工具（探索 + 计划，禁止写/执行/生图） */
    public static final Set<String> PLAN_SAFE_TOOLS = Set.of(
            "todo", "memory", "capability_discover",
            "skill_list", "skill_view",
            "read_file", "list_files", "read_package", "image_inspect",
            "search_code", "ast_search", "codebase_search",
            "web_search", "web_extract", "http_get",
            "browser_navigate", "browser_snapshot", "browser_screenshot", "browser_close",
            "browser_form_inspect", "browser_form_verify",
            "desktop_observe", "desktop_release"
    );

    /** Ask 模式下需用户确认的危险工具 */
    public static final Set<String> ASK_DANGEROUS_TOOLS = Set.of(
            EXEC_TOOL, "sandbox_exec", "http_post",
            "write_file", "edit_file", "undo_last_file_change",
            "browser_click", "browser_type", "browser_press", "browser_scroll",
            "browser_select", "browser_set_checked", "browser_upload",
            "browser_evaluate", "browser_extract_text",
            "browser_clear_session",
            // Skills persist across sessions and are injected into future prompts.
            // Treat their CRUD surface like file editing: it must never be silently
            // writable by the model in the default ASK policy.
            "skill_manage",
            SongGenerateParams.TOOL_NAME,
            "delegate_task", "desktop_act"
    );

    public static boolean isPlanSafe(String toolName) {
        return Objects.nonNull(toolName) && PLAN_SAFE_TOOLS.contains(toolName);
    }

    public static boolean isAskDangerous(String toolName) {
        if (Objects.isNull(toolName)) {
            return false;
        }
        // MCP 外部工具默认视为危险（需 Ask 确认或 Plan 批准）
        if (toolName.startsWith("mcp__")) {
            return true;
        }
        return ASK_DANGEROUS_TOOLS.contains(toolName);
    }

    /**
     * 结合会话模式算出 exec_command 的最终生效策略。
     *
     * <p><b>exec 策略是用户对"模型发起的命令"的独立显式控制，会话模式不得提升它。</b>
     * 曾经的实现让 {@link PermissionMode#ACCEPT_EDITS}（UI 文案"自动编辑"）把任何档位提升为
     * {@link ExecPolicy#ALLOW}，于是用户为了"别弹编辑确认"切一个模式，就顺带把任意命令执行
     * 变成了免批 —— 与本类 {@link ExecPolicy} 的注释（"ACCEPT_EDITS 的含义是'别问我'，
     * 不是'我允许你执行命令'"）直接矛盾，也让 prod 档的 ask 形同虚设。
     * 想免批执行命令请显式把 exec 策略切成 allow，而不是靠会话模式"顺带"获得。</p>
     *
     * <p>唯一保留的硬约束仍是：{@code configured=BLOCK} 谁都提升不了。</p>
     */
    public static ExecPolicy effectiveExecPolicy(PermissionMode mode, ExecPolicy configured) {
        return Objects.isNull(configured) ? ExecPolicy.ASK : configured;
    }

    /** 该工具此刻是否被 exec 策略硬禁止（拒绝执行，不给批准入口）。 */
    public static boolean isExecBlocked(String toolName, ExecPolicy effectiveExecPolicy) {
        return EXEC_TOOL.equals(toolName) && effectiveExecPolicy == ExecPolicy.BLOCK;
    }

    /**
     * 是否处于「全自动」：**自动编辑（{@link PermissionMode#ACCEPT_EDITS}）+ 自动确认（{@link ConfirmPolicy#AUTO}）同时开启**。
     *
     * <p>这是产品规则，不是性能优化：用户把这两个开关都打开，表达的是「这条任务我不要被打断」，
     * 因此后续任何一步都不应再弹授权框，包括运行中切换设置之后的步骤。
     * 判定必须集中在这里 —— 散落到各个工具里写一遍，就会出现「某些工具还问、某些不问」的
     * 半实现状态，用户看到的就是同一个开关在不同步骤上行为不一致。</p>
     *
     * <p>两个开关单独开启都<b>不</b>构成全自动：
     * 只开「自动编辑」只跳过编辑类工具的二次询问；只开「自动确认」只跳过待办危险步确认。
     * 这一点由 {@code acceptEditsMustNotPromoteExecPolicyToAllow} 等回归锁守着。</p>
     *
     * <p>全自动也<b>不</b>越过这些硬约束：
     * <ul>
     *   <li>{@code exec-policy=block}：由 {@link #isExecBlocked} 在调用方先行拒绝，没有批准入口；</li>
     *   <li>{@link PermissionMode#READ_ONLY}：只读白名单之外一律要授权（枚举上也不可能同时是 ACCEPT_EDITS）；</li>
     *   <li>命令级黑名单 / 危险模式 / 注入检测：在 {@code ToolExecutionGuards} 里，与授权档位无关，永远生效。</li>
     * </ul>
     */
    public static boolean isFullAuto(PermissionMode mode, ConfirmPolicy confirmPolicy) {
        return mode == PermissionMode.ACCEPT_EDITS
                && (confirmPolicy == null ? ConfirmPolicy.DANGEROUS : confirmPolicy) == ConfirmPolicy.AUTO;
    }

    /**
     * 执行前是否必须有本会话 grant。
     *
     * <p>传进来的 {@code effectiveExecPolicy} 必须是 {@link #effectiveExecPolicy} 的结果
     * （已经计入会话模式），不要传原始配置值。</p>
     *
     * <p>BLOCK 不在这里处理：它的语义是"直接拒绝"，不是"弹批准"。
     * 调用方必须先问 {@link #isExecBlocked}（见 {@code ToolPipeline}）。
     * 这里返回 false 只是"不产生批准入口"，不代表放行。</p>
     */
    public static boolean needsSessionGrant(
            PermissionMode mode, String toolName, ExecPolicy effectiveExecPolicy,
            ConfirmPolicy confirmPolicy) {
        if (Objects.isNull(toolName)) {
            return false;
        }
        boolean isExec = EXEC_TOOL.equals(toolName);
        ExecPolicy exec = Objects.isNull(effectiveExecPolicy) ? ExecPolicy.ASK : effectiveExecPolicy;

        if (mode == PermissionMode.READ_ONLY) {
            // 只读模式兜底：任何写/执行/副作用工具（含未进 specs 的漏网之鱼）一律需授权，
            // 而这类工具本就不该在 specs 里，因此走到这里等于拒绝执行。
            // 必须放在 isExec 分支之前 —— exec_command 也会走到这里，不能被 isExec 的
            // 「exec 策略是 ALLOW 就不需要 grant」截胡（只读模式下 exec 策略再松也不放行）。
            return isExec || isAskDangerous(toolName) || "http_post".equals(toolName);
        }
        if (isExec && exec == ExecPolicy.BLOCK) {
            // 禁档不该有"批准一下就放行"的路。真正的拒绝在 isExecBlocked。
            return false;
        }
        if (isFullAuto(mode, confirmPolicy)) {
            // 全自动：不再产生任何授权入口（含 exec 的 ask 档、http_post、MCP 工具）。
            // 放在 BLOCK 判定之后：禁止档已经在前置闸门被拒，不该因为该分支被误读成放行。
            return false;
        }
        if (isExec) {
            // exec 只认 exec 策略：ask 就必须拿到本会话 grant。
            // 刻意不在这里看会话模式 —— ACCEPT_EDITS（"自动编辑"）单独开启时跳过的是
            // 编辑类工具的二次询问，不是"任意 shell 免批"；免批只能来自
            // 「自动编辑 + 自动确认」的组合（isFullAuto）或显式 allow 档。
            return exec == ExecPolicy.ASK;
        }
        if ("desktop_act".equals(toolName)) {
            // Foreground input can submit/send/delete in any app. Automatic
            // editing alone is not an approval for an arbitrary desktop action.
            // Explicit full-auto and explicit session grants retain their existing semantics.
            return true;
        }
        if (toolName.startsWith("mcp__")) {
            // MCP servers are externally supplied capabilities, not local edits.
            // They must keep an approval gate in DEFAULT and ACCEPT_EDITS; only
            // an explicit PLAN approval, an explicit grant, or full-auto above
            // can authorize them without a per-invocation prompt.
            return true;
        }
        if (mode == PermissionMode.ACCEPT_EDITS) {
            return false;
        }
        if (mode == PermissionMode.ASK && isAskDangerous(toolName)) {
            return true;
        }
        return "http_post".equals(toolName);
    }

    /**
     * 当前是否允许将该工具放进本轮 specs。
     * Ask 的「未授权危险工具」仍会出现在 specs 中（让模型能发起），执行时再拦截并推前端确认。
     * READ_ONLY（只读不动手）则更严格：写/执行/副作用工具根本不放进 specs，
     * 模型从一开始就看不到它们，只能走只读白名单（{@link #PLAN_SAFE_TOOLS}）。
     */
    public static boolean allowInSpecs(PermissionMode mode, boolean planApproved, String toolName) {
        if (Objects.isNull(toolName)) {
            return false;
        }
        if (mode == PermissionMode.READ_ONLY) {
            return isPlanSafe(toolName);
        }
        if (mode == PermissionMode.PLAN && !planApproved) {
            return isPlanSafe(toolName);
        }
        return true;
    }
}
