package com.miniagent.agent.todo;

import com.miniagent.common.model.EffectiveModelContext;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

class LlmJudgeTodoValidatorContractTest {

    @AfterEach
    void clearModelContext() {
        EffectiveModelContext.clear();
    }

    @Test
    void judgePromptTreatsFrozenCriteriaAsTheOnlyAcceptanceContract() {
        String frozenDoneWhen = "llm_judge:文件内容说明五步页面链路和主要交互";
        TaskTodoStore.TodoItem item = new TaskTodoStore.TodoItem(7,
                "完成并验收页面文件，说明五步页面链路和主要交互",
                TaskTodoStore.Status.in_progress, "", frozenDoneWhen,
                "页面内容已检查，包含五步链路和主要交互。没有收集文件修改时间。",
                "", List.of(), 0, 0);
        AtomicReference<List<ChatMessage>> submitted = new AtomicReference<>();
        ChatModel model = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        when(response.aiMessage()).thenReturn(AiMessage.from("PASS\n证据满足冻结的页面内容标准"));
        when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            assertThat(request.parameters().maxOutputTokens()).isEqualTo(LlmJudgeTodoValidator.MAX_OUTPUT_TOKENS);
            submitted.set(request.messages());
            return response;
        });
        LlmJudgeTodoValidator validator = new LlmJudgeTodoValidator();
        ReflectionTestUtils.setField(validator, "chatModel", model);

        String error = validator.validate(item, item.evidence());

        assertThat(error).isNull();
        String systemPrompt = submitted.get().get(0).toString();
        String untrustedPayload = submitted.get().get(1).toString();
        String frozenCriterion = frozenDoneWhen.substring("llm_judge:".length());
        assertThat(systemPrompt).contains("冻结的验收契约", "criteria/checks", "追加条件",
                "修改时间/mtime", "行数");
        assertThat(untrustedPayload).contains(frozenCriterion, "五步页面链路和主要交互")
                .doesNotContain("llm_judge:");
        assertThat(item.doneWhen()).isEqualTo(frozenDoneWhen);
        assertThat(item.doneWhen()).doesNotContain("mtime", "修改时间", "行数");
    }

    @Test
    void aJudgeFailureReasonCannotRewriteThePersistedAcceptanceContract() {
        String frozenDoneWhen = "llm_judge:报告给出三项结论";
        TaskTodoStore.TodoItem item = new TaskTodoStore.TodoItem(3, "生成报告",
                TaskTodoStore.Status.in_progress, "", frozenDoneWhen,
                "报告包含三项结论。", "", List.of(), 0, 0);
        ChatModel model = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        when(response.aiMessage()).thenReturn(AiMessage.from("FAIL\n缺少文件修改时间"));
        when(model.chat(any(ChatRequest.class))).thenReturn(response);
        LlmJudgeTodoValidator validator = new LlmJudgeTodoValidator();
        ReflectionTestUtils.setField(validator, "chatModel", model);

        String error = validator.validate(item, item.evidence());

        assertThat(error).contains("缺少文件修改时间");
        assertThat(item.doneWhen()).isEqualTo(frozenDoneWhen);
    }

    @Test void configured32kIndependentJudgeReceivesFullChineseSourceAndFileTogether() throws Exception {
        ObjectMapper json = new ObjectMapper();
        String file = "报告结论：原始资料显示本期测量结果为十二，统计范围与日期保持一致。\n".repeat(60);
        String source = "原始测量记录：本期测量结果为十二，发布日期为2026年11月28日。\n".repeat(55);
        String evidence = json.writeValueAsString(Map.of("kind", "GROUNDED_FILE_ACCEPTANCE",
                "artifact", Map.of("kind", "ACCEPTANCE_FILE_SNAPSHOT", "content", file),
                "sourceEvidence", Map.of("kind", "EXECUTION_EVIDENCE", "observations", List.of(
                        Map.of("receipt", source, "sourceExcerpt", Map.of("quote", source.substring(0, 700), "completeExcerpt", true))))));
        var item = item("报告每项事实必须由原始测量记录支持", evidence);
        var model = mock(ChatModel.class);
        var response = mock(ChatResponse.class);
        when(response.aiMessage()).thenReturn(AiMessage.from("PASS\n原始资料与实际文件相符"));
        AtomicReference<List<ChatMessage>> submitted = new AtomicReference<>();
        when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            assertThat(request.parameters().maxOutputTokens()).isEqualTo(512);
            assertThat(request.parameters().maxOutputTokens()).isEqualTo(LlmJudgeTodoValidator.MAX_OUTPUT_TOKENS);
            submitted.set(request.messages());
            return response;
        });
        var validator = new LlmJudgeTodoValidator();
        ReflectionTestUtils.setField(validator, "dedicatedJudge", model);
        ReflectionTestUtils.setField(validator, "requireIndependentJudge", true);
        ReflectionTestUtils.setField(validator, "judgeContextWindow", 32_768);

        assertThat(validator.validateFeedback(item, evidence).passed()).isTrue();
        String data = ((dev.langchain4j.data.message.UserMessage) submitted.get().get(1)).singleText();
        assertThat(data.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(8_192)
                .isLessThanOrEqualTo(validator.acceptanceDataBudgetBytes());
        assertThat(json.readTree(data).path("evidence").asText()).isEqualTo(evidence);
        System.out.println("JUDGE_CONTEXT_CALC minimum=" + LlmJudgeTodoValidator.minimumProductionContextWindow()
                + " dataBytes=" + data.getBytes(StandardCharsets.UTF_8).length
                + " dataBudget32k=" + validator.acceptanceDataBudgetBytes());
    }

    @Test void oversizedActualDataFailsClosedWithMeasuredBudgetAndKeepsEvidence() {
        String evidence = "中".repeat(15_000);
        var item = item("保留全部原始事实", evidence);
        var model = mock(ChatModel.class);
        var validator = new LlmJudgeTodoValidator();
        ReflectionTestUtils.setField(validator, "dedicatedJudge", model);
        ReflectionTestUtils.setField(validator, "judgeContextWindow", 32_768);
        var feedback = validator.validateFeedback(item, evidence);
        assertThat(feedback.kind()).isEqualTo(AcceptanceFeedback.FailureKind.JUDGE_UNAVAILABLE);
        assertThat(feedback.reason()).contains("UTF-8 字节", "可用", "原始证据保留", "拆分文件或冻结判据", "AGENT_JUDGE_CONTEXT_WINDOW");
        assertThat(item.evidence()).isEqualTo(evidence);
        assertThat(validator.reviewPayloadFitsContext(Integer.MAX_VALUE)).isFalse();
        verifyNoInteractions(model);
    }

    @Test void absoluteEvidenceBoundaryNeverInvokesJudgeOrDiscardsOriginalMaterial() {
        String evidence = "中".repeat(LlmJudgeTodoValidator.MAX_EVIDENCE_CHARS + 1);
        var model = mock(ChatModel.class);
        var validator = new LlmJudgeTodoValidator();
        ReflectionTestUtils.setField(validator, "dedicatedJudge", model);
        ReflectionTestUtils.setField(validator, "judgeContextWindow", 131_072);
        var item = item("验收文件", evidence);
        assertThat(validator.validateFeedback(item, evidence).reason()).contains("48001", "48000", "原始证据保留");
        assertThat(item.evidence()).isEqualTo(evidence);
        verifyNoInteractions(model);
    }

    private TaskTodoStore.TodoItem item(String criterion, String evidence) {
        return new TaskTodoStore.TodoItem(1, "核验中文研究报告", TaskTodoStore.Status.in_progress,
                "", "llm_judge:" + criterion, evidence, "", List.of(), 0, 0);
    }
}
