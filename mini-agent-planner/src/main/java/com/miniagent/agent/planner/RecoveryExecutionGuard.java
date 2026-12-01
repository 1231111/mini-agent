package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.tool.ToolConcurrencyPolicy;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.impl.SandboxExecParams;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;

/**
 * Admission check for side effects in a recovery plan.
 *
 * <p>A semantic failure means that the previous action may already have
 * changed the world.  A newly compiled recovery node therefore cannot simply
 * repeat the write because it has a new node id/idempotency key.  It must first
 * carry a paired, successful read receipt from the same execution and plan
 * revision.  This class is deliberately pure: it does not run tools, mutate
 * state, or treat model claims as evidence.  The dispatch boundary should call
 * {@link #check(StateSnapshot, TaskNode, ActionSpec, Verification)} immediately
 * before any bound action is executed.
 */
public final class RecoveryExecutionGuard {
    /** Persisted in the planner snapshot, so recovery provenance survives a worker restart. */
    public static final String STATE_KEY = "recoveryExecutionGuards";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> READ_TOOLS = Set.of(
            "read_file", "search_code", "list_files", "read_package", "image_inspect",
            "browser_snapshot", "browser_extract_text", "browser_form_inspect", "desktop_observe");
    private static final Pattern READ_HEADER = Pattern.compile(
            "^\\[read_file\\s+path=(.*?)\\s+line_offset=(\\d+)\\s+char_offset=(\\d+)"
                    + "\\s+char_limit=(\\d+)\\s+lines_returned=(\\d+)\\s+partial=(true|false)(.*?)\\]",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern NEXT_LINE = Pattern.compile("\\bnext_line_offset=(\\d+)");
    private static final Pattern TRUNCATED_LINE = Pattern.compile("(\\d+):(\\d+):(\\d+)");
    private static final Pattern LINE_TOTAL = Pattern.compile("total_chars=(\\d+)[^\\]\\r\\n]*next_char_offset=(\\d+)");

    private RecoveryExecutionGuard() { }

    public record Verification(String executionId, long planVersion, String nodeId,
                               ExecutionEvidence evidence) {
        public Verification {
            executionId = executionId == null ? "" : executionId.trim();
            nodeId = nodeId == null ? "" : nodeId.trim();
            evidence = evidence == null ? ExecutionEvidence.claims("") : evidence;
        }

        public static Verification of(StateSnapshot snapshot, String nodeId,
                                      ExecutionEvidence evidence) {
            return new Verification(snapshot == null ? "" : snapshot.executionId(),
                    snapshot == null ? -1 : snapshot.planVersion(), nodeId, evidence);
        }
    }

    public record Check(boolean allowed, String code, String reason) {
        public Check {
            code = code == null ? "" : code;
            reason = reason == null ? "" : reason;
        }
        public static Check allow() { return new Check(true, "", ""); }
        public static Check deny(String code, String reason) { return new Check(false, code, reason); }
    }

    /**
     * Mark the non-success nodes of a newly compiled recovery graph.  Call this
     * after {@code revisePlan}, using the new snapshot as {@code target} and the
     * old snapshot as {@code source}.  The metadata is deliberately separate
     * from tool arguments and model-visible error text: it can never be passed
     * to a built-in tool as an unrecognised argument or forged by the model.
     */
    public static StateSnapshot register(StateSnapshot target, StateSnapshot source,
                                         TaskGraph candidate) {
        if (target == null || source == null || candidate == null) return target;
        Map<String, Object> records = new LinkedHashMap<>();
        String prefix = target.planVersion() + ":";
        List<Map<String, Object>> sourceEffects = sourceEffects(source);
        if (sourceEffects.isEmpty()) {
            Map<String, Object> execution = new LinkedHashMap<>(target.execution());
            execution.remove(STATE_KEY);
            return target.withExecution(execution);
        }
        List<String> sourceNodeIds = sourceEffects.stream()
                .map(effect -> String.valueOf(effect.get("nodeId"))).distinct().toList();
        for (TaskNode node : candidate.nodes()) {
            if (node == null || node.status() == TaskNodeStatus.SUCCESS
                    || node.status() == TaskNodeStatus.CANCELLED) continue;
            records.put(prefix + node.id(), Map.of(
                    "executionId", source.executionId() == null ? "" : source.executionId(),
                    "sourcePlanVersion", source.planVersion(),
                    "sourceNodeIds", sourceNodeIds,
                    "sourceEffects", sourceEffects,
                    "targetPlanVersion", target.planVersion()));
        }
        Map<String, Object> execution = new LinkedHashMap<>(target.execution());
        execution.put(STATE_KEY, records);
        return target.withExecution(execution);
    }

    /** Facts only: complete paired mutation observations, or conservative legacy write metadata. */
    private static List<Map<String, Object>> sourceEffects(StateSnapshot source) {
        List<Map<String, Object>> effects = new ArrayList<>();
        // A second replan must not erase the first plan's side effects merely
        // because its replacement has not yet dispatched another tool.
        for (TaskNode node : source.graph().nodes()) {
            if (node.status() == TaskNodeStatus.SUCCESS || node.status() == TaskNodeStatus.CANCELLED) continue;
            Object previous = records(source).get(source.planVersion() + ":" + node.id());
            if (!(previous instanceof Map<?, ?> record)
                    || !(record.get("sourceEffects") instanceof List<?> inherited)) continue;
            for (Object raw : inherited) {
                if (!(raw instanceof Map<?, ?> effect)) continue;
                Map<String, Object> copy = new LinkedHashMap<>();
                for (String key : List.of("nodeId", "tool", "target", "status", "resultSha256")) {
                    Object value = effect.get(key);
                    if (value instanceof String text) copy.put(key, text);
                }
                if (copy.size() == 5 && !effects.contains(copy)) effects.add(Map.copyOf(copy));
            }
        }
        for (TaskNode node : source.graph().nodes()) {
            if (node.status() == TaskNodeStatus.SUCCESS || node.status() == TaskNodeStatus.CANCELLED) continue;
            ExecutionEvidence evidence = ExecutionEvidence.fromEnvelope(node.output());
            boolean pairedEffect = false;
            for (ExecutionEvidence.Observation observation : evidence.observations()) {
                if (CapabilityRegistry.FALLBACK_TOOL.equals(observation.toolName())
                        || ToolConcurrencyPolicy.isReadOnly(observation.toolName(), observation.arguments())
                        || observation.callMessageIndex() < 0
                        || observation.resultMessageIndex() <= observation.callMessageIndex()) continue;
                pairedEffect = true;
                effects.add(Map.of("nodeId", node.id(), "tool", observation.toolName(),
                        "target", targetFromJson(observation.arguments()), "status", observation.status(),
                        "resultSha256", observation.resultSha256()));
            }
            if (pairedEffect) continue;
            ActionBinder.Bound bound = ActionBinder.bind(node, source.graph());
            boolean legacyWrite = !node.output().isBlank()
                    && CapabilityRegistry.persistsArtifacts(node.capability());
            boolean boundReadOnly = ToolConcurrencyPolicy.isReadOnly(bound.tool(), argumentsJson(bound.arguments()))
                    || "file_read".equalsIgnoreCase(node.capability());
            boolean toolAttemptedWrite = node.toolStatus() != null
                    && !boundReadOnly
                    && !CapabilityRegistry.FALLBACK_TOOL.equals(bound.tool());
            if (legacyWrite || toolAttemptedWrite) {
                effects.add(Map.of("nodeId", node.id(), "tool", bound.tool(),
                        "target", targetPath(bound.arguments()),
                        "status", node.toolStatus() == null ? "LEGACY" : node.toolStatus().name(),
                        "resultSha256", ""));
            }
        }
        return List.copyOf(effects);
    }

    private static String targetFromJson(String args) {
        try {
            JsonNode parsed = JSON.readTree(args);
            if (parsed == null || !parsed.isObject()) return "";
            for (String key : List.of("path", "file", "target", "url")) {
                JsonNode value = parsed.get(key);
                if (value != null && value.isTextual() && !value.textValue().isBlank()) return value.textValue();
            }
        } catch (Exception ignored) { }
        return "";
    }

    /**
     * Check a candidate action. Ordinary nodes are unaffected; only nodes
     * carrying recovery provenance are subject to this admission gate.
     */
    public static Check check(StateSnapshot snapshot, TaskNode node, ActionSpec action,
                              Verification verification) {
        if (snapshot == null || node == null || action == null) {
            return Check.deny("RECOVERY_GUARD_INPUT_INVALID", "恢复副作用守卫缺少状态、节点或动作");
        }
        if (snapshot.graph().byId(node.id()) == null || !Objects.equals(node.id(), action.taskId())) {
            return Check.deny("RECOVERY_GUARD_SCOPE_INVALID", "恢复副作用动作不属于当前节点，拒绝执行");
        }
        if (!requiresVerification(snapshot, node)) return Check.allow();
        if (SandboxExecParams.TOOL_NAME.equals(action.tool())) {
            return offlineSandboxCheck(snapshot, node, action);
        }
        if (ToolConcurrencyPolicy.isReadOnly(action.tool(), argumentsJson(action.arguments()))) {
            return Check.allow();
        }
        if (verification == null) {
            return Check.deny("RECOVERY_SIDE_EFFECT_REQUIRES_READBACK",
                    "恢复节点可能重复副作用，必须先完成同一执行轮的只读核验");
        }
        if (!Objects.equals(snapshot.executionId(), verification.executionId())
                || snapshot.planVersion() != verification.planVersion()
                || !verification.nodeId().equals(node.id())) {
            return Check.deny("RECOVERY_VERIFICATION_SCOPE_MISMATCH",
                    "只读核验不属于当前 executionId/planVersion/node，禁止重放副作用");
        }
        ExecutionEvidence evidence = verification.evidence();
        if (evidence == null
                || (!evidence.completeness().complete()
                    && (!evidence.completeness().truncated()
                        || evidence.observations().stream().noneMatch(ExecutionEvidence.Observation::truncated)))
                || evidence.completeness().unpairedCallCount() != 0
                || evidence.completeness().unpairedResultCount() != 0
                || evidence.completeness().omittedObservationCount() != 0
                || evidence.observations().isEmpty()) {
            return Check.deny("RECOVERY_READBACK_INCOMPLETE",
                    "恢复前只读回执不完整、未配对或被截断，不能证明既有副作用状态");
        }
        String target = targetPath(action.arguments());
        if (target.isBlank()) return Check.deny("RECOVERY_TARGET_UNVERIFIABLE",
                "恢复副作用缺少可绑定的目标，必须先规划明确目标和独立只读核验，不能用任意读取代替");
        boolean matched = readCoverage(evidence, target);
        return matched ? Check.allow() : Check.deny("RECOVERY_READBACK_MISSING",
                target.isBlank() ? "恢复副作用前缺少成功的只读回执" :
                        "恢复副作用前缺少目标路径的成功只读回执: " + target);
    }

    /**
     * The WASI sandbox executes explicit inline Python without host mounts or
     * network capabilities. It has no host/remote target to reconcile, so a path
     * readback is inapplicable. Admit only the exact frozen command on the current shell or compute
     * verifier. This is dispatch admission, never proof of success: normal live
     * authority and the executor's cleanup/UNKNOWN journal still run, and the
     * evaluator must verify the signed receipt and immutable input snapshot.
     * Optional candidate source may change independently of the frozen harness;
     * the execution profile must support it and bind both sources in its receipt.
     */
    private static Check offlineSandboxCheck(StateSnapshot snapshot, TaskNode node, ActionSpec action) {
        if (!Objects.equals(snapshot.graph().byId(node.id()), node)
                || !Set.of("shell", "compute").contains(node.capability())
                || !Objects.equals(node.capability(), action.capability())
                || node.doneWhen() == null || !node.doneWhen().isCommand()
                || !Objects.equals(node.doneWhen(), action.acceptance())
                || node.status() == TaskNodeStatus.SUCCESS || node.status() == TaskNodeStatus.CANCELLED) {
            return Check.deny("RECOVERY_SANDBOX_SCOPE_INVALID", "离线恢复测试必须属于当前 shell 或 compute 冻结验收节点");
        }
        if (snapshot.graph().nodes().stream().anyMatch(current -> current.status() == TaskNodeStatus.OUTCOME_UNKNOWN
                || (current.toolStatus() == com.miniagent.agent.tool.ToolStatus.UNKNOWN
                    && !(current.equals(node) && current.status() == TaskNodeStatus.RUNNING)))
                || unresolvedUnknownEffect(snapshot, node)) {
            return Check.deny("RECOVERY_SANDBOX_OUTCOME_UNKNOWN", "既有执行结果或沙箱清理尚未知，必须先核验，不能启动恢复测试");
        }
        Object command = action.arguments().get("command");
        if (!(command instanceof String text) || node.doneWhen().criteria().isBlank()
                || !normalizeCommand(node.doneWhen().criteria()).equals(normalizeCommand(text))
                || !Set.of("command", "candidate", "timeout", "description").containsAll(action.arguments().keySet())) {
            return Check.deny("RECOVERY_SANDBOX_COMMAND_MISMATCH", "离线恢复测试只允许当前节点冻结的完整命令与沙箱参数");
        }
        if (action.arguments().containsKey("candidate")) {
            Object candidate = action.arguments().get("candidate");
            if (!(candidate instanceof String source) || source.isBlank() || !boundedCandidate(text, source))
                return Check.deny("RECOVERY_SANDBOX_CANDIDATE_INVALID", "候选源码必须为非空UTF-8文本，且与冻结验收程序合计不超过64 KiB");
        }
        // A recovery graph was admitted based on its declared candidate. The
        // executor must not substitute a previously failed implementation after
        // that check (including through a post-hook rewrite). The direct-inline
        // legacy form is still admitted only when both sides omit candidate.
        if ("compute".equals(node.capability())) {
            boolean planned = node.toolArguments().containsKey("candidate");
            boolean invoked = action.arguments().containsKey("candidate");
            if (planned != invoked || (planned && (!(node.toolArguments().get("candidate") instanceof String)
                    || !Objects.equals(node.toolArguments().get("candidate"), action.arguments().get("candidate"))))) {
                return Check.deny("RECOVERY_SANDBOX_CANDIDATE_MISMATCH", "恢复执行的候选源码必须与已验收恢复图的候选源码逐字一致");
            }
        }
        return Check.allow();
    }

    private static boolean boundedCandidate(String command, String candidate) {
        try {
            var encoder = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            if (command.length() > 65_536 || candidate.length() > 65_536) return false;
            int commandBytes = encoder.encode(java.nio.CharBuffer.wrap(command)).remaining();
            int candidateBytes = encoder.encode(java.nio.CharBuffer.wrap(candidate)).remaining();
            return candidateBytes > 0 && candidateBytes <= 65_536 && commandBytes + candidateBytes <= 65_536;
        } catch (java.nio.charset.CharacterCodingException invalidUtf8) { return false; }
    }

    private static boolean unresolvedUnknownEffect(StateSnapshot snapshot, TaskNode node) {
        Object value = records(snapshot).get(snapshot.planVersion() + ":" + node.id());
        if (!(value instanceof Map<?, ?> record) || !(record.get("sourceEffects") instanceof List<?> effects)) return false;
        return effects.stream().anyMatch(raw -> raw instanceof Map<?, ?> effect
                && ("UNKNOWN".equals(effect.get("status")) || "OUTCOME_UNKNOWN".equals(effect.get("status"))));
    }

    private static String normalizeCommand(String command) {
        return command == null ? "" : command.replace("\r\n", "\n").trim();
    }

    /** Only persisted planner metadata activates this gate; text claims do not. */
    static boolean requiresVerification(StateSnapshot snapshot, TaskNode node) {
        if (snapshot == null || node == null) return false;
        return records(snapshot).containsKey(snapshot.planVersion() + ":" + node.id());
    }

    private static Map<String, Object> records(StateSnapshot snapshot) {
        Map<String, Object> records = new LinkedHashMap<>();
        if (snapshot == null) return records;
        Object raw = snapshot.execution().get(STATE_KEY);
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> { if (key instanceof String s && value instanceof Map<?, ?>) records.put(s, value); });
        }
        return records;
    }

    private static boolean successfulRead(ExecutionEvidence.Observation observation) {
        return observation != null && observation.success()
                && observation.callMessageIndex() >= 0
                && observation.resultMessageIndex() > observation.callMessageIndex()
                && observation.sequence() >= 0 && observation.batch() >= 0
                && "SUCCESS".equals(observation.status())
                && observation.resultSha256().matches("[0-9a-f]{64}")
                && READ_TOOLS.contains(observation.toolName());
    }

    /**
     * A single partial read is never a state proof. For large files, contiguous
     * read_file pages are accepted once they begin at line 1, have no gaps or
     * overlaps, and the final page explicitly reaches EOF (no continuation or
     * truncation marker). A truncated line must be resumed with char_offset
     * before the next line can count as covered.
     */
    private static boolean readCoverage(ExecutionEvidence evidence, String target) {
        List<ReadSegment> segments = new ArrayList<>();
        for (ExecutionEvidence.Observation observation : evidence.observations()) {
            if (!successfulRead(observation) || !"read_file".equals(observation.toolName())) continue;
            ReadSegment segment = parseReadSegment(observation);
            if (segment != null && normalize(segment.path()).equals(normalize(target))) segments.add(segment);
        }
        if (segments.isEmpty()) return false;
        segments.sort(Comparator.comparingInt(ReadSegment::lineOffset)
                .thenComparingInt(ReadSegment::charOffset));
        int expectedLine = 1;
        boolean eof = false;
        Map<Integer, Integer> truncatedNextChar = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (ReadSegment segment : segments) {
            if (!seen.add(segment.identity())) return false;
            if (eof) return false;
            Integer resume = truncatedNextChar.get(segment.lineOffset());
            if (resume != null) {
                if (segment.lineOffset() != expectedLine || segment.charOffset() != resume
                        || segment.linesReturned() != 1) return false;
                truncatedNextChar.remove(segment.lineOffset());
            } else if (segment.lineOffset() != expectedLine || segment.charOffset() != 0) {
                return false;
            }
            if (segment.lineOffset() < expectedLine && resume == null) return false;
            int lastLine = segment.lineOffset() + segment.linesReturned() - 1;
            if (segment.linesReturned() < 1 || lastLine < segment.lineOffset()) return false;
            for (int line = segment.lineOffset(); line <= lastLine; line++) {
                Integer nextChar = segment.truncatedLines().get(line);
                if (nextChar != null) {
                    if (line != lastLine || nextChar <= segment.charOffset()
                            || truncatedNextChar.put(line, nextChar) != null) return false;
                } else if (truncatedNextChar.containsKey(line)) {
                    return false;
                }
            }
            if (!truncatedNextChar.isEmpty()) {
                expectedLine = truncatedNextChar.keySet().stream().min(Integer::compareTo).orElse(expectedLine);
                continue;
            }
            expectedLine = lastLine + 1;
            if (!segment.hasNextLine() && !segment.responseLimited() && !segment.lineLimited()
                    && segment.truncatedLines().isEmpty()) eof = true;
            else if (segment.hasNextLine() && segment.nextLine() != expectedLine) return false;
        }
        return eof;
    }

    private static ReadSegment parseReadSegment(ExecutionEvidence.Observation observation) {
        String receipt = observation.receipt() == null ? "" : observation.receipt();
        Matcher header = READ_HEADER.matcher(receipt);
        if (!header.find()) return null;
        try {
            if (!observationMatches(observation, header.group(1).trim())) return null;
            String tail = header.group(7);
            Matcher next = NEXT_LINE.matcher(tail);
            int nextLine = next.find() ? Integer.parseInt(next.group(1)) : 0;
            boolean truncated = tail.contains("truncated_lines=");
            Map<Integer, Integer> truncatedLines = new HashMap<>();
            if (truncated) {
                int start = tail.indexOf("truncated_lines=") + "truncated_lines=".length();
                String value = tail.substring(start).trim();
                for (String item : value.split(",")) {
                    Matcher range = TRUNCATED_LINE.matcher(item);
                    if (range.find()) truncatedLines.put(Integer.parseInt(range.group(1)),
                            Integer.parseInt(range.group(3)));
                }
            }
            Matcher total = LINE_TOTAL.matcher(receipt.substring(header.end()));
            while (total.find()) {
                int totalChars = Integer.parseInt(total.group(1));
                int nextChar = Integer.parseInt(total.group(2));
                if (totalChars == nextChar) truncatedLines.entrySet().removeIf(e -> e.getValue() == nextChar);
            }
            int lineOffset = Integer.parseInt(header.group(2));
            int charOffset = Integer.parseInt(header.group(3));
            boolean partial = "true".equalsIgnoreCase(header.group(6));
            String body = receipt.substring(header.end());
            if (observation.truncated()) {
                // A serializer/context cap can cut in the middle of the last
                // line. Only whole lines preceding the explicit cap marker
                // count. They can be completed by a later read_file page.
                int marker = body.indexOf("[execution evidence truncated;");
                if (marker < 0) return null;
                body = body.substring(0, marker);
            }
            String[] lines = body.replaceFirst("^\\r?\\n", "").split("\\r?\\n", -1);
            int actualLines = 0;
            for (int i = 0; i < lines.length - 1; i++) {
                String line = lines[i];
                int bar = line.indexOf('|');
                if (bar <= 0 || !line.substring(0, bar).equals(Integer.toString(lineOffset + actualLines))) break;
                actualLines++;
            }
            int declaredLines = Integer.parseInt(header.group(5));
            if (actualLines < 1 || (!observation.truncated() && actualLines != declaredLines)) return null;
            int returnedLines = Math.min(actualLines, declaredLines);
            if (observation.truncated()) {
                nextLine = lineOffset + returnedLines;
                partial = true;
                // Long-line metadata may be outside the retained subset; a
                // cut current line is never counted as a whole-line receipt.
                int coveredEnd = lineOffset + returnedLines - 1;
                truncatedLines.entrySet().removeIf(entry -> entry.getKey() > coveredEnd);
            }
            if (partial && lineOffset == 1 && charOffset == 0 && nextLine == 0
                    && !tail.contains("response_char_limit") && !tail.contains("reason=line_limit")
                    && truncatedLines.isEmpty()) return null;
            if (truncated && truncatedLines.isEmpty() && charOffset == 0) return null;
            return new ReadSegment(header.group(1).trim(), lineOffset,
                    charOffset, returnedLines, partial, nextLine,
                    tail.contains("response_char_limit"), tail.contains("reason=line_limit"),
                    Map.copyOf(truncatedLines));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private record ReadSegment(String path, int lineOffset, int charOffset, int linesReturned,
                               boolean partial, int nextLine, boolean responseLimited,
                               boolean lineLimited, Map<Integer, Integer> truncatedLines) {
        boolean hasNextLine() { return nextLine > 0; }
        String identity() { return lineOffset + ":" + charOffset + ":" + linesReturned; }
    }

    private static boolean observationMatches(ExecutionEvidence.Observation observation, String target) {
        try {
            JsonNode args = JSON.readTree(observation.arguments());
            if (args == null || !args.isObject()) return false;
            String expected = normalize(target);
            for (String key : List.of("path", "file", "target", "url")) {
                JsonNode path = args.get(key);
                if (path != null && path.isTextual() && expected.equals(normalize(path.textValue()))) return true;
            }
            return false;
        } catch (Exception invalid) {
            return false;
        }
    }

    private static String targetPath(Map<String, Object> arguments) {
        if (arguments == null) return "";
        for (String key : List.of("path", "file", "target", "url")) {
            Object value = arguments.get(key);
            if (value != null && !String.valueOf(value).isBlank()) return String.valueOf(value);
        }
        return "";
    }

    private static String argumentsJson(Map<String, Object> arguments) {
        try { return JSON.writeValueAsString(arguments == null ? Map.of() : arguments); }
        catch (Exception ignored) { return ""; }
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String normalized = value.replace('\\', '/').trim();
        boolean windowsPath = normalized.matches("^[A-Za-z]:/.*");
        // URL paths and Unix paths are case-sensitive; do not conflate them.
        return windowsPath ? normalized.toLowerCase(Locale.ROOT) : normalized;
    }
}
