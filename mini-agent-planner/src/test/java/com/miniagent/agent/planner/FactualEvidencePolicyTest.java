package com.miniagent.agent.planner;

import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import com.miniagent.agent.core.LoopTurnPolicy;
import com.miniagent.agent.tool.WorkspaceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class FactualEvidencePolicyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path workspace;
    @AfterEach void cleanup() { WorkspaceContext.clearAll(); }
    @Test void selfReportedFactsAndSearchSummariesCannotPassSourceAcceptance() {
        var judge = mock(LlmJudgeTodoValidator.class);
        var evaluator = evaluator(judge);
        var node = research(DoneWhen.judge(FactualEvidencePolicy.SOURCE_CRITERION));
        assertThat(evaluator.evaluateAfterLoop(node, "I verified every claim against primary sources").ok()).isFalse();
        assertThat(evaluator.evaluateAfterLoop(node, receipt("web_search", "search summary")).ok()).isFalse();
        verifyNoInteractions(judge);
    }

    @Test void currentSourceStillNeedsIndependentSemanticVerification() {
        var judge = mock(LlmJudgeTodoValidator.class);
        when(judge.validateFeedback(any(), anyString())).thenReturn(AcceptanceFeedback.pass(
                FactualEvidencePolicy.SOURCE_CRITERION, "source supports claims", AcceptanceFeedback.Protocol.STRUCTURED));
        var node = research(DoneWhen.judge(FactualEvidencePolicy.SOURCE_CRITERION));
        String evidence = receipt("http_get", "Source: https://example.org/report; observed: 2026-11-28; measured value=12");
        assertThat(evaluator(judge).evaluateAfterLoop(node, evidence).ok()).isTrue();
        verify(judge).validateFeedback(any(), eq(evidence));
        assertThat(evaluator(null).evaluateAfterLoop(node, evidence).ok()).isFalse();
    }

    @Test void sourceConditionCannotBeRemovedByReplanningOrOldSnapshots() {
        var judge = mock(LlmJudgeTodoValidator.class);
        assertThat(evaluator(judge).evaluateAfterLoop(research(DoneWhen.note()), receipt("http_get", "source")).ok()).isFalse();
        verifyNoInteractions(judge);
    }

    @Test void truncatedFailedAndPreviousTurnSourcesDoNotQualify() {
        assertThat(FactualEvidencePolicy.hasCurrentSource(ExecutionEvidence.fromEnvelope(
                receipt("http_get", "x".repeat(3000))))).isFalse();
        assertThat(FactualEvidencePolicy.hasCurrentSource(ExecutionEvidence.fromEnvelope(
                receipt("http_get", "{\"success\":false,\"errorCode\":\"NOT_FOUND\"}")))).isFalse();
        var call = AiMessage.from(ToolExecutionRequest.builder().id("old").name("http_get").arguments("{}").build());
        String previousTurn = ExecutionEvidence.build("new claim", List.of(call,
                ToolExecutionResultMessage.from("old", "http_get", "old source"), UserMessage.from("current node")));
        assertThat(FactualEvidencePolicy.hasCurrentSource(ExecutionEvidence.fromEnvelope(previousTurn))).isFalse();
    }

    @Test void longSourceKeepsOriginalTruncationAndAddsExactHashBoundExcerptForJudge() throws Exception {
        String body = "intro ".repeat(500) + "The measured zirconium value is 12 on 2026-11-28." + " trailing".repeat(500);
        String raw = JSON.writeValueAsString(Map.of("success", true, "url", "https://example.org/report",
                "citation_eligible", false, "content", body));
        String envelope = ExecutionEvidence.buildSources("zirconium measured value is 12", messages("web_extract", raw), "zirconium measured value 12");
        var captured = ExecutionEvidence.fromEnvelope(envelope);
        assertThat(captured.observations()).hasSize(1);
        var observation = captured.observations().getFirst();
        assertThat(observation.truncated()).isTrue();
        assertThat(observation.receipt()).contains("execution evidence truncated");
        var excerpt = JSON.readTree(observation.sourceExcerpt());
        assertThat(excerpt.path("completeExcerpt").asBoolean()).isTrue();
        assertThat(excerpt.path("completeSource").asBoolean()).isFalse();
        assertThat(excerpt.path("originalReceiptSha256").asText()).isEqualTo(observation.resultSha256());
        assertThat(excerpt.path("quote").asText()).contains("zirconium");
        assertThat(body.substring(excerpt.path("rangeStart").asInt(), excerpt.path("rangeEnd").asInt()))
                .isEqualTo(excerpt.path("quote").asText());
        assertThat(excerpt.path("metadata").path("citation_eligible").asBoolean()).isFalse();
        assertThat(FactualEvidencePolicy.hasCurrentSource(envelope)).isTrue();
        var judge = mock(LlmJudgeTodoValidator.class);
        when(judge.validateFeedback(any(), anyString())).thenReturn(AcceptanceFeedback.pass(
                FactualEvidencePolicy.SOURCE_CRITERION, "quoted source supports conclusion", AcceptanceFeedback.Protocol.STRUCTURED));
        assertThat(evaluator(judge).evaluateAfterLoop(research(DoneWhen.judge(FactualEvidencePolicy.SOURCE_CRITERION)), envelope).ok()).isTrue();
        verify(judge).validateFeedback(any(), eq(envelope));
    }

    @Test void oldFailedDiagnosticCannotPoisonLaterValidSourceAndCannotCountAsSourceItself() throws Exception {
        var calls = new java.util.ArrayList<dev.langchain4j.data.message.ChatMessage>();
        calls.add(UserMessage.from("research node"));
        calls.add(AiMessage.from(ToolExecutionRequest.builder().id("failed").name("web_extract").arguments("{\"url\":\"https://example.org/report\"}").build()));
        calls.add(ToolExecutionResultMessage.from("failed", "web_extract", JSON.writeValueAsString(Map.of("success", false, "error", "failure".repeat(600)))));
        assertThat(FactualEvidencePolicy.hasCurrentSource(ExecutionEvidence.buildSources("value 12", calls, "value"))).isFalse();
        calls.add(AiMessage.from(ToolExecutionRequest.builder().id("valid").name("http_get").arguments("{\"url\":\"https://example.org/report\"}").build()));
        calls.add(ToolExecutionResultMessage.from("valid", "http_get", httpReceipt(200, "https://example.org/report", "measured value=12")));
        String encoded = ExecutionEvidence.buildSources("value 12", calls, "value");
        assertThat(FactualEvidencePolicy.hasCurrentSource(encoded)).isTrue();
        var observations = ExecutionEvidence.fromEnvelope(encoded).observations();
        assertThat(observations).hasSize(2);
        assertThat(observations.getFirst().success()).isFalse();
        assertThat(observations.getFirst().truncated()).isTrue();
        assertThat(observations.getFirst().sourceExcerpt()).isEmpty();
    }

    @Test void sourceExcerptHashAndOriginCannotBeSubstituted() throws Exception {
        String envelope = ExecutionEvidence.buildSources("value is 12", messages("http_get", "value is 12"), "value");
        ObjectNode root = (ObjectNode) JSON.readTree(envelope);
        ObjectNode observation = (ObjectNode) root.path("observations").get(0);
        ObjectNode excerpt = (ObjectNode) JSON.readTree(observation.path("sourceExcerpt").asText());
        excerpt.put("quote", "forged value 100");
        observation.put("sourceExcerpt", JSON.writeValueAsString(excerpt));
        assertThat(FactualEvidencePolicy.hasCurrentSource(JSON.writeValueAsString(root))).isFalse();
        assertThat(FactualEvidencePolicy.hasCurrentSource(ExecutionEvidence.buildSources("x".repeat(9000),
                messages("http_get", "value is 12"), "value"))).isFalse();
        assertThat(FactualEvidencePolicy.hasCurrentSource(ExecutionEvidence.buildSources("value is 12",
                messages("browser_extract_text", "{\"success\":true,\"path\":\"_source.md\"}"), "value"))).isFalse();
    }

    @Test void researchFileAcceptanceReceivesRealArtifactAndSourceTogether() throws Exception {
        WorkspaceContext.setRootOverride(workspace);
        Files.writeString(workspace.resolve("report.md"), "# Measured result\nzirconium measured value is 12\n");
        var node = research(DoneWhen.file("report.md", "报告需包含实际测量结果")
                .withChecks(List.of(FactualEvidencePolicy.SOURCE_CRITERION)));
        var bound = NodeOutputBinder.bind(node, "report.md", messages("http_get", "zirconium measured value is 12"), "");
        assertThat(FactualEvidencePolicy.hasCurrentSource(bound.evidence())).isTrue();
        var judge = mock(LlmJudgeTodoValidator.class);
        when(judge.acceptanceIdentity()).thenReturn("test-independent-judge");
        when(judge.validateFeedback(any(), anyString())).thenAnswer(invocation -> {
            var item = (com.miniagent.agent.todo.TaskTodoStore.TodoItem) invocation.getArgument(0);
            var data = JSON.readTree((String) invocation.getArgument(1));
            assertThat(data.path("kind").asText()).isEqualTo("GROUNDED_FILE_ACCEPTANCE");
            assertThat(data.path("artifact").path("content").asText()).contains("zirconium measured value is 12");
            assertThat(data.path("sourceEvidence").path("observations").size()).isEqualTo(1);
            return AcceptanceFeedback.pass(item.doneWhen().substring("llm_judge:".length()),
                    "actual artifact and source agree", AcceptanceFeedback.Protocol.STRUCTURED);
        });
        assertThat(evaluator(judge).evaluateAfterLoop(node, bound.evidence()).ok()).isTrue();
        verify(judge, times(2)).validateFeedback(any(), anyString());
        Files.writeString(workspace.resolve("report.md"), "");
        assertThat(evaluator(judge).evaluateAfterLoop(node, bound.evidence()).ok()).isFalse();
    }

    @Test void sourceRepairUsesOnlyPreviouslyObservedExactUrlsAndKeepsBudget() {
        var node = research(DoneWhen.judge(FactualEvidencePolicy.SOURCE_CRITERION));
        var snapshot = new StateSnapshot(1, "source-repair", "execution", null,
                new TaskGraph(List.of(node)), Map.of(), Map.of(), List.of(), 0);
        String envelope = receipt("http_get", "x".repeat(3000));
        var feedback = AcceptanceFeedback.missing(FactualEvidencePolicy.SOURCE_CRITERION,
                "missing current source", List.of("read original source"));
        var admitted = EvidenceRepairPolicy.admission(snapshot, node, feedback, envelope, Set.of());
        assertThat(admitted).isNotEmpty();
        var repair = EvidenceRepairPolicy.put(snapshot, node.id(), admitted);
        assertThat(EvidenceRepairPolicy.allowedUrls(repair, node.id())).containsExactly("https://example.org/report");
        AtomicInteger reservations = new AtomicInteger();
        var policy = new EvidenceRepairPolicy(LoopTurnPolicy.NONE, Set.of(),
                EvidenceRepairPolicy.allowedUrls(repair, node.id()), () -> { reservations.incrementAndGet(); return ""; });
        assertThat(policy.denyToolInvocation("web_extract", "{\"url\":\"https://example.org/report\"}")).isNull();
        assertThat(policy.denyToolInvocation("http_get", "{\"url\":\"https://other.org/report\"}")).isNotNull();
        assertThat(policy.denyToolInvocation("http_post", "{\"url\":\"https://example.org/report\"}")).isNotNull();
        assertThat(policy.denyToolInvocation("web_extract", "{\"url\":\"https://example.org/report?changed=1\"}")).isNotNull();
        assertThat(reservations.get()).isEqualTo(1);
        assertThat(EvidenceRepairPolicy.admission(snapshot, node, feedback,
                "I read https://example.org/report", Set.of())).isEmpty();
    }

    @Test void httpSourceRequiresSuccessfulTransportAndUsesTheObservedFinalOrigin() throws Exception {
        String args = "{\"url\":\"https://example.org/report\"}";
        assertThat(FactualEvidencePolicy.sourceReceipt("http_get", args, "404 HTML or unversioned body", "")).isNull();
        for (int code : new int[]{403, 404, 500}) {
            assertThat(FactualEvidencePolicy.hasCurrentSource(ExecutionEvidence.buildSources("value 12",
                    messages("http_get", httpReceipt(code, "https://example.org/report", "HTML value 12")), "value"))).isFalse();
        }
        String envelope = ExecutionEvidence.buildSources("value 12",
                messages("http_get", httpReceipt(200, "https://example.org/final", "value 12")), "value");
        assertThat(FactualEvidencePolicy.hasCurrentSource(envelope)).isTrue();
        var excerpt = JSON.readTree(ExecutionEvidence.fromEnvelope(envelope).observations().getFirst().sourceExcerpt());
        assertThat(excerpt.path("locator").asText()).isEqualTo("https://example.org/final");
        assertThat(excerpt.path("requestedLocator").asText()).isEqualTo("https://example.org/report");
    }

    @Test void aBoundedHttpPreviewCannotClaimTheEntireRemoteSourceWasSubmitted() throws Exception {
        String result = httpReceipt(200, "https://example.org/report", "value 12 ".repeat(2000));
        String envelope = ExecutionEvidence.buildSources("value 12", messages("http_get", result), "value");
        assertThat(FactualEvidencePolicy.hasCurrentSource(envelope)).isTrue();
        var excerpt = JSON.readTree(ExecutionEvidence.fromEnvelope(envelope).observations().getFirst().sourceExcerpt());
        assertThat(excerpt.path("completeExcerpt").asBoolean()).isTrue();
        assertThat(excerpt.path("completeSource").asBoolean()).isFalse();
    }

    @Test void redirectedSourceMustNotPersistCredentialsInItsRequestedLocator() throws Exception {
        String requested = "https://example.org/report?api_key=private-test-credential";
        String raw = com.miniagent.agent.tool.HttpResponseReceipt.from(requested,
                new com.miniagent.agent.security.GuardedHttpClient.Response(200, java.net.URI.create("https://example.org/final"),
                        java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true), "value 12".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String excerpt = FactualEvidencePolicy.sourceReceipt("http_get", JSON.writeValueAsString(Map.of("url", requested)), raw, "value");
        // A masked credential is no longer a fetchable exact URL; do not manufacture one.
        assertThat(excerpt).isNull();
    }

    private StepEvaluator evaluator(LlmJudgeTodoValidator judge) {
        var properties = new PlannerProperties();
        properties.setSourceEvidenceRequired(true);
        return new StepEvaluator(properties, new PlannerMetrics(), judge);
    }
    private TaskNode research(DoneWhen done) {
        return new TaskNode("research", "Find supported facts", "research", List.of(), List.of(), List.of("facts"),
                TaskNodeStatus.PENDING, 50, done, "", "", 0, "");
    }
    private String receipt(String tool, String result) {
        return ExecutionEvidence.build("The reported value is 12", messages(tool, result));
    }
    private List<dev.langchain4j.data.message.ChatMessage> messages(String tool, String result) {
        if ("http_get".equals(tool) && !result.startsWith("{")) result = httpReceipt(200, "https://example.org/report", result);
        var request = ToolExecutionRequest.builder().id("source").name(tool).arguments("{\"url\":\"https://example.org/report\"}").build();
        return List.of(UserMessage.from("research node"), AiMessage.from(request),
                ToolExecutionResultMessage.from("source", tool, result));
    }
    private String httpReceipt(int status, String finalUrl, String content) {
        return com.miniagent.agent.tool.HttpResponseReceipt.from("https://example.org/report",
                new com.miniagent.agent.security.GuardedHttpClient.Response(status, java.net.URI.create(finalUrl),
                        java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true), content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
