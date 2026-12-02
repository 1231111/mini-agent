package com.miniagent.agent.planner;

import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.Set;

/**
 * 调度时把 path / url / 前置产出绑到 ActionSpec。
 * 参数齐的写文件、读文件以及已接受的 compute 恢复锁定主工具。
 */
final class ActionBinder {

    static final String ARG_PATH = "path";
    static final String ARG_CONTENT = "content";
    static final String ARG_URL = "url";
    private static final String CAP_FILE_READ = "file_read";
    private static final String CAP_IMAGE = "image";
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            ".md", ".markdown", ".txt", ".text", ".log", ".csv", ".tsv",
            ".json", ".jsonl", ".xml", ".yaml", ".yml", ".toml", ".ini",
            ".conf", ".config", ".properties", ".html", ".htm", ".css",
            ".scss", ".sass", ".less", ".js", ".mjs", ".cjs", ".jsx",
            ".ts", ".tsx", ".java", ".py", ".go", ".rs", ".c", ".cpp",
            ".h", ".hpp", ".cs", ".rb", ".php", ".sh", ".bash", ".zsh",
            ".bat", ".cmd", ".ps1", ".sql", ".vue", ".svelte", ".ipynb",
            ".mmd", ".mermaid", ".tex", ".bib", ".rst", ".adoc", ".env",
            ".gitignore", ".gitattributes", ".editorconfig");

    record Bound(String tool, Map<String, Object> arguments) {
        Bound {
            tool = tool == null ? "" : tool;
            arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
        }
    }

    private ActionBinder() {}

    static Bound bind(TaskNode node, TaskGraph graph) {
        if (node == null) {
            return new Bound("", Map.of());
        }
        Map<String, Object> args = new LinkedHashMap<>();
        if (node.toolArguments() != null) {
            args.putAll(node.toolArguments());
        }
        putIfAbsent(args, ARG_PATH, pathOf(node));
        putIfAbsent(args, ARG_URL, urlOf(node));
        if (writesPlainFile(node, args)) {
            putIfAbsent(args, ARG_CONTENT, predecessorContent(node, graph));
        }
        return new Bound(toolOf(node, args), args);
    }

    static boolean canDirect(ActionProposal proposal) {
        return proposal != null
                && proposal.actions() != null
                && proposal.actions().size() == 1
                && canDirect(proposal.actions().get(0));
    }

    static boolean canDirect(ActionSpec action) {
        if (action == null) {
            return false;
        }
        // A read receipt alone cannot fulfill a frozen sequence of observations.
        // Give legacy nodes the same negotiation path as newly compiled nodes.
        if (CapabilityRegistry.READ_FILE.equals(action.tool())
                && !action.acceptance().semanticChecks().isEmpty()) return false;
        return canDirect(action.tool(), action.arguments());
    }

    static boolean canDirect(String tool, Map<String, Object> arguments) {
        if (CapabilityRegistry.WRITE_FILE.equals(tool)) {
            return hasText(arguments, ARG_PATH) && hasText(arguments, ARG_CONTENT)
                    && isPlainTextPath(String.valueOf(arguments.get(ARG_PATH)));
        }
        if (CapabilityRegistry.READ_FILE.equals(tool)) {
            return hasText(arguments, ARG_PATH);
        }
        return false;
    }

    /** Only an accepted compute recovery may dispatch these already frozen inputs. */
    static boolean canDispatchComputeRecovery(ActionProposal proposal, TaskNode node) {
        if (proposal == null || proposal.actions().size() != 1 || node == null) return false;
        ActionSpec action = proposal.actions().getFirst();
        if (!"compute".equals(node.capability()) || !node.id().equals(action.taskId())
                || !"compute".equals(action.capability())
                || !SandboxExecParams.TOOL_NAME.equals(action.tool())
                || node.doneWhen() == null || !node.doneWhen().isCommand() || !node.doneWhen().valid()
                || !node.doneWhen().equals(action.acceptance())
                || !node.toolArguments().equals(action.arguments())) return false;
        Object command = action.arguments().get("command");
        // DoneWhen stores a normalized command criterion. The invocation below
        // still retains every byte in the accepted toolArguments, including LF.
        if (!(command instanceof String source)
                || !node.doneWhen().criteria().replace("\r\n", "\n").trim().equals(source.replace("\r\n", "\n").trim())
                || !Set.of("command", "candidate", "timeout", "description").containsAll(action.arguments().keySet()))
            return false;
        return !action.arguments().containsKey("candidate")
                || action.arguments().get("candidate") instanceof String candidate && !candidate.isBlank();
    }

    private static String toolOf(TaskNode node, Map<String, Object> args) {
        if ("compute".equals(node.capability())) return SandboxExecParams.TOOL_NAME;
        if (writesPlainFile(node, args)
                && hasText(args, ARG_PATH)
                && hasText(args, ARG_CONTENT)) {
            return CapabilityRegistry.WRITE_FILE;
        }
        if (CAP_FILE_READ.equalsIgnoreCase(node.capability())
                && hasText(args, ARG_PATH)) {
            return CapabilityRegistry.READ_FILE;
        }
        return node.capability() == null ? "" : node.capability();
    }

    private static boolean writesPlainFile(TaskNode node, Map<String, Object> arguments) {
        if (node == null) {
            return false;
        }
        String cap = node.capability();
        if (CAP_IMAGE.equalsIgnoreCase(cap)) {
            return false;
        }
        String path = hasText(arguments, ARG_PATH)
                ? String.valueOf(arguments.get(ARG_PATH)) : pathOf(node);
        if (!isPlainTextPath(path)) {
            return false;
        }
        return CapabilityRegistry.persistsArtifacts(cap);
    }

    /** 只对明确的文本格式直写；其它格式交给对应生成工具。 */
    private static boolean isPlainTextPath(String path) {
        if (StringUtils.isBlank(path)) {
            return false;
        }
        String name = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        int cut = name.indexOf('?');
        if (cut > 0) {
            name = name.substring(0, cut);
        }
        int slash = name.lastIndexOf('/');
        String fileName = name.substring(slash + 1);
        if (Set.of("dockerfile", "makefile", "license", "readme").contains(fileName)) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        if (dot <= slash) {
            return false;
        }
        return TEXT_EXTENSIONS.contains(name.substring(dot));
    }

    private static String pathOf(TaskNode node) {
        DoneWhen dw = node.doneWhen();
        if (dw != null && StringUtils.isNotBlank(dw.path())) {
            return dw.path();
        }
        return DataflowNormalizer.pathFromName(node.name());
    }

    private static String urlOf(TaskNode node) {
        return DecompositionPolicy.firstUrl(node.name());
    }

    static String predecessorContent(TaskNode node, TaskGraph graph) {
        if (node == null || graph == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (!node.inputs().isEmpty()) {
            for (String in : node.inputs()) {
                TaskNode prod = PlanningLoop.producerOf(graph, node, in);
                appendPredecessor(sb, prod, in);
            }
        } else {
            for (String d : node.dependsOn()) {
                appendPredecessor(sb, graph.byId(d), "");
            }
        }
        return sb.toString();
    }

    private static void appendPredecessor(StringBuilder sb, TaskNode prod, String port) {
        if (prod == null) {
            return;
        }
        String named = port.isEmpty() ? "" : prod.outputBindings().get(port);
        String text = StringUtils.isNotBlank(named) ? named : prod.output();
        if (StringUtils.isBlank(text)) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append("\n\n");
        }
        sb.append(text);
    }

    private static void putIfAbsent(Map<String, Object> args, String key, String value) {
        if (StringUtils.isBlank(value) || args == null || StringUtils.isBlank(key)) {
            return;
        }
        Object cur = args.get(key);
        if (cur != null && StringUtils.isNotBlank(String.valueOf(cur))) {
            return;
        }
        args.put(key, value);
    }

    static boolean hasText(Map<String, Object> arguments, String key) {
        if (arguments == null || key == null) {
            return false;
        }
        Object v = arguments.get(key);
        return v != null && StringUtils.isNotBlank(String.valueOf(v));
    }
}
