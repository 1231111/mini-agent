package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Source grounding is a frozen acceptance requirement for externally researched facts. */
public final class FactualEvidencePolicy {
    public static final String SOURCE_CRITERION = "事实结论必须逐项由当前节点的工具来源支持；保留可追溯来源，明确标注无法核实、过时或相互矛盾的内容。";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FILE_SOURCES = Set.of("read_file", "read_package", "search_code", "codebase_search");
    private static final Set<String> WEB_SOURCES = Set.of("web_extract", "http_get");
    private static final String EXCERPT_KIND = "EXACT_SOURCE_EXCERPT";
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]{3,40}");
    private FactualEvidencePolicy() { }

    public static boolean applies(TaskNode node) {
        return node != null && Set.of("research", "web").contains(node.capability());
    }

    public static boolean hasCurrentSource(ExecutionEvidence evidence) {
        var completeness = evidence.completeness();
        // Failed or abbreviated diagnostic receipts remain visible to the judge. They
        // cannot poison a later complete source excerpt, nor count as source proof.
        if (completeness.unpairedCallCount() != 0 || completeness.unpairedResultCount() != 0
                || completeness.omittedObservationCount() != 0
                || evidence.modelClaims().contains("[execution evidence truncated;")) return false;
        return evidence.observations().stream().anyMatch(FactualEvidencePolicy::isSource);
    }

    static boolean hasCurrentSource(String envelope) {
        try {
            JsonNode root = JSON.readTree(envelope);
            if (root.path("claimsTruncated").asBoolean(false)) return false;
        } catch (Exception invalid) { return false; }
        return hasCurrentSource(ExecutionEvidence.fromEnvelope(envelope));
    }

    private static boolean isSource(ExecutionEvidence.Observation observation) {
        if (!observation.success() || observation.sequence() < 0
                || observation.resultMessageIndex() <= observation.callMessageIndex()
                || !observation.resultSha256().matches("[a-f0-9]{64}")
                || observation.arguments().contains("[execution evidence truncated;")) return false;
        try {
            JsonNode receipt = JSON.readTree(observation.sourceExcerpt());
            if (receipt != null && EXCERPT_KIND.equals(receipt.path("kind").asText())) {
                String quote = receipt.path("quote").asText("");
                int from = receipt.path("rangeStart").asInt(-1), to = receipt.path("rangeEnd").asInt(-1);
                return receipt.path("completeExcerpt").asBoolean(false) && !quote.isBlank()
                        && from >= 0 && to - from == quote.length() && to <= receipt.path("sourceCharacters").asInt(-1)
                        && sha256(quote).equals(receipt.path("quoteSha256").asText())
                        && observation.resultSha256().equals(receipt.path("originalReceiptSha256").asText())
                        && validLocator(observation.toolName(), receipt.path("locator").asText(""))
                        && matchesArguments(observation, receipt);
            }
        } catch (Exception ordinaryText) { /* A complete short legacy source may qualify below. */ }
        // A present but invalid excerpt cannot silently downgrade to legacy proof.
        if (!observation.sourceExcerpt().isEmpty()) return false;
        return !observation.truncated() && sha256(observation.receipt()).equals(observation.resultSha256())
                && sourceReceipt(observation.toolName(), observation.arguments(), observation.receipt(), "") != null;
    }

    /** Exact tool text with a traceable range; never a model-authored summary. */
    static String sourceReceipt(String tool, String arguments, String raw, String hint) {
        try {
            JsonNode args = JSON.readTree(arguments);
            if (args == null || !args.isObject() || raw == null || raw.isBlank()) return null;
            String locator, content = raw, type;
            String requestedLocator = "";
            boolean completeSource = true;
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (WEB_SOURCES.contains(tool)) {
                locator = args.path("url").asText("");
                type = "web";
                if ("web_extract".equals(tool)) {
                    JsonNode result = JSON.readTree(raw);
                    if (result == null || !result.path("success").asBoolean(false)
                            || !result.path("content").isTextual()) return null;
                    content = result.path("content").asText();
                    // Real page content is not automatically eligible for today's news.
                    for (String field : Set.of("publication_date", "date_verified", "citation_eligible", "extraction_backend")) {
                        JsonNode value = result.get(field);
                        if (value != null && value.isValueNode() && value.toString().length() <= 120)
                            metadata.put(field, value);
                    }
                    completeSource = !result.path("contentTruncated").asBoolean(false)
                            && !result.path("_contextTruncated").asBoolean(false);
                } else {
                    JsonNode result = JSON.readTree(raw);
                    if (result == null || !com.miniagent.agent.tool.HttpResponseReceipt.GET_KIND.equals(result.path("kind").asText())
                            || result.path("schemaVersion").asInt() != 1 || !result.path("success").asBoolean(false)
                            || result.path("statusCode").asInt() < 200 || result.path("statusCode").asInt() >= 300
                            || !locator.equals(result.path("requestedUrl").asText())
                            || !result.path("content").isTextual()) return null;
                    requestedLocator = locator;
                    locator = result.path("finalUrl").asText("");
                    content = result.path("content").asText();
                    if (!sha256(content).equals(result.path("returnedContentSha256").asText())) return null;
                    completeSource = !result.path("contentTruncated").asBoolean(true)
                            && !result.path("_contextTruncated").asBoolean(false);
                    metadata.put("statusCode", result.path("statusCode").asInt());
                    metadata.put("contentTruncated", !completeSource);
                }
            } else if (FILE_SOURCES.contains(tool)) {
                locator = args.path("path").asText("");
                if ("read_package".equals(tool)) locator = "package:" + args.path("packageName").asText("");
                type = "file";
            } else if ("browser_snapshot".equals(tool)) {
                JsonNode result = null;
                try { result = JSON.readTree(raw); } catch (Exception ignored) { }
                if (result != null && result.path("url").isTextual() && result.path("snapshot").isTextual()) {
                    locator = result.path("url").asText(); content = result.path("snapshot").asText();
                } else {
                    var match = Pattern.compile("^observationId=\\S+ url=(https?://\\S+)\\r?\\n").matcher(raw);
                    if (!match.find()) return null;
                    locator = match.group(1); content = raw.substring(match.end());
                }
                type = "browser";
            } else {
                // browser_extract_text returns a write receipt, not page content.
                return null;
            }
            if (!validLocator(tool, locator) || content.isBlank()) return null;
            locator = com.miniagent.agent.trace.TraceDataSanitizer.sanitize(locator);
            if (!validLocator(tool, locator)) return null;
            if (!requestedLocator.isEmpty()) {
                requestedLocator = com.miniagent.agent.trace.TraceDataSanitizer.sanitize(requestedLocator);
                if (!validWebUrl(requestedLocator)) return null;
            }
            content = com.miniagent.agent.trace.TraceDataSanitizer.sanitize(content);
            if (content.isBlank()) return null;
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("kind", EXCERPT_KIND); receipt.put("sourceType", type); receipt.put("locator", locator);
            if (!requestedLocator.isEmpty()) receipt.put("requestedLocator", requestedLocator);
            receipt.put("originalReceiptSha256", sha256(raw)); receipt.put("sourceSha256", sha256(content));
            receipt.put("sourceCharacters", content.length()); receipt.put("sanitizedView", true);
            receipt.put("metadata", metadata);
            int from = excerptStart(content, hint, 700);
            int length = Math.min(700, content.length() - from);
            while (length > 0) {
                int end = Math.min(content.length(), from + length);
                if (end < content.length() && Character.isHighSurrogate(content.charAt(end - 1))) end--;
                String quote = content.substring(from, end);
                receipt.put("rangeStart", from); receipt.put("rangeEnd", end);
                receipt.put("quote", quote); receipt.put("quoteSha256", sha256(quote));
                receipt.put("completeExcerpt", true);
                receipt.put("completeSource", completeSource && from == 0 && end == content.length());
                String encoded = JSON.writeValueAsString(receipt);
                if (encoded.length() <= 1_500) return encoded;
                length /= 2;
            }
            return null;
        } catch (Exception invalid) { return null; }
    }

    private static int excerptStart(String content, String hint, int width) {
        if (content.length() <= width || hint == null || hint.isBlank()) return 0;
        Set<String> terms = new LinkedHashSet<>();
        var words = WORD.matcher(hint.toLowerCase(java.util.Locale.ROOT));
        while (words.find() && terms.size() < 80) {
            String word = words.group();
            if (word.chars().anyMatch(c -> c > 127)) {
                for (int i = 0; i + 2 <= word.length() && terms.size() < 80; i += 2) terms.add(word.substring(i, i + 2));
            } else if (word.length() >= 4) terms.add(word);
        }
        String lower = content.toLowerCase(java.util.Locale.ROOT);
        int selected = 0, best = 0;
        for (int from = 0; from < content.length(); from += width / 2) {
            String window = lower.substring(from, Math.min(lower.length(), from + width));
            int score = 0;
            for (String term : terms) if (window.contains(term)) score++;
            if (score > best) { selected = from; best = score; }
        }
        if (selected > 0 && Character.isLowSurrogate(content.charAt(selected))) selected--;
        return selected;
    }

    static Set<String> sourceUrls(ExecutionEvidence evidence) {
        Set<String> urls = new LinkedHashSet<>();
        for (var observation : evidence.observations()) {
            if (!WEB_SOURCES.contains(observation.toolName()) || observation.sequence() < 0
                    || observation.resultMessageIndex() <= observation.callMessageIndex()) continue;
            try {
                String url = JSON.readTree(observation.arguments()).path("url").asText("");
                if (validWebUrl(url) && urls.size() < 32) urls.add(url);
            } catch (Exception ignored) { }
        }
        return Set.copyOf(urls);
    }

    static boolean validWebUrl(String value) {
        try {
            URI uri = URI.create(value);
            return value.length() <= 1_000 && !value.contains("[REDACTED]")
                    && Set.of("https", "http").contains(uri.getScheme())
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null;
        } catch (Exception invalid) { return false; }
    }

    private static boolean validLocator(String tool, String locator) {
        if (FILE_SOURCES.contains(tool)) return !locator.isBlank() && locator.length() <= 500
                && (!"read_package".equals(tool) || locator.matches("package:[A-Za-z_$][A-Za-z0-9_$.]*"));
        return (WEB_SOURCES.contains(tool) || "browser_snapshot".equals(tool)) && validWebUrl(locator);
    }

    private static boolean matchesArguments(ExecutionEvidence.Observation observation, JsonNode receipt) {
        if ("browser_snapshot".equals(observation.toolName())) return true;
        try {
            JsonNode args = JSON.readTree(observation.arguments());
            String expected = WEB_SOURCES.contains(observation.toolName()) ? args.path("url").asText("")
                    : "read_package".equals(observation.toolName()) ? "package:" + args.path("packageName").asText("")
                    : args.path("path").asText("");
            if ("http_get".equals(observation.toolName())) return expected.equals(receipt.path("requestedLocator").asText())
                    && validWebUrl(receipt.path("locator").asText());
            return receipt.path("locator").asText().equals(expected);
        } catch (Exception invalid) { return false; }
    }

    static String withArtifact(String snapshot, String sourceEvidence) {
        try {
            Map<String, Object> combined = new LinkedHashMap<>();
            combined.put("kind", "GROUNDED_FILE_ACCEPTANCE");
            combined.put("artifact", JSON.readTree(snapshot)); combined.put("sourceEvidence", JSON.readTree(sourceEvidence));
            return JSON.writeValueAsString(combined);
        } catch (Exception invalid) { return null; }
    }

    static String artifactIn(String evidence) {
        try {
            JsonNode root = JSON.readTree(evidence);
            return "GROUNDED_FILE_ACCEPTANCE".equals(root.path("kind").asText())
                    ? JSON.writeValueAsString(root.path("artifact")) : evidence;
        } catch (Exception invalid) { return evidence; }
    }

    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
