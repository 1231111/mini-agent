package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.miniagent.agent.tool.ToolConcurrencyPolicy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Pure, bounded recovery journal. The caller persists returned metadata in its normal CAS. */
public final class RecoveryStrategyHistory {
    public static final String DIAGNOSTICS_KEY = "recoveryDiagnostics";
    public static final String ATTEMPTS_KEY = "recoveryStrategyAttempts";
    public static final int MAX_ENTRIES = 32;
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private RecoveryStrategyHistory() { }

    public record Check(boolean allowed, String code, String reason) {
        static Check allow() { return new Check(true, "", ""); }
        static Check deny(String code, String reason) { return new Check(false, code, reason); }
    }

    public static StateSnapshot rememberDiagnosis(StateSnapshot snapshot, RecoveryDiagnosticRecord record) {
        if (snapshot == null || record == null || !Objects.equals(snapshot.sessionId(), record.sessionId())
                || !Objects.equals(snapshot.executionId(), record.executionId())
                || snapshot.planVersion() != record.planVersion() || snapshot.graph().byId(record.nodeId()) == null)
            throw new IllegalArgumentException("Recovery diagnosis identity mismatch");
        Map<String, Object> execution = new LinkedHashMap<>(snapshot.execution());
        List<Object> records = diagnosticRecords(execution.get(DIAGNOSTICS_KEY));
        Map<String, Object> encoded = JSON.convertValue(record, new com.fasterxml.jackson.core.type.TypeReference<>() { });
        // An admission retry for the same exact snapshot must not create a second diagnosis.
        if (records.isEmpty() || !records.get(records.size() - 1).equals(encoded)) records.add(encoded);
        trim(records);
        execution.put(DIAGNOSTICS_KEY, List.copyOf(records));
        return snapshot.withExecution(execution);
    }

    /** A new id, label or retry counter is never a new execution strategy. */
    public static Check checkCandidate(StateSnapshot before, TaskNode failed, FailureDiagnosis failure,
                                       ExecutionEvidence evidence, TaskGraph candidate) {
        return checkCandidate(before, failed, failure, evidence, candidate, null);
    }

    public static Check checkCandidate(StateSnapshot before, TaskNode failed, FailureDiagnosis failure,
                                       ExecutionEvidence evidence, TaskGraph candidate,
                                       com.miniagent.agent.execution.ActionJournal journal) {
        if (before == null || failed == null || failure == null || candidate == null || candidate.isEmpty())
            return Check.deny("RECOVERY_STRATEGY_INPUT_INVALID", "恢复策略缺少可信节点、诊断或候选子图");
        TaskNode current = before.graph().byId(failed.id());
        if (current == null || !current.equals(failed) || !Objects.equals(failure.taskId(), failed.id()))
            return Check.deny("RECOVERY_STRATEGY_SCOPE_MISMATCH", "恢复诊断不属于当前节点");
        TaskGraph baseline = before.graph();
        if ("compute".equals(failed.capability()) && failed.doneWhen().isCommand()
                && failure.kind() == FailureKind.TOOL_ERROR && "sandbox_exec".equals(failure.tool())) {
            // A model may execute a different candidate from the original plan.
            // Compare against the actual paired, registered failed invocation,
            // never against a model claim or an inferred planned input.
            Map<String, Object> actual = actualFailedSandboxInput(before, failed, evidence, journal);
            if (actual == null) return Check.deny("RECOVERY_STRATEGY_INPUT_INVALID",
                    "无法核验当前节点完整配对的原沙箱失败调用，不能安全重派发");
            List<TaskNode> replacements = candidate.nodes().stream()
                    .filter(n -> n.status() != TaskNodeStatus.SUCCESS && RecoveryPlanContract.represents(failed, n)
                            && "compute".equals(n.capability())
                            && n.doneWhen().isCommand()
                            && failed.doneWhen().criteria().equals(n.doneWhen().criteria())).toList();
            if (replacements.size() != 1 || !"compute".equals(replacements.get(0).capability())
                    || !(replacements.get(0).toolArguments().get("candidate") instanceof String next))
                return Check.deny("RECOVERY_STRATEGY_INPUT_INVALID", "恢复节点必须是唯一的 compute 节点并明确候选实现");
            if (Objects.equals(actual.get("candidate"), next))
                return Check.deny("RECOVERY_STRATEGY_UNCHANGED", "恢复节点仍使用刚才实际失败的 candidate，禁止原样重试");
            Map<String, Object> actualBaseline = new LinkedHashMap<>(failed.toolArguments());
            actualBaseline.put("command", actual.get("command"));
            actualBaseline.put("candidate", actual.get("candidate"));
            baseline = before.graph().replace(failed.withToolArguments(actualBaseline));
        }
        String fingerprint = strategyFingerprint(candidate);
        if (fingerprint.equals(strategyFingerprint(baseline)))
            return Check.deny("RECOVERY_STRATEGY_UNCHANGED", "恢复计划只改了标识或状态，未改变已失败策略；请补采样或修订实际工具、参数或因果步骤");
        String signature = failureSignature(failed, failure);
        String samples = evidenceSignature(evidence);
        for (Object raw : attemptRecords(before.execution().get(ATTEMPTS_KEY))) {
            if (!(raw instanceof Map<?, ?> attempt) || !sameExecution(before, attempt)) continue;
            if (signature.equals(attempt.get("failureSignature")) && samples.equals(attempt.get("evidenceSignature"))
                    && fingerprint.equals(attempt.get("strategyFingerprint")))
                return Check.deny("RECOVERY_STRATEGY_ALREADY_FAILED", "同一冻结义务、失败类型和真实证据下已尝试相同策略，禁止再次包装执行");
        }
        return Check.allow();
    }

    private static Map<String, Object> actualFailedSandboxInput(StateSnapshot before, TaskNode failed,
                                                                ExecutionEvidence evidence,
                                                                com.miniagent.agent.execution.ActionJournal journal) {
        if (failed.status() != TaskNodeStatus.FAILED
                || failed.toolStatus() == com.miniagent.agent.tool.ToolStatus.UNKNOWN || evidence == null
                || !evidence.equals(ExecutionEvidence.fromEnvelope(failed.output()))
                || !evidence.completeness().complete() || evidence.completeness().truncated() || journal == null) return null;
        try {
            List<ExecutionEvidence.Observation> sandbox = evidence.observations().stream()
                    .filter(o -> "sandbox_exec".equals(o.toolName())).toList();
            if (sandbox.size() != 1) return null;
            var observed = sandbox.get(0);
            if (observed.success() || observed.truncated() || !"FAILED".equals(observed.status())
                    || observed.sequence() < 0 || observed.batch() < 0 || observed.callMessageIndex() < 0
                    || observed.resultMessageIndex() <= observed.callMessageIndex()
                    || !observed.resultSha256().matches("[a-f0-9]{64}")) return null;
            JsonNode args = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readTree(observed.arguments());
            JsonNode result = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readTree(observed.receipt());
            if (args == null || !args.isObject() || !args.path("command").isTextual()
                    || !failed.doneWhen().criteria().equals(args.path("command").textValue())
                    || !args.path("candidate").isTextual() || args.path("candidate").textValue().isBlank()
                    || result == null || !result.isObject() || !result.path("success").isBoolean()
                    || result.path("success").booleanValue() || !result.path("exit_code").isIntegralNumber()
                    || result.path("exit_code").intValue() == 0 || !"CONFIRMED".equals(result.path("cleanup").asText())) return null;
            ManagedSandboxRecoveryMetadata.Selector selector = ManagedSandboxRecoveryMetadata.pairedInvocation(
                    before, failed, observed.arguments());
            if (selector == null || !failed.doneWhen().criteria().equals(selector.command())
                    || !verifiedFailedJournal(before, selector, observed.receipt(), journal)) return null;
            return Map.of("command", args.path("command").textValue(), "candidate", args.path("candidate").textValue());
        } catch (Exception invalid) {
            return null;
        }
    }

    private static boolean verifiedFailedJournal(StateSnapshot snapshot, ManagedSandboxRecoveryMetadata.Selector selector,
                                                 String receipt, com.miniagent.agent.execution.ActionJournal journal) {
        var correlation = selector.correlation();
        try (var ignored = com.miniagent.agent.sandbox.managed.SandboxValidationContext.bind(snapshot.executionId())) {
            if (!correlation.equals(journal.sandboxOperationByReceipt(correlation.effectReceiptId(),
                    correlation.effectAttempt()).orElse(null))) return false;
            String hash = digest(receipt);
            var operation = journal.history(correlation.operationReceiptId(), 200, 0);
            var effect = journal.history(correlation.effectReceiptId(), 200, 0);
            if (!authoritativeFailure(operation, correlation.operationReceiptId(), correlation.operationAttempt(), hash, false)
                    || !authoritativeFailure(effect, correlation.effectReceiptId(), correlation.effectAttempt(), hash, true)) return false;
            // History APIs are separate reads. Recheck both under the same session
            // fence; no partial or changed view may authorize a candidate strategy.
            return operation.equals(journal.history(correlation.operationReceiptId(), 200, 0))
                    && effect.equals(journal.history(correlation.effectReceiptId(), 200, 0));
        } catch (RuntimeException unavailable) { return false; }
    }

    private static boolean authoritativeFailure(List<com.miniagent.agent.execution.ActionJournalEvent> events,
                                                 String receiptId, int attempt, String hash, boolean effect) {
        if (events == null || events.isEmpty() || events.size() >= 200) return false;
        long previous = -1;
        for (var event : events) {
            if (event == null || !receiptId.equals(event.receiptId()) || event.eventId() <= previous) return false;
            previous = event.eventId();
        }
        var terminal = events.getLast();
        return terminal.attempt() == attempt
                && terminal.fromStatus() == com.miniagent.agent.execution.ActionExecutionStatus.RUNNING
                && terminal.toStatus() == com.miniagent.agent.execution.ActionExecutionStatus.FAILED
                && terminal.source() == com.miniagent.agent.execution.ActionJournalEvent.Source.TERMINAL_APPEND
                && hash.equals(terminal.resultDigest())
                && (!effect || com.miniagent.agent.execution.ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX.equals(terminal.errorCode()));
    }

    /** Call before the same CAS that applies the replacement graph, after all normal validation. */
    public static StateSnapshot rememberApplied(StateSnapshot target, StateSnapshot before, TaskNode failed,
                                                FailureDiagnosis failure, ExecutionEvidence evidence,
                                                FailureRecoveryPlanner.Decision decision, TaskGraph candidate) {
        if (target == null || before == null || !Objects.equals(target.sessionId(), before.sessionId())
                || !Objects.equals(target.executionId(), before.executionId())
                || target.planVersion() != before.planVersion() + 1 || !Objects.equals(target.graph(), candidate))
            throw new IllegalArgumentException("Recovery attempt identity mismatch");
        StateSnapshot diagnosed = rememberDiagnosis(before, RecoveryDiagnosticRecord.capture(before, failed, failure,
                null, evidence, decision));
        Map<String, Object> execution = new LinkedHashMap<>(target.execution());
        execution.put(DIAGNOSTICS_KEY, diagnosed.execution().get(DIAGNOSTICS_KEY));
        List<Object> attempts = attemptRecords(execution.get(ATTEMPTS_KEY));
        attempts.add(Map.of("sessionId", before.sessionId(), "executionId", before.executionId(),
                "sourcePlanVersion", before.planVersion(), "targetPlanVersion", target.planVersion(),
                "failureSignature", failureSignature(failed, failure),
                "evidenceSignature", evidenceSignature(evidence), "strategyFingerprint", strategyFingerprint(candidate),
                "contractSignature", contractSignature(before), "outcome", "APPLIED"));
        trim(attempts);
        execution.put(ATTEMPTS_KEY, List.copyOf(attempts));
        return target.withExecution(execution);
    }

    /** Model claims and call ids are excluded; receipt hashes retain the actual returned content. */
    public static String evidenceSignature(ExecutionEvidence evidence) {
        if (evidence == null) return digest(List.of());
        return digest(evidence.observations().stream().filter(Objects::nonNull)
                .filter(o -> o.success() && !o.truncated() && o.callMessageIndex() >= 0
                        && o.resultMessageIndex() > o.callMessageIndex()
                        && o.resultSha256().matches("[0-9a-f]{64}")
                        && ToolConcurrencyPolicy.isReadOnly(o.toolName(), o.arguments()))
                .map(o -> digest(Map.of("tool", o.toolName(), "arguments", canonicalArguments(o.arguments()),
                        "resultSha256", o.resultSha256())))
                .distinct().sorted().toList());
    }

    public static String failureSignature(TaskNode node, FailureDiagnosis failure) {
        return digest(Map.of("obligation", obligation(node), "kind", failure.kind().name(), "tool", failure.tool()));
    }

    public static String contractSignature(StateSnapshot snapshot) {
        return digest(Map.of("goal", snapshot.goal() == null ? "" : snapshot.goal(),
                "intent", snapshot.intent() == null ? "" : snapshot.intent(),
                "obligations", snapshot.graph().nodes().stream().map(RecoveryStrategyHistory::obligation)
                        .map(RecoveryStrategyHistory::digest).sorted().toList()));
    }

    /** Canonical recursive labels retain causal shape while ignoring generated ids and display names. */
    public static String strategyFingerprint(TaskGraph graph) {
        if (graph == null) return digest(List.of());
        Map<String, TaskNode> nodes = new HashMap<>();
        for (TaskNode node : graph.nodes()) {
            if (node == null || nodes.putIfAbsent(node.id(), node) != null)
                throw new IllegalArgumentException("Recovery strategy contains duplicate or null nodes");
        }
        Map<String, String> labels = new HashMap<>();
        for (TaskNode node : graph.nodes()) label(node, nodes, labels, new java.util.HashSet<>());
        return digest(graph.nodes().stream().filter(n -> n.status() != TaskNodeStatus.CANCELLED)
                .map(n -> labels.get(n.id())).sorted().toList());
    }

    private static String label(TaskNode node, Map<String, TaskNode> nodes, Map<String, String> memo,
                                java.util.Set<String> active) {
        if (memo.containsKey(node.id())) return memo.get(node.id());
        if (!active.add(node.id())) throw new IllegalArgumentException("Cyclic recovery strategy");
        List<String> dependencies = node.dependsOn().stream().map(id -> nodes.containsKey(id)
                ? label(nodes.get(id), nodes, memo, active) : "missing:" + id).sorted().toList();
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("obligation", obligation(node));
        content.put("capability", node.capability());
        content.put("toolHint", node.toolHint().startsWith(TaskNode.BLOCKED_PREFIX) ? "" : node.toolHint());
        content.put("blockedTools", node.blockedTools().stream().sorted().toList());
        content.put("arguments", canonical(node.toolArguments()));
        if (!node.requiredTools().isEmpty())
            content.put("requiredTools", node.requiredTools().stream().sorted().toList());
        content.put("inputs", node.inputs().stream().sorted().toList());
        content.put("covers", node.covers().stream().sorted().toList());
        content.put("dependencies", dependencies);
        if (node.status() == TaskNodeStatus.SUCCESS) content.put("completedReceipt", digest(Map.of(
                "output", node.output(), "bindings", node.outputBindings())));
        String value = digest(content);
        active.remove(node.id()); memo.put(node.id(), value); return value;
    }

    private static Map<String, Object> obligation(TaskNode node) {
        return Map.of("outputs", node.outputs().stream().sorted().toList(), "doneWhen", node.doneWhen());
    }

    private static boolean sameExecution(StateSnapshot before, Map<?, ?> attempt) {
        return Objects.equals(before.sessionId(), attempt.get("sessionId"))
                && Objects.equals(before.executionId(), attempt.get("executionId"));
    }

    private static List<Object> boundedRecords(Object raw) {
        if (raw == null) return new ArrayList<>();
        if (!(raw instanceof List<?> records) || records.size() > MAX_ENTRIES)
            throw new IllegalArgumentException("Invalid recovery strategy history");
        List<Object> result = new ArrayList<>();
        for (Object record : records) {
            if (!(record instanceof Map<?, ?>)) throw new IllegalArgumentException("Invalid recovery strategy record");
            result.add(record);
        }
        return result;
    }

    /** Missing identity/digest fields cannot silently erase a previously tried strategy. */
    static List<Object> attemptRecords(Object raw) {
        List<Object> records = boundedRecords(raw);
        for (Object record : records) {
            Map<?, ?> attempt = (Map<?, ?>) record;
            if (!nonBlank(attempt.get("sessionId")) || !nonBlank(attempt.get("executionId"))
                    || !"APPLIED".equals(attempt.get("outcome")))
                throw new IllegalArgumentException("Invalid recovery attempt identity or outcome");
            long source = integralVersion(attempt.get("sourcePlanVersion"));
            long target = integralVersion(attempt.get("targetPlanVersion"));
            if (source < 0 || source == Long.MAX_VALUE || target != source + 1)
                throw new IllegalArgumentException("Invalid recovery attempt plan transition");
            for (String key : List.of("failureSignature", "evidenceSignature", "strategyFingerprint", "contractSignature")) {
                if (!(attempt.get(key) instanceof String hash) || !hash.matches("[0-9a-f]{64}"))
                    throw new IllegalArgumentException("Invalid recovery attempt digest");
            }
        }
        return records;
    }

    private static List<Object> diagnosticRecords(Object raw) {
        List<Object> records = boundedRecords(raw);
        for (Object record : records) {
            try { JSON.convertValue(record, RecoveryDiagnosticRecord.class); }
            catch (RuntimeException invalid) { throw new IllegalArgumentException("Invalid recovery diagnostic history", invalid); }
        }
        return records;
    }

    private static boolean nonBlank(Object value) { return value instanceof String text && !text.isBlank(); }

    private static long integralVersion(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return ((Number) value).longValue();
        throw new IllegalArgumentException("Invalid recovery attempt plan version");
    }

    private static void trim(List<?> records) { while (records.size() > MAX_ENTRIES) records.remove(0); }

    private static Object canonicalArguments(String args) {
        try { return canonical(JSON.readTree(args)); }
        catch (Exception invalid) { return args == null ? "" : args; }
    }

    private static Object canonical(Object value) {
        return sorted(JSON.valueToTree(value));
    }

    private static Object sorted(JsonNode value) {
        if (value.isObject()) {
            Map<String, Object> map = new TreeMap<>();
            value.fields().forEachRemaining(e -> map.put(e.getKey(), sorted(e.getValue()))); return map;
        }
        if (value.isArray()) {
            List<Object> list = new ArrayList<>(); value.forEach(item -> list.add(sorted(item))); return list;
        }
        return value;
    }

    static String digest(Object value) {
        try {
            byte[] bytes = value instanceof String text ? text.getBytes(StandardCharsets.UTF_8)
                    : JSON.writeValueAsBytes(canonical(value));
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception invalid) { throw new IllegalArgumentException("Recovery fingerprint unavailable", invalid); }
    }
}
