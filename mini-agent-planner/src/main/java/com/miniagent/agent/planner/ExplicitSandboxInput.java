package com.miniagent.agent.planner;

import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extract only explicitly labelled, user-supplied first-run sandbox inputs. */
final class ExplicitSandboxInput {
    static final String STATE_KEY = "explicitInitialSandboxInput";
    private static final Pattern LABEL = Pattern.compile("(?m)^[ \\t]*(command|candidate)[ \\t]*:[ \\t]*\\r?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern BLOCK = Pattern.compile("(?m)^[ \\t]*(command|candidate)[ \\t]*:[ \\t]*\\r?\\n[ \\t]*```(?:python|py)[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n[ \\t]*```[ \\t]*(?:\\r?\\n|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FENCED_CODE = Pattern.compile(
            "(?m)^[ \\t]*```[^\\r\\n]*\\r?\\n[\\s\\S]*?^[ \\t]*```[ \\t]*(?:\\r?\\n|$)");
    private static final Pattern FIRST_RUN = Pattern.compile("(?:先|首次|首先).{0,16}(?:执行|运行)");
    private static final Pattern DENIAL = Pattern.compile("(?:不|不要|无需|不能|禁止).{0,10}(?:执行|运行)");
    private static final String REQUEST_LABEL_MARKER = "本轮验收输入标签为";
    private static final Pattern REQUEST_LABEL = Pattern.compile(
            "(?:^|[。！!？?\\r\\n])[ \\t]*(本轮验收输入标签为[ \\t]*([A-Za-z0-9][A-Za-z0-9._-]{0,63}))[ \\t]*(?=[。！!？?\\r\\n]|$)");
    private static final Pattern SAFE_REQUEST_LABEL_VALUE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    enum Status { NOT_APPLICABLE, INVALID, VALID }
    record Input(Status status, String command, String candidate, String label, String labelDeclaration,
                 String userProse) { }
    record Bound(TaskGraph graph, Map<String, Object> execution) { }
    private ExplicitSandboxInput() { }

    static Input parse(String userMessage) {
        String text = userMessage == null ? "" : userMessage;
        int firstFence = text.indexOf("```");
        String intent = firstFence < 0 ? text : text.substring(0, firstFence);
        // Do not infer an imperative from an isolated snippet or instructions inside code.
        if (!intent.contains("sandbox_exec") || !intent.contains("初始候选")
                || !FIRST_RUN.matcher(intent).find() || DENIAL.matcher(intent).find())
            return new Input(Status.NOT_APPLICABLE, "", "", "", "", "");
        String requestLabel = "", declaration = "";
        int marker = intent.indexOf(REQUEST_LABEL_MARKER);
        if (marker >= 0) {
            Matcher label = REQUEST_LABEL.matcher(intent);
            if (intent.indexOf(REQUEST_LABEL_MARKER, marker + REQUEST_LABEL_MARKER.length()) >= 0 || !label.find())
                return new Input(Status.INVALID, "", "", "", "", "");
            requestLabel = label.group(2);
            declaration = label.group(1);
            if (label.find()) return new Input(Status.INVALID, "", "", "", "", "");
        }
        Matcher labels = LABEL.matcher(text);
        int commands = 0, candidates = 0;
        while (labels.find()) {
            if (labels.group(1).equalsIgnoreCase("command")) commands++; else candidates++;
        }
        Matcher blocks = BLOCK.matcher(text);
        String command = null, candidate = null;
        int matched = 0;
        while (blocks.find()) {
            matched++;
            if (blocks.group(1).equalsIgnoreCase("command")) command = blocks.group(2);
            else candidate = blocks.group(2);
        }
        if (commands != 1 || candidates != 1 || matched != 2 || command == null || candidate == null
                || command.isBlank() || candidate.isBlank() || !bounded(command, candidate))
            return new Input(Status.INVALID, "", "", "", "", "");
        // Separate prose fragments with a fence marker: removing source code
        // must not accidentally manufacture a quote spanning two fragments.
        String prose = FENCED_CODE.matcher(text).replaceAll("\n```\n");
        return new Input(Status.VALID, command, candidate, requestLabel, declaration, prose);
    }

    /**
     * Explicit user code is already a complete executable result contract.
     * Additional frozen semantic obligations must quote user prose. Reject an
     * unsupported draft rather than laundering model interpretation into a
     * user requirement. Derived assertions belong in the supplied command.
     */
    static PlanValidationReport validateCompilation(Input input, GoalCompiler.CompileResult compiled) {
        if (input == null || input.status() != Status.VALID || compiled == null
                || compiled.source() != GoalCompiler.CompilationSource.MODEL || compiled.degraded())
            return new PlanValidationReport(List.of(), List.of());
        List<PlanValidationReport.ValidationError> errors = new ArrayList<>();
        if (compiled.goal() != null) {
            ground(input, "goal.constraints", null, compiled.goal().constraints(), false, errors);
            ground(input, "goal.successCriteria", null, compiled.goal().successCriteria(), true, errors);
        }
        if (compiled.intent() != null) {
            ground(input, "intent.constraints", null, compiled.intent().constraints(), false, errors);
            ground(input, "intent.exclusions", null, compiled.intent().exclusions(), false, errors);
            ground(input, "intent.acceptanceCriteria", null, compiled.intent().acceptanceCriteria(), true, errors);
        }
        if (compiled.graph() != null) for (TaskNode node : compiled.graph().nodes()) {
            if (node.doneWhen() != null)
                ground(input, "doneWhen.semanticChecks", node.id(), node.doneWhen().semanticChecks(), false, errors);
        }
        return new PlanValidationReport(errors, List.of());
    }

    private static void ground(Input input, String field, String nodeId, List<String> requirements,
                               boolean allowCommand,
                               List<PlanValidationReport.ValidationError> errors) {
        for (String text : requirements) {
            if (text == null || text.isBlank() || allowCommand && text.equals(input.command())) continue;
            if (isStructuredProtocolCriterion(input, text)) {
                errors.add(new PlanValidationReport.ValidationError(
                        PlanValidationReport.ValidationError.Type.GOAL_GRAPH_MISMATCH, nodeId,
                        "STRUCTURED_PROTOCOL_IN_SEMANTIC_FIELD " + field + ": " + text,
                        "把初始输入绑定、command 固定、失败后恢复和输入标签放入结构化执行协议；"
                        + "把最终对话答复留给调度器终验。不要把这些控制流程复制为 LLM judge 条件。"
                        + "完整保留任何独立业务限制和可观察验收条件。"));
                continue;
            }
            if (completeUserClause(input.userProse(), text)) continue;
            errors.add(new PlanValidationReport.ValidationError(
                    PlanValidationReport.ValidationError.Type.GOAL_GRAPH_MISMATCH, nodeId,
                    "UNSOURCED_USER_REQUIREMENT " + field + ": " + text,
                    "显式用户代码任务的附加语义约束必须逐字引用完整非代码用户原句或分号分句，不能推导、强化、截断条件或改写。"
                    + "重新提取原文限制；command_success.criteria 保留完整原 command，派生计算断言由该程序验证。"
                    + "原 candidate 绑定首次调用；用户允许的失败后修复不能变为永久禁止修改。"
                    + "command/初始输入/恢复协议由执行器与回执验证，不要另编为业务检查；不得删掉真实用户限制。"));
        }
    }

    private static boolean isStructuredProtocolCriterion(Input input, String text) {
        String compact = text.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", "");
        if (!input.labelDeclaration().isBlank() && text.startsWith(input.labelDeclaration())) return true;
        boolean commandAndCandidate = compact.contains("command") && compact.contains("candidate");
        boolean sandboxDispatch = compact.contains("sandbox_exec") && (compact.contains("执行")
                || compact.contains("运行") || compact.contains("使用"));
        boolean frozenInputBinding = commandAndCandidate && (compact.contains("固定程序")
                || compact.contains("原样") || compact.contains("保持"));
        boolean recoveryLifecycle = commandAndCandidate && (compact.contains("失败") || compact.contains("首次"))
                && (compact.contains("修复") || compact.contains("更新") || compact.contains("重规划")
                || compact.contains("重新执行") || compact.contains("继续"));
        boolean finalConversationAnswer = compact.contains("最终") && compact.contains("对话")
                && (compact.contains("给出") || compact.contains("输出") || compact.contains("答复")
                || compact.contains("回答"));
        return sandboxDispatch || frozenInputBinding || recoveryLifecycle || finalConversationAnswer;
    }

    private static boolean completeUserClause(String prose, String quote) {
        if (quote.contains("```")) return false;
        int offset = 0;
        while (offset <= prose.length() - quote.length()) {
            int start = prose.indexOf(quote, offset);
            if (start < 0) return false;
            int before = start - 1, after = start + quote.length();
            while (before >= 0 && (prose.charAt(before) == ' ' || prose.charAt(before) == '\t')) before--;
            while (after < prose.length() && (prose.charAt(after) == ' ' || prose.charAt(after) == '\t')) after++;
            if ((before < 0 || clauseBoundary(prose.charAt(before)))
                    && (after == prose.length() || clauseBoundary(prose.charAt(after))
                    || clauseBoundary(quote.charAt(quote.length() - 1)))) return true;
            offset = start + 1;
        }
        return false;
    }

    private static boolean clauseBoundary(char character) {
        return "\r\n。！？!?；;".indexOf(character) >= 0;
    }

    static String compilationPolicy(String userMessage) {
        Input input = parse(userMessage);
        if (input.status() != Status.VALID) return "";
        return "\nEXPLICIT_USER_SANDBOX_CONTRACT:\n"
                + "用户已提供完整 command 与初始 candidate。command_success.criteria 和 toolArguments.command 保持原程序；"
                + "toolArguments.candidate 保持给定初始实现，不得提前修复。用户明确允许首次真实失败后修复时，"
                + "初始实现仅约束首次调用；后续按真实失败与原 command 修复、重规划、重试，不能编造永久不可修改限制。"
                + "仅 goal.successCriteria 和 intent.acceptanceCriteria 可将精确原 command 作为机器执行条件；"
                + "其他 constraints、exclusions、successCriteria、acceptanceCriteria 及 doneWhen 的语义检查"
                + "每一项必须是用户非代码原文完整句或分号分句的逐字引文（不能截断逗号前的条件）；无对应原文的追加要求会拒绝编译。"
                + "不能把程序中的代码、注释或推导的预期值变成用户新增限制。计算断言以原 command 为准。"
                + "执行/恢复/输入标签协议交由结构化控制与真实回执验证，最终答复交由调度器；不要把它们转述为节点业务检查。"
                + "保留全部真正业务限制，不能用引文截断或省略否定、条件、阶段来改变含义。";
    }

    private static boolean bounded(String command, String candidate) {
        try {
            var encoder = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return command.length() <= 65_536 && candidate.length() <= 65_536
                    && encoder.encode(java.nio.CharBuffer.wrap(command)).remaining()
                    + encoder.encode(java.nio.CharBuffer.wrap(candidate)).remaining() <= 65_536;
        } catch (java.nio.charset.CharacterCodingException malformed) { return false; }
    }

    /** Return null if the model plan cannot safely represent the explicit first invocation. */
    static Bound bind(Input input, TaskGraph graph) {
        if (input == null || input.status() != Status.VALID || graph == null) return null;
        List<TaskNode> computes = graph.nodes().stream().filter(n -> "compute".equals(n.capability())).toList();
        if (computes.size() != 1) return null;
        TaskNode node = computes.getFirst();
        if (!node.dependsOn().isEmpty() || node.doneWhen() == null || !node.doneWhen().isCommand()
                || !node.doneWhen().criteria().equals(input.command())
                || !(node.status() == TaskNodeStatus.PENDING || node.status() == TaskNodeStatus.READY)) return null;
        Map<String, Object> args = new LinkedHashMap<>(node.toolArguments());
        args.put("command", input.command()); args.put("candidate", input.candidate());
        TaskNode corrected = node.withToolArguments(args);
        Map<String, Object> binding = new LinkedHashMap<>(Map.of("schemaVersion", 1, "planVersion", 1, "nodeId", node.id(),
                "command", input.command(), "candidate", input.candidate()));
        if (!input.label().isEmpty()) {
            if (!SAFE_REQUEST_LABEL_VALUE.matcher(input.label()).matches()
                    || !input.labelDeclaration().matches("本轮验收输入标签为[ \\t]*" + Pattern.quote(input.label()))) return null;
            binding.put("requestLabel", Map.of("schemaVersion", 1, "source", "USER_MESSAGE_DECLARATION",
                    "value", input.label(), "declaration", input.labelDeclaration()));
        } else if (!input.labelDeclaration().isEmpty()) return null;
        return new Bound(graph.replace(corrected), Map.of(STATE_KEY, Map.copyOf(binding)));
    }

    /**
     * Normalize only an unambiguous initial, conversational compute plan. This
     * copies obligations into the existing verifier, never changes an obligation
     * or declares it satisfied. Normal validators must still run afterwards.
     */
    static GoalCompiler.CompileResult normalizeCompilation(Input input, GoalCompiler.CompileResult compiled) {
        if (input == null || input.status() != Status.VALID || compiled == null
                || compiled.source() != GoalCompiler.CompilationSource.MODEL || compiled.degraded()
                || conversationalCompute(compiled.graph(), compiled.goal(), compiled.intent()) == null)
            return compiled;
        Bound initial = bind(input, compiled.graph());
        if (initial == null) return compiled;
        TaskGraph covered = coverCriteria(initial.graph(), compiled.goal(), compiled.intent());
        if (covered.equals(compiled.graph())) return compiled;
        return new GoalCompiler.CompileResult(compiled.goal(), covered, compiled.degradedCompilation(),
                compiled.source(), compiled.fallbackReason(), compiled.intent());
    }

    /**
     * Recovery callers supply the original accepted goal and intent. This method
     * only appends missing checks: candidate, command, ports and graph structure
     * are retained, so it cannot undo a model's recovery implementation.
     */
    static TaskGraph coverCriteria(TaskGraph graph, Goal goal, TaskIntent intent) {
        TaskNode node = conversationalCompute(graph, goal, intent);
        if (node == null) return graph;
        List<String> requirements = new ArrayList<>();
        requirements.addAll(goal.successCriteria());
        requirements.addAll(goal.constraints());
        requirements.addAll(intent.constraints());
        requirements.addAll(intent.acceptanceCriteria());
        // Global scheduler completion cannot be proven by a node while that
        // same node is still running. Leave such plans to the normal validators.
        if (requirements.stream().anyMatch(requirement -> requirement != null && !requirement.isBlank()
                && !node.doneWhen().verifies(requirement)
                && TaskIntent.isSchedulerCompletionCriterion(requirement))) return graph;
        List<String> checks = new ArrayList<>(node.doneWhen().checks());
        for (String requirement : requirements) {
            if (requirement == null || requirement.isBlank() || Goal.isPlaceholderCriterion(requirement)
                    || node.doneWhen().verifies(requirement)
                    || node.doneWhen().criteria().equals(requirement.trim())
                    || checks.contains(requirement.trim())) continue;
            checks.add(requirement);
        }
        if (checks.equals(node.doneWhen().checks())) return graph;
        return graph.replace(node.withDoneWhen(node.doneWhen().withChecks(checks)));
    }

    private static TaskNode conversationalCompute(TaskGraph graph, Goal goal, TaskIntent intent) {
        if (graph == null || graph.nodes().size() != 1 || goal == null || goal.isClarify()
                || intent == null || intent.needsClarification() || intent.deliverables().isEmpty()
                || intent.deliverables().stream().anyMatch(deliverable ->
                    !"answer".equalsIgnoreCase(deliverable.type()) || !deliverable.path().isBlank())) return null;
        TaskNode node = graph.nodes().getFirst();
        if (node == null || !"compute".equals(node.capability()) || !node.dependsOn().isEmpty()
                || !(node.status() == TaskNodeStatus.PENDING || node.status() == TaskNodeStatus.READY)
                || !node.doneWhen().isCommand() || !node.doneWhen().valid()
                || !node.doneWhen().path().isBlank()
                || !(node.toolHint().isBlank() || "sandbox_exec".equals(node.toolHint()))) return null;
        Object command = node.toolArguments().get("command");
        return command == null || command instanceof String text && text.equals(node.doneWhen().criteria()) ? node : null;
    }

    static boolean applies(StateSnapshot snapshot, String nodeId) {
        if (snapshot == null || snapshot.planVersion() != 1) return false;
        Object value = snapshot.execution().get(STATE_KEY);
        return value instanceof Map<?, ?> map && Objects.equals(map.get("nodeId"), nodeId);
    }

    static boolean matches(StateSnapshot snapshot, TaskNode node, ActionProposal proposal) {
        if (node == null || !applies(snapshot, node.id()) || !ActionBinder.canDispatchComputeRecovery(proposal, node)) return false;
        Object value = snapshot.execution().get(STATE_KEY);
        Map<?, ?> map = (Map<?, ?>) value;
        return Objects.equals(map.get("schemaVersion"), 1) && Objects.equals(map.get("planVersion"), 1)
                && Objects.equals(map.get("command"), node.toolArguments().get("command"))
                && Objects.equals(map.get("candidate"), node.toolArguments().get("candidate"));
    }

    /** Only the bounded literal user declaration; this is not proof of any label operation. */
    static Map<String, Object> requestLabel(StateSnapshot snapshot) {
        if (snapshot == null || !(snapshot.execution().get(STATE_KEY) instanceof Map<?, ?> binding)
                || !(binding.get("requestLabel") instanceof Map<?, ?> label)
                || label.size() != 4 || !Objects.equals(label.get("schemaVersion"), 1)
                || !Objects.equals(label.get("source"), "USER_MESSAGE_DECLARATION")
                || !(label.get("value") instanceof String value) || !SAFE_REQUEST_LABEL_VALUE.matcher(value).matches()
                || !(label.get("declaration") instanceof String declaration)
                || !declaration.matches("本轮验收输入标签为[ \\t]*" + Pattern.quote(value))) return Map.of();
        return Map.of("kind", "USER_REQUEST_METADATA_DECLARATION", "source", "USER_MESSAGE_DECLARATION",
                "name", "acceptance_input_label", "value", value, "declaration", declaration,
                "meaning", "DECLARATION_ONLY_NO_LABEL_APPLICATION_PROVEN");
    }
}
