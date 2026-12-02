package com.miniagent.agent.todo;

import com.miniagent.common.model.EffectiveModelContext;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmJudgeOutputBudgetTest {
    private static final String CRITERION = "实际结果为负数";
    private static final String EVIDENCE = "实际结果 -120，必须依据该事实判定。";

    @AfterEach void clearContext() { EffectiveModelContext.clear(); }

    @Test void officialBoundDeepSeekDisablesThinkingOnlyOnTheJudgeRequestAndRecoversLength() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(
                response("", "synthetic reasoning".repeat(60), FinishReason.LENGTH),
                response(validVerdict(), "", FinishReason.STOP));
        EffectiveModelContext.set(model, null, 32768, true);
        LlmJudgeTodoValidator validator = validator(model);

        assertThat(validator.validateFeedback(item(), EVIDENCE).passed()).isTrue();

        List<ChatRequest> requests = requests(model, 2);
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.parameters()).isInstanceOf(OpenAiChatRequestParameters.class);
            assertThat(((OpenAiChatRequestParameters) request.parameters()).customParameters())
                    .isEqualTo(Map.of("thinking", Map.of("type", "disabled")));
            assertThat(request.parameters().responseFormat()).isEqualTo(ResponseFormat.JSON);
        });
        assertThat(requests.get(0).parameters().maxOutputTokens()).isEqualTo(512);
        assertThat(requests.get(1).parameters().maxOutputTokens()).isEqualTo(2048);
        assertThat(requests.get(0).messages().get(1)).isEqualTo(requests.get(1).messages().get(1));
        assertThat(((UserMessage) requests.get(1).messages().get(1)).singleText()).contains(EVIDENCE);
        assertThat(EffectiveModelContext.currentChat()).isSameAs(model);
        assertThat(EffectiveModelContext.currentSendThinking()).isTrue();
    }

    @Test void ordinaryInvalidAndEmptyRepliesRetryWithoutAnOutputBudgetIncrease() {
        for (String invalid : List.of("{}", "")) {
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenReturn(
                    response(invalid, "", FinishReason.STOP), response(validVerdict(), "", FinishReason.STOP));

            assertThat(validator(model).validateFeedback(item(), EVIDENCE).passed()).isTrue();
            assertThat(requests(model, 2)).allSatisfy(request -> {
                assertThat(request.parameters().maxOutputTokens()).isEqualTo(512);
                assertThat(request.parameters()).isNotInstanceOf(OpenAiChatRequestParameters.class);
            });
        }
    }

    @Test void repeatedLengthRemainsInvalidEvenIfATruncatedReplyLooksLikeValidJson() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(
                response("{\"schemaVersion\":1", "synthetic reasoning", FinishReason.LENGTH),
                response(validVerdict(), "synthetic reasoning", FinishReason.LENGTH));

        AcceptanceFeedback feedback = validator(model).validateFeedback(item(), EVIDENCE);

        assertThat(feedback.passed()).isFalse();
        assertThat(feedback.kind()).isEqualTo(AcceptanceFeedback.FailureKind.INVALID_RESPONSE);
        assertThat(feedback.nextAction()).isEqualTo(AcceptanceFeedback.NextAction.WAIT_FOR_JUDGE);
        assertThat(requests(model, 2).get(1).parameters().maxOutputTokens()).isEqualTo(2048);
    }

    @Test void lengthRetryCannotExceedContextOrTrimFrozenEvidence() {
        ChatModel model = mock(ChatModel.class);
        LlmJudgeTodoValidator validator = validator(model);
        when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            long bytes = request.messages().stream().mapToLong(message -> {
                String text = message instanceof UserMessage user ? user.singleText()
                        : ((dev.langchain4j.data.message.SystemMessage) message).text();
                return text.getBytes(StandardCharsets.UTF_8).length;
            }).sum();
            ReflectionTestUtils.setField(validator, "judgeContextWindow", Math.toIntExact(bytes + 512 + 256));
            return response("", "synthetic reasoning", FinishReason.LENGTH);
        });

        AcceptanceFeedback feedback = validator.validateFeedback(item(), EVIDENCE);

        assertThat(feedback.kind()).isEqualTo(AcceptanceFeedback.FailureKind.JUDGE_UNAVAILABLE);
        assertThat(feedback.reason()).contains("上下文预算", "证据保持不变");
        assertThat(((UserMessage) requests(model, 1).get(0).messages().get(1)).singleText()).contains(EVIDENCE);
    }

    @Test void dedicatedThinkingOverrideRequiresAnExactCanonicalOfficialEndpoint() {
        for (String endpoint : List.of("https://api.deepseek.com", "https://api.deepseek.com:443/v1/")) {
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenReturn(response(validVerdict(), "", FinishReason.STOP));
            LlmJudgeTodoValidator validator = validator(model);
            ReflectionTestUtils.setField(validator, "dedicatedJudge", model);
            ReflectionTestUtils.setField(validator, "judgeBaseUrl", endpoint);

            assertThat(validator.validateFeedback(item(), EVIDENCE).passed()).isTrue();
            assertThat(((OpenAiChatRequestParameters) requests(model, 1).get(0).parameters()).customParameters())
                    .isEqualTo(Map.of("thinking", Map.of("type", "disabled")));
        }
        for (String endpoint : List.of("https://api.deepseek.com.evil.test/v1", "http://api.deepseek.com/v1",
                "https://api.deepseek.com:444/v1", "https://user@api.deepseek.com/v1",
                "https://api.deepseek.com/v1?x=1", "https://api.deepseek.com/v1#fragment",
                "https://api.deepseek.com/other")) {
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenReturn(response(validVerdict(), "", FinishReason.STOP));
            LlmJudgeTodoValidator validator = validator(model);
            ReflectionTestUtils.setField(validator, "dedicatedJudge", model);
            ReflectionTestUtils.setField(validator, "judgeBaseUrl", endpoint);

            assertThat(validator.validateFeedback(item(), EVIDENCE).passed()).isTrue();
            assertThat(requests(model, 1).get(0).parameters()).isNotInstanceOf(OpenAiChatRequestParameters.class);
        }
    }

    @Test void boundProviderWithoutTheOfficialMarkerKeepsItsReasoningCompatibility() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(response(validVerdict(), "provider reasoning", FinishReason.STOP));
        EffectiveModelContext.set(model, null, 32768, false);

        assertThat(validator(model).validateFeedback(item(), EVIDENCE).passed()).isTrue();
        assertThat(requests(model, 1).get(0).parameters()).isNotInstanceOf(OpenAiChatRequestParameters.class);
        assertThat(EffectiveModelContext.currentSendThinking()).isFalse();
    }

    private static LlmJudgeTodoValidator validator(ChatModel model) {
        LlmJudgeTodoValidator validator = new LlmJudgeTodoValidator();
        ReflectionTestUtils.setField(validator, "chatModel", model);
        ReflectionTestUtils.setField(validator, "judgeContextWindow", 32768);
        ReflectionTestUtils.setField(validator, "structuredJsonResponse", true);
        return validator;
    }

    private static List<ChatRequest> requests(ChatModel model, int calls) {
        ArgumentCaptor<ChatRequest> captured = ArgumentCaptor.forClass(ChatRequest.class);
        verify(model, times(calls)).chat(captured.capture());
        return captured.getAllValues();
    }

    private static ChatResponse response(String text, String thinking, FinishReason finishReason) {
        return ChatResponse.builder().aiMessage(AiMessage.builder().text(text).thinking(thinking).build())
                .finishReason(finishReason).tokenUsage(new TokenUsage(100, 512)).build();
    }

    private static String validVerdict() {
        return "{\"schemaVersion\":1,\"criterionId\":\"" + AcceptanceFeedback.criterionId(CRITERION)
                + "\",\"verdict\":\"PASS\",\"kind\":\"NONE\",\"reason\":\"证据符合条件\","
                + "\"missingEvidence\":[],\"nextAction\":\"NONE\"}";
    }

    private static TaskTodoStore.TodoItem item() {
        return new TaskTodoStore.TodoItem(1, "核验结果", TaskTodoStore.Status.in_progress,
                "", "llm_judge:" + CRITERION, EVIDENCE, "", List.of(), 0, 0);
    }
}
