package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.miniagent.agent.trace.TraceDataSanitizer;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolResult;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.apache.commons.lang3.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Structured observations captured from one node's current execution turn.
 * Model claims are retained separately and cannot manufacture a tool receipt.
 */
public record ExecutionEvidence(List<Observation> observations, String modelClaims, Completeness completeness) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final int MAX_ENVELOPE_CHARS = 11_200;
    private static final int MAX_CLAIMS_CHARS = 8_000;
    private static final int MAX_OBSERVATION_CHARS = 1_600;
    private static final int MAX_OBSERVATIONS = 128;
    private static final int MAX_PARSE_CHARS = 48_000;
    private static final int MAX_FULL_OBSERVATIONS = 256;

    public ExecutionEvidence {
        observations = observations == null ? List.of() : List.copyOf(observations);
        modelClaims = modelClaims == null ? "" : modelClaims;
        completeness = completeness == null ? Completeness.unknown() : completeness;
        if (observations.size() > MAX_FULL_OBSERVATIONS || modelClaims.length() > EvidenceSnapshotStore.MAX_BYTES) {
            throw new IllegalArgumentException("execution evidence exceeds bounds");
        }
    }

    public ExecutionEvidence(List<Observation> observations, String modelClaims) {
        this(observations, modelClaims, Completeness.unknown());
    }

    public ExecutionEvidence(List<Observation> observations) {
        this(observations, "");
    }

    /** Compatibility adapter: legacy text is a claim, never an observation. */
    public static ExecutionEvidence claims(String text) {
        return new ExecutionEvidence(List.of(), bounded(text, 24_000),
                new Completeness(false, sanitized(text).length() > 24_000, 0, 0, 0, 0, 0));
    }

    /**
     * Read an envelope persisted by NodeOutputBinder, not arbitrary model output.
     * The caller owns that provenance boundary. Invalid/legacy JSON is retained
     * only as a claim and can never manufacture observations. Parse the whole
     * bounded document or none of it; never truncate JSON before parsing it.
     */
    public static ExecutionEvidence fromEnvelope(String encoded) {
        if (encoded == null || encoded.length() > EvidenceSnapshotStore.MAX_BYTES) return claims(encoded);
        try {
            JsonNode root = JSON.reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(encoded);
            if (root == null || !root.isObject() || !root.path("schemaVersion").isIntegralNumber()
                    || root.path("schemaVersion").asInt() != 1
                    || !"EXECUTION_EVIDENCE".equals(root.path("kind").asText())
                    || !root.path("claims").isTextual() || !root.path("observations").isArray()
                    || !root.path("complete").isBoolean()) return claims(encoded);
            boolean fullSnapshot = root.path("storageBacked").asBoolean(false);
            if (!fullSnapshot && encoded.length() > MAX_PARSE_CHARS) return claims(encoded);
            int observationLimit = fullSnapshot ? MAX_FULL_OBSERVATIONS : MAX_OBSERVATIONS;
            int calls = counter(root, "callCount"), paired = counter(root, "pairedCount");
            int unpairedCalls = counter(root, "unpairedCallCount"), unpairedResults = counter(root, "unpairedResultCount");
            int omitted = counter(root, "omittedObservationCount");
            if (calls < paired || paired < root.path("observations").size()
                    || omitted != paired - root.path("observations").size()) return claims(encoded);
            List<Observation> observations = new ArrayList<>();
            Set<Integer> sequences = new HashSet<>();
            boolean truncated = root.path("truncated").asBoolean(false) || root.path("claimsTruncated").asBoolean(false);
            for (JsonNode item : root.path("observations")) {
                Observation observation = JSON.treeToValue(item, Observation.class);
                if (observation.sequence() < 0 || observation.batch() < 0 || observation.callMessageIndex() < 0
                        || observation.resultMessageIndex() <= observation.callMessageIndex()
                        || CapabilityRegistry.FALLBACK_TOOL.equals(observation.toolName())
                        || !sequences.add(observation.sequence())) return claims(encoded);
                if (observations.size() < observationLimit) observations.add(observation);
                else { omitted++; truncated = true; }
                truncated |= observation.truncated();
            }
            String claims = fullSnapshot ? root.path("claims").asText() : bounded(root.path("claims").asText(), 24_000);
            boolean complete = root.path("complete").asBoolean() && !truncated
                    && !observations.isEmpty() && omitted == 0 && unpairedCalls == 0 && unpairedResults == 0;
            return new ExecutionEvidence(observations, claims,
                    new Completeness(complete, truncated, calls, paired, unpairedCalls, unpairedResults, omitted));
        } catch (Exception invalid) {
            return claims(encoded);
        }
    }

    private static int counter(JsonNode root, String field) {
        JsonNode value = root.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0)
            throw new IllegalArgumentException("invalid evidence count");
        return value.intValue();
    }

    /** Build observations only from paired current-turn assistant calls/results. */
    static ExecutionEvidence fromMessages(String claims, List<ChatMessage> messages) {
        return capture(claims, messages).evidence();
    }

    private static Capture capture(String claims, List<ChatMessage> messages) {
        return capture(claims, messages, false, "");
    }

    private static Capture capture(String claims, List<ChatMessage> messages, boolean sourceExcerpts, String hint) {
        List<ChatMessage> current = currentTurn(messages);
        Map<String, Call> calls = new LinkedHashMap<>();
        Set<String> seenIds = new HashSet<>();
        Set<String> duplicateIds = new HashSet<>();
        List<Observation> observations = new ArrayList<>();
        int sequence = 0;
        int batch = 0;
        int messageIndex = 0;
        int callCount = 0;
        int unmatchedResults = 0;
        int pairedCount = 0;
        boolean truncatedCapture = false;
        for (ChatMessage message : current) {
            if (message instanceof AiMessage assistant && assistant.hasToolExecutionRequests()) {
                for (ToolExecutionRequest request : assistant.toolExecutionRequests()) {
                    if (request == null || StringUtils.isBlank(request.id())
                            || CapabilityRegistry.FALLBACK_TOOL.equals(request.name())) continue;
                    callCount++;
                    if (!seenIds.add(request.id())) {
                        duplicateIds.add(request.id());
                        calls.remove(request.id());
                        continue;
                    }
                    calls.put(request.id(), new Call(sequence++, batch, messageIndex, request));
                }
                batch++;
            } else if (message instanceof ToolExecutionResultMessage result
                    && !CapabilityRegistry.FALLBACK_TOOL.equals(result.toolName())) {
                Call call = calls.remove(result.id());
                if (call == null || duplicateIds.contains(result.id())
                        || !StringUtils.equals(call.request().name(), result.toolName())) {
                    unmatchedResults++;
                    messageIndex++;
                    continue;
                }
                String raw = Objects.requireNonNullElse(result.text(), "");
                pairedCount++;
                ToolResult parsed = ToolResult.fromLegacy(raw);
                String source = sourceExcerpts && parsed.isSuccess()
                        ? FactualEvidencePolicy.sourceReceipt(call.request().name(), call.request().arguments(), raw, hint) : null;
                int receiptLimit = "sandbox_exec".equals(call.request().name()) ? 12_000 : MAX_OBSERVATION_CHARS;
                boolean truncated = sanitized(raw).length() > receiptLimit
                        || sanitized(call.request().arguments()).length() > 900;
                String hash = sha256(raw);
                String receipt = "sandbox_exec".equals(call.request().name()) && sanitized(raw).length() > receiptLimit
                        ? diagnosticReceipt(raw, parsed.status().name(), parsed.errorCode().name(), parsed.isSuccess(), hash, 2_000)
                        : bounded(raw, receiptLimit);
                observations.add(new Observation(call.request().name(),
                        bounded(call.request().arguments(), 900), parsed.status().name(),
                        receipt, call.sequence(), call.batch(),
                        call.messageIndex(), messageIndex, parsed.errorCode().name(),
                        parsed.isSuccess(), truncated, hash, source));
                if (observations.size() > MAX_OBSERVATIONS) {
                    // A long turn must not discard its final failing test before
                    // the envelope budget even gets a chance to retain it.
                    observations.remove(oldestDispensable(observations));
                    truncatedCapture = true;
                }
            }
            messageIndex++;
        }
        observations.sort(java.util.Comparator.comparingInt(Observation::sequence));
        // The record itself remains the compact API consumed by recovery planning;
        // the judge envelope below carries exact counts and explicit incompleteness.
        int unpairedCalls = Math.max(0, callCount - pairedCount);
        boolean truncated = truncatedCapture || observations.stream().anyMatch(Observation::truncated)
                || sanitized(claims).length() > 24_000;
        Completeness completeness = new Completeness(!observations.isEmpty() && !truncated
                && unpairedCalls == 0 && unmatchedResults == 0, truncated,
                callCount, pairedCount, unpairedCalls, unmatchedResults, pairedCount - observations.size());
        return new Capture(new ExecutionEvidence(observations, bounded(claims, 24_000), completeness),
                callCount, pairedCount, unpairedCalls, unmatchedResults);
    }

    /** Build a bounded, valid JSON envelope for semantic acceptance. */
    public static String build(String claims, List<ChatMessage> messages) {
        return build(claims, capture(claims, messages));
    }

    static String buildSources(String claims, List<ChatMessage> messages, String hint) {
        return build(claims, capture(claims, messages, true, hint));
    }

    /** Runtime-only entry point; submitted evidence never supplies the outer reference or observations. */
    static String buildForAcceptance(TaskNode node, String claims, List<ChatMessage> messages, boolean sources, String executionId,
                                    List<com.miniagent.agent.core.AgentLoop.RuntimeToolReceipt> runtimeReceipts) {
        try {
            if (!EvidenceSnapshotStore.contextAvailable())
                return sources ? buildSources(claims, messages, claims + " " + node.name()) : build(claims, messages);
            if (runtimeReceipts != null && runtimeReceipts.stream().anyMatch(receipt -> !receipt.captureComplete()))
                throw new EvidenceSnapshotStore.UnavailableException("本节点运行时证据捕获超出容量或未完整保留；已有产物保持不变，尚未验证");
            return EvidenceSnapshotStore.publish(node, fullEnvelope(claims, messages, sources, node.name(), runtimeReceipts), executionId);
        } catch (EvidenceSnapshotStore.UnavailableException unavailable) {
            return serialize(Map.of("kind", "EXECUTION_EVIDENCE_REFERENCE", "schemaVersion", 1,
                    "unavailable", unavailable.getMessage(), "nodeId", node.id()));
        }
    }

    public static boolean hasSnapshotReference(String encoded) { return EvidenceSnapshotStore.isReference(encoded); }

    public static String resolveForAcceptance(TaskNode node, String encoded) {
        return EvidenceSnapshotStore.resolve(node, encoded);
    }

    public static String resolveForAcceptance(TaskNode node, String executionId, String encoded) {
        return EvidenceSnapshotStore.resolve(node, executionId, encoded);
    }

    /**
     * Same-node collection adds a new attempt; it never discards earlier actual
     * observations or mistakes a model-supplied prior conclusion for a receipt.
     */
    public static String mergeForAcceptance(TaskNode node, String executionId, String previousEvidence, String currentEvidence) {
        try {
            if (!hasSnapshotReference(previousEvidence) || !hasSnapshotReference(currentEvidence))
                throw new EvidenceSnapshotStore.UnavailableException("跨尝试验收需要两份可验证的运行时完整快照；旧说明不能提升为工具证据");
            String previous = resolveForAcceptance(node, executionId, previousEvidence);
            String current = resolveForAcceptance(node, executionId, currentEvidence);
            if (previousEvidence.equals(currentEvidence)) return currentEvidence;
            List<Map<String, Object>> attempts = new ArrayList<>();
            List<Map<String, Object>> observations = new ArrayList<>();
            int calls = 0, paired = 0, unmatchedCalls = 0, unmatchedResults = 0;
            int nextSequence = 0, nextBatch = 0, nextMessage = 0;
            boolean complete = true;
            StringBuilder claims = new StringBuilder();
            for (String encoded : List.of(previous, current)) {
                JsonNode source = JSON.readTree(encoded);
                if (!source.path("storageBacked").asBoolean(false) || !source.path("observations").isArray())
                    throw new EvidenceSnapshotStore.UnavailableException("跨尝试原始快照协议无效，尚不能合并验收");
                int attemptBase = attempts.size();
                if (source.path("attempts").isArray()) {
                    for (JsonNode prior : source.path("attempts")) {
                        Map<String, Object> attempt = new LinkedHashMap<>();
                        attempt.put("attemptIndex", attempts.size()); attempt.put("claims", prior.path("claims").asText());
                        attempt.put("sourceSha256", prior.path("sourceSha256").asText()); attempts.add(attempt);
                    }
                } else {
                    Map<String, Object> attempt = new LinkedHashMap<>();
                    attempt.put("attemptIndex", attempts.size()); attempt.put("claims", source.path("claims").asText());
                    attempt.put("sourceSha256", sha256(encoded)); attempts.add(attempt);
                }
                if (attempts.size() > 32) throw new EvidenceSnapshotStore.UnavailableException("同节点完整取证尝试超过 32 次，须保留证据后拆分节点");
                int batchBase = nextBatch, messageBase = nextMessage;
                for (JsonNode value : source.path("observations")) {
                    Map<String, Object> observation = JSON.convertValue(value, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
                    int batch = value.path("batch").asInt(-1), callIndex = value.path("callMessageIndex").asInt(-1);
                    int resultIndex = value.path("resultMessageIndex").asInt(-1);
                    if (batch < 0 || callIndex < 0 || resultIndex <= callIndex)
                        throw new EvidenceSnapshotStore.UnavailableException("跨尝试回执缺少真实调用与结果配对顺序");
                    observation.put("attemptIndex", attemptBase + value.path("attemptIndex").asInt(0));
                    observation.put("sequence", nextSequence++); observation.put("batch", batchBase + batch);
                    observation.put("callMessageIndex", messageBase + callIndex);
                    observation.put("resultMessageIndex", messageBase + resultIndex);
                    observations.add(observation);
                    nextBatch = Math.max(nextBatch, batchBase + batch + 1);
                    nextMessage = Math.max(nextMessage, messageBase + resultIndex + 2);
                }
                calls = Math.addExact(calls, counter(source, "callCount"));
                paired = Math.addExact(paired, counter(source, "pairedCount"));
                unmatchedCalls = Math.addExact(unmatchedCalls, counter(source, "unpairedCallCount"));
                unmatchedResults = Math.addExact(unmatchedResults, counter(source, "unpairedResultCount"));
                complete &= source.path("complete").asBoolean(false) && !source.path("truncated").asBoolean(false)
                        && !source.path("claimsTruncated").asBoolean(false) && counter(source, "omittedObservationCount") == 0;
            }
            if (calls > MAX_FULL_OBSERVATIONS || observations.size() > MAX_FULL_OBSERVATIONS)
                throw new EvidenceSnapshotStore.UnavailableException("跨尝试完整验收证据超过 256 次调用材料边界；原快照保留");
            for (Map<String, Object> attempt : attempts)
                claims.append("【运行时取证尝试 ").append(attempt.get("attemptIndex")).append(" 的提交说明】\n")
                        .append(attempt.get("claims")).append('\n');
            Map<String, Object> merged = new LinkedHashMap<>();
            merged.put("schemaVersion", 1); merged.put("kind", "EXECUTION_EVIDENCE"); merged.put("storageBacked", true);
            merged.put("observationBasis", "RUNTIME_PAIRED_ATTEMPTS");
            merged.put("attemptOrder", "Each attemptIndex is a separate runtime collection; cross-attempt order is attempt order, not one model turn.");
            merged.put("attempts", attempts); merged.put("claims", claims.toString());
            merged.put("claimsSha256", sha256(claims.toString())); merged.put("claimsTruncated", false);
            merged.put("observations", observations); merged.put("callCount", calls); merged.put("pairedCount", paired);
            merged.put("unpairedCallCount", unmatchedCalls); merged.put("unpairedResultCount", unmatchedResults);
            merged.put("omittedObservationCount", Math.max(0, paired - observations.size())); merged.put("truncated", false);
            merged.put("complete", complete && calls == paired && unmatchedCalls == 0 && unmatchedResults == 0);
            return EvidenceSnapshotStore.publish(node, serialize(merged), executionId);
        } catch (EvidenceSnapshotStore.UnavailableException unavailable) {
            return serialize(Map.of("kind", "EXECUTION_EVIDENCE_REFERENCE", "schemaVersion", 1,
                    "unavailable", unavailable.getMessage(), "nodeId", node.id()));
        } catch (Exception unavailable) {
            return serialize(Map.of("kind", "EXECUTION_EVIDENCE_REFERENCE", "schemaVersion", 1,
                    "unavailable", "跨尝试完整材料无法可靠合并；原始快照保留，尚未验证", "nodeId", node.id()));
        }
    }

    /** Exact full current-turn receipt set, independently bounded from the compact diagnostic view. */
    private static String fullEnvelope(String claims, List<ChatMessage> messages, boolean sources, String hint,
                                       List<com.miniagent.agent.core.AgentLoop.RuntimeToolReceipt> runtimeReceipts) {
        List<ChatMessage> current = currentTurn(messages);
        Map<String, com.miniagent.agent.core.AgentLoop.RuntimeToolReceipt> originals = new LinkedHashMap<>();
        if (runtimeReceipts != null) for (var receipt : runtimeReceipts) {
            if (originals.putIfAbsent(receipt.callId(), receipt) != null)
                throw new EvidenceSnapshotStore.UnavailableException("原始工具回执调用身份重复，无法建立唯一配对");
        }
        Map<String, Call> calls = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>(), duplicates = new HashSet<>();
        List<Map<String, Object>> observations = new ArrayList<>();
        int callCount = 0, paired = 0, unmatched = 0, sequence = 0, batch = 0, index = 0;
        long characters = sanitized(claims).length();
        for (ChatMessage message : current) {
            if (message instanceof AiMessage assistant && assistant.hasToolExecutionRequests()) {
                for (ToolExecutionRequest request : assistant.toolExecutionRequests()) {
                    if (request == null || StringUtils.isBlank(request.id()) || CapabilityRegistry.FALLBACK_TOOL.equals(request.name())) continue;
                    if (++callCount > MAX_FULL_OBSERVATIONS) throw new EvidenceSnapshotStore.UnavailableException("本节点完整证据调用数超过 256，需有界拆分取证节点");
                    if (!seen.add(request.id())) { duplicates.add(request.id()); calls.remove(request.id()); continue; }
                    calls.put(request.id(), new Call(sequence++, batch, index, request));
                }
                batch++;
            } else if (message instanceof ToolExecutionResultMessage result && !CapabilityRegistry.FALLBACK_TOOL.equals(result.toolName())) {
                Call call = calls.remove(result.id());
                if (call == null || duplicates.contains(result.id()) || !StringUtils.equals(call.request().name(), result.toolName())) { unmatched++; index++; continue; }
                String raw = Objects.requireNonNullElse(result.text(), "");
                var original = originals.remove(result.id());
                if (original != null) {
                    if (!original.toolName().equals(result.toolName()) || !original.arguments().equals(call.request().arguments())
                            || !(original.visibleText().equals(raw) || original.result().legacyText().equals(raw)))
                        throw new EvidenceSnapshotStore.UnavailableException("原始工具回执与本轮调用或模型可见返回无法唯一配对");
                    raw = original.result().legacyText();
                }
                String receipt = sanitized(raw);
                String arguments = sanitized(call.request().arguments());
                characters += (long) receipt.length() + arguments.length();
                if (characters > EvidenceSnapshotStore.MAX_BYTES) throw new EvidenceSnapshotStore.UnavailableException("本节点完整证据超过持久化材料边界；原始回执未被裁剪冒充完整");
                ToolResult parsed = ToolResult.fromLegacy(raw);
                Map<String, Object> observation = new LinkedHashMap<>();
                observation.put("toolName", call.request().name()); observation.put("arguments", arguments);
                observation.put("status", parsed.status().name()); observation.put("receipt", receipt);
                observation.put("sequence", call.sequence()); observation.put("batch", call.batch());
                observation.put("callMessageIndex", call.messageIndex()); observation.put("resultMessageIndex", index);
                observation.put("errorCode", parsed.errorCode().name()); observation.put("success", parsed.isSuccess());
                observation.put("truncated", false); observation.put("resultSha256", sha256(raw));
                observation.put("sourceExcerpt", sources && parsed.isSuccess()
                        ? Objects.requireNonNullElse(FactualEvidencePolicy.sourceReceipt(call.request().name(), call.request().arguments(), raw, hint), "") : "");
                observations.add(observation); paired++;
            }
            index++;
        }
        observations.sort(java.util.Comparator.comparingInt(value -> (Integer) value.get("sequence")));
        if (!originals.isEmpty()) throw new EvidenceSnapshotStore.UnavailableException("本轮原始工具回执缺少配对调用，完整材料尚不能核验");
        Map<String, Object> full = new LinkedHashMap<>();
        full.put("schemaVersion", 1); full.put("kind", "EXECUTION_EVIDENCE"); full.put("storageBacked", true);
        full.put("claims", sanitized(claims)); full.put("claimsSha256", sha256(claims)); full.put("claimsTruncated", false);
        full.put("observations", observations); full.put("callCount", callCount); full.put("pairedCount", paired);
        full.put("unpairedCallCount", Math.max(0, callCount - paired)); full.put("unpairedResultCount", unmatched);
        full.put("omittedObservationCount", 0); full.put("truncated", false);
        full.put("complete", !observations.isEmpty() && callCount == paired && unmatched == 0);
        return serialize(full);
    }

    private static String build(String claims, Capture captured) {
        ExecutionEvidence evidence = captured.evidence();
        List<Observation> observations = new ArrayList<>(evidence.observations());
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("schemaVersion", 1);
        envelope.put("kind", "EXECUTION_EVIDENCE");
        envelope.put("claims", bounded(claims, MAX_CLAIMS_CHARS));
        envelope.put("claimsSha256", sha256(claims));
        envelope.put("claimsTruncated", sanitized(claims).length() > MAX_CLAIMS_CHARS);
        envelope.put("observations", observations);
        envelope.put("callCount", captured.calls());
        envelope.put("pairedCount", captured.paired());
        envelope.put("unpairedCallCount", captured.unpairedCalls());
        envelope.put("unpairedResultCount", captured.unpairedResults());
        envelope.put("omittedObservationCount", evidence.completeness().omittedObservationCount());
        envelope.put("complete", !observations.isEmpty() && captured.unpairedCalls() == 0
                && captured.unpairedResults() == 0
                && !Boolean.TRUE.equals(envelope.get("claimsTruncated"))
                && evidence.completeness().complete());
        if (evidence.completeness().truncated()) envelope.put("truncated", true);
        String encoded = serialize(envelope);
        if (encoded.length() <= MAX_ENVELOPE_CHARS) return encoded;
        envelope.put("complete", false);
        envelope.put("truncated", true);
        // Claims are expendable before actual observations. Measure encoded
        // JSON: a small quoted command output can expand several times here.
        while (serialize(envelope).length() > MAX_ENVELOPE_CHARS
                && !envelope.get("claims").toString().isEmpty()) {
            String previous = envelope.get("claims").toString();
            envelope.put("claims", previous.substring(0, previous.length() / 2));
            envelope.put("claimsTruncated", true);
        }
        while (observations.size() > 1 && serialize(envelope).length() > MAX_ENVELOPE_CHARS) {
            observations.remove(oldestDispensable(observations));
            envelope.put("omittedObservationCount", captured.paired() - observations.size());
        }
        if (serialize(envelope).length() > MAX_ENVELOPE_CHARS && !observations.isEmpty()) {
            Observation original = observations.get(0);
            // An excerpt is deliberately a different, unsigned diagnostic
            // format. It must never resemble a valid signed success receipt.
            observations.set(0, diagnosticObservation(original, 0));
            if (serialize(envelope).length() > MAX_ENVELOPE_CHARS)
                throw new IllegalStateException("evidence identity metadata exceeds bound");
            int low = 0, high = Math.min(6_000, original.receipt().length());
            while (low < high) {
                int middle = (low + high + 1) / 2;
                observations.set(0, diagnosticObservation(original, middle));
                if (serialize(envelope).length() <= MAX_ENVELOPE_CHARS) low = middle;
                else high = middle - 1;
            }
            observations.set(0, diagnosticObservation(original, low));
        }
        return serialize(envelope);
    }

    /** Keep the latest failed sandbox even if later bookkeeping/reads follow it. */
    private static int oldestDispensable(List<Observation> observations) {
        int protectedIndex = observations.size() - 1;
        for (int i = observations.size() - 1; i >= 0; i--) {
            Observation observation = observations.get(i);
            if ("sandbox_exec".equals(observation.toolName()) && !observation.success()) {
                protectedIndex = i;
                break;
            }
        }
        return protectedIndex == 0 ? 1 : 0;
    }

    private static Observation diagnosticObservation(Observation original, int tailChars) {
        return new Observation(original.toolName(), original.arguments(), original.status(),
                diagnosticReceipt(original.receipt(), original.status(), original.errorCode(),
                        original.success(), original.resultSha256(), tailChars),
                original.sequence(), original.batch(), original.callMessageIndex(), original.resultMessageIndex(),
                original.errorCode(), original.success(), true, original.resultSha256(), "");
    }

    /** Partial diagnostic data carries neither the original kind nor its HMAC. */
    private static String diagnosticReceipt(String raw, String status, String errorCode,
                                            boolean success, String hash, int tailChars) {
        Map<String, Object> excerpt = new LinkedHashMap<>();
        excerpt.put("kind", "EXECUTION_DIAGNOSTIC_EXCERPT");
        excerpt.put("diagnosticOnly", true);
        excerpt.put("truncated", true);
        excerpt.put("success", false);
        excerpt.put("originalSuccess", success);
        excerpt.put("originalStatus", status);
        excerpt.put("originalErrorCode", errorCode);
        excerpt.put("originalResultSha256", hash);
        String output = sanitized(raw);
        try {
            JsonNode root = JSON.reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(output);
            if (root != null && root.isObject()) {
                for (String key : List.of("error", "errorCode", "exitCode", "exit_code", "timedOut", "cancelled",
                        "cleanupConfirmed", "sourceUnchanged", "dispatched", "workspaceWriteback",
                        "sandboxChangesDiscarded", "oomKilled", "outputTruncated", "outputBytes")) {
                    JsonNode value = root.get(key);
                    if (value != null && value.isValueNode() && !value.isNull()) {
                        excerpt.put(key, value.isTextual() ? bounded(value.textValue(), 512) : value);
                    }
                }
                if (root.path("outputTail").isTextual()) output = root.path("outputTail").asText();
                else if (root.path("output").isTextual()) output = root.path("output").asText();
            }
        } catch (Exception invalidJson) {
            // Opaque tool text still has a useful tail, but cannot acquire
            // structured fields or a synthetic successful receipt.
        }
        int start = Math.max(0, output.length() - tailChars);
        if (start > 0 && start < output.length() && Character.isLowSurrogate(output.charAt(start))) start++;
        excerpt.put("outputTail", output.substring(start));
        excerpt.put("omittedOutputChars", start);
        return serialize(excerpt);
    }

    private record Call(int sequence, int batch, int messageIndex, ToolExecutionRequest request) {}
    private record Capture(ExecutionEvidence evidence, int calls, int paired, int unpairedCalls, int unpairedResults) {}

    /** A complete-looking subset must not hide missing, unpaired, or truncated receipts. */
    public record Completeness(boolean complete, boolean truncated, int callCount, int pairedCount,
                               int unpairedCallCount, int unpairedResultCount, int omittedObservationCount) {
        public Completeness {
            if (callCount < 0 || pairedCount < 0 || unpairedCallCount < 0 || unpairedResultCount < 0
                    || omittedObservationCount < 0) throw new IllegalArgumentException("negative evidence count");
        }
        static Completeness unknown() { return new Completeness(false, false, 0, 0, 0, 0, 0); }
    }

    /** Metadata lets a judge verify invocation and result order, not array order alone. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(value = "attemptIndex")
    public record Observation(String toolName, String arguments, String status, String receipt,
                              int sequence, int batch, int callMessageIndex, int resultMessageIndex,
                              String errorCode, boolean success, boolean truncated, String resultSha256,
                              String sourceExcerpt) {
        public Observation {
            toolName = Objects.requireNonNullElse(toolName, "").trim();
            arguments = Objects.requireNonNullElse(arguments, "");
            status = Objects.requireNonNullElse(status, "").trim();
            receipt = Objects.requireNonNullElse(receipt, "");
            errorCode = Objects.requireNonNullElse(errorCode, "").trim();
            resultSha256 = Objects.requireNonNullElse(resultSha256, "").trim();
            sourceExcerpt = Objects.requireNonNullElse(sourceExcerpt, "");
            if (StringUtils.isBlank(toolName) || toolName.length() > 120
                    || arguments.length() > EvidenceSnapshotStore.MAX_BYTES || status.length() > 64
                    || receipt.length() > EvidenceSnapshotStore.MAX_BYTES || errorCode.length() > 64 || sourceExcerpt.length() > 1_600) {
                throw new IllegalArgumentException("invalid execution observation");
            }
        }

        public Observation(String toolName, String arguments, String status, String receipt,
                           int sequence, int batch, int callMessageIndex, int resultMessageIndex,
                           String errorCode, boolean success, boolean truncated, String resultSha256) {
            this(toolName, arguments, status, receipt, sequence, batch, callMessageIndex, resultMessageIndex,
                    errorCode, success, truncated, resultSha256, "");
        }

        /** Backwards-compatible constructor for existing planner callers. */
        public Observation(String toolName, String arguments, String status, String receipt) {
            this(toolName, arguments, status, receipt, -1, -1, -1, -1, "",
                    "SUCCESS".equalsIgnoreCase(status), false, sha256(receipt));
        }
    }

    private static List<ChatMessage> currentTurn(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) return List.of();
        int start = 0;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof UserMessage) start = i + 1;
        }
        return List.copyOf(messages.subList(start, messages.size()));
    }

    private static String bounded(String value, int max) {
        String safe = sanitized(value);
        if (safe.length() <= max) return safe;
        String marker = "\n[execution evidence truncated; sha256=" + sha256(safe) + "]";
        return safe.substring(0, Math.max(0, max - marker.length())) + marker;
    }

    private static String sanitized(String value) {
        return TraceDataSanitizer.sanitize(value == null ? "" : value);
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String serialize(Map<String, Object> value) {
        try { return JSON.writeValueAsString(value); }
        catch (Exception e) { throw new IllegalStateException("cannot serialize execution evidence", e); }
    }
}
