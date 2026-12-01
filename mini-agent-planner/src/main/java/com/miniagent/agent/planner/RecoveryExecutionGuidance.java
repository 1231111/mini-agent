package com.miniagent.agent.planner;

import java.util.List;

/** Model guidance mirrors the offline sandbox exception without granting execution authority. */
final class RecoveryExecutionGuidance {
    private RecoveryExecutionGuidance() { }

    static String promptFor(TaskNode node, List<String> allowedTools) {
        boolean offlineCommand = node != null && node.doneWhen().isCommand()
                && ("compute".equals(node.capability()) || "shell".equals(node.capability()))
                && allowedTools != null && allowedTools.contains("sandbox_exec");
        if (offlineCommand) {
            return "\n\n【离线沙箱恢复核验】sandbox_exec 执行显式 WASI 内联输入，不挂载工作区，"
                    + "没有宿主目标路径需要读回。只使用当前节点冻结的完整 command；只可更新 candidate 实现后实际执行，"
                    + "保留 doneWhen、命名产出及前置义务。不要虚构源码路径、read_file 或工作区 code 修复节点。"
                    + "既有结果或清理仍为 UNKNOWN 时先核验原操作，不得重派发。"
                    + "以实际签名回执和独立结果验收为准，不能用文字声明或 candidate 自报成功代替。"
                    + "此例外仅适用于 sandbox_exec；若本节点实际执行宿主文件或外部状态变更，"
                    + "首次变更前仍须读取同一目标核验现状，每次变更后重新读取，工具入口会核验真实回执。";
        }
        return "\n\n【恢复副作用核验】原执行可能已经修改外部状态。"
                + "本节点首次写入前必须先读取同一目标并核验现状；实际工具入口会检查真实回执。"
                + "每次变更后需重新读取，才能再次变更。不能用文字声明代替工具观察。";
    }
}
