package com.miniagent.agent.planner;

import com.miniagent.agent.core.ModelCallControl;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.tool.PathGuard;
import com.miniagent.agent.tool.WorkspaceContext;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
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
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CodeDiffReviewOutputBudgetTest {
    private static final String PASS = "{\"decision\":\"PASS\",\"findings\":[]}";
    @TempDir Path directory;

    @AfterEach void clearWorkspace() { WorkspaceContext.clearAll(); }

    @Test void reasoningOnlyLengthRetriesTheCompleteDiffAndPreservesTimeoutUsageAndProviderParameters() throws Exception {
        Fixture fixture = fixture();
        ChatResponse first = response("", "synthetic reasoning", FinishReason.LENGTH);
        ChatResponse second = response(PASS, "", FinishReason.STOP);
        when(fixture.model.chat(any(ChatRequest.class))).thenReturn(first, second);

        CodeDiffReviewService.Review result = fixture.service.review(fixture.baseline, null);

        assertThat(result.passed()).isTrue();
        assertThat(fixture.service.isCurrent(fixture.baseline, result.diffHash())).isTrue();
        List<ChatRequest> requests = requests(fixture.model, 2);
        assertThat(requests.get(0).parameters().maxOutputTokens()).isEqualTo(512);
        assertThat(requests.get(1).parameters().maxOutputTokens()).isEqualTo(2048);
        assertThat(requests.get(1).messages()).isEqualTo(requests.get(0).messages());
        assertThat(((UserMessage) requests.get(1).messages().get(1)).singleText())
                .contains("before", "after", "UNTRUSTED_CODE_DIFF").doesNotContain("synthetic reasoning");
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.parameters().responseFormat()).isEqualTo(ResponseFormat.JSON);
            assertThat(((OpenAiChatRequestParameters) request.parameters()).customParameters())
                    .isEqualTo(Map.of("thinking", Map.of("type", "disabled")));
        });
        verify(fixture.control, times(2)).call(any(), eq(Duration.ofSeconds(7)));
        ArgumentCaptor<ChatResponse> usage = ArgumentCaptor.forClass(ChatResponse.class);
        verify(fixture.validator, times(2)).recordIndependentReviewUsage(usage.capture(), anyLong());
        assertThat(usage.getAllValues()).containsExactly(first, second);
    }

    @Test void consecutiveLengthCannotPassEvenWhenTheLastTextIsValidPassJson() throws Exception {
        Fixture fixture = fixture();
        when(fixture.model.chat(any(ChatRequest.class))).thenReturn(
                response("", "synthetic reasoning", FinishReason.LENGTH), response(PASS, "", FinishReason.LENGTH));

        CodeDiffReviewService.Review result = fixture.service.review(fixture.baseline, null);

        assertThat(result.passed()).isFalse();
        assertThat(result.failureKind()).isEqualTo(CodeDiffReviewService.ReviewFailureKind.INFRASTRUCTURE);
        assertThat(result.feedback()).contains("两次达到 token 上限");
        assertThat(requests(fixture.model, 2).get(1).parameters().maxOutputTokens()).isEqualTo(2048);
        verify(fixture.validator, times(2)).recordIndependentReviewUsage(any(ChatResponse.class), anyLong());
    }

    @Test void lengthRetryStopsBeforeAnotherCallWhenTheCompleteDiffAndOutputCannotFit() throws Exception {
        Fixture fixture = fixture();
        when(fixture.model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            long bytes = request.messages().stream().mapToLong(message -> {
                String text = message instanceof UserMessage user ? user.singleText() : ((SystemMessage) message).text();
                return text.getBytes(StandardCharsets.UTF_8).length;
            }).sum();
            ReflectionTestUtils.setField(fixture.validator, "judgeContextWindow", Math.toIntExact(bytes + 512 + 256));
            return response("", "synthetic reasoning", FinishReason.LENGTH);
        });

        CodeDiffReviewService.Review result = fixture.service.review(fixture.baseline, null);

        assertThat(result.passed()).isFalse();
        assertThat(result.failureKind()).isEqualTo(CodeDiffReviewService.ReviewFailureKind.INFRASTRUCTURE);
        assertThat(result.feedback()).contains("完整差异", "上下文预算");
        assertThat(((UserMessage) requests(fixture.model, 1).get(0).messages().get(1)).singleText())
                .contains("before", "after");
        verify(fixture.validator).recordIndependentReviewUsage(any(ChatResponse.class), anyLong());
    }

    @Test void ordinaryMalformedReplyKeepsTheOriginalSingleCallFailureBehavior() throws Exception {
        Fixture fixture = fixture();
        when(fixture.model.chat(any(ChatRequest.class))).thenReturn(response("{}", "", FinishReason.STOP));

        CodeDiffReviewService.Review result = fixture.service.review(fixture.baseline, null);

        assertThat(result.passed()).isFalse();
        assertThat(result.feedback()).contains("返回格式无效");
        assertThat(requests(fixture.model, 1).get(0).parameters().maxOutputTokens()).isEqualTo(512);
        verify(fixture.validator).recordIndependentReviewUsage(any(ChatResponse.class), anyLong());
    }

    @Test void lengthWithoutAContextBudgetCannotTriggerAnUnboundedSecondRequest() throws Exception {
        Fixture fixture = fixture();
        CodeDiffReviewService service = new CodeDiffReviewService(null, null);
        when(fixture.model.chat(any(ChatRequest.class))).thenReturn(response("", "reasoning", FinishReason.LENGTH));

        CodeDiffReviewService.Review result = service.review(fixture.baseline, fixture.model);

        assertThat(result.passed()).isFalse();
        assertThat(result.failureKind()).isEqualTo(CodeDiffReviewService.ReviewFailureKind.INFRASTRUCTURE);
        assertThat(result.feedback()).contains("缺少可核验的上下文预算");
        assertThat(requests(fixture.model, 1).get(0).parameters().maxOutputTokens()).isEqualTo(512);
    }

    private Fixture fixture() throws Exception {
        Path workspace = Files.createDirectory(directory.resolve("workspace")).toRealPath();
        PathGuard.allowRoots(workspace.toString());
        WorkspaceContext.setRootOverride(workspace);
        Files.writeString(workspace.resolve("index.html"), "<main>before</main>\n");
        ChatModel model = mock(ChatModel.class);
        LlmJudgeTodoValidator validator = spy(new LlmJudgeTodoValidator());
        ReflectionTestUtils.setField(validator, "dedicatedJudge", model);
        ReflectionTestUtils.setField(validator, "judgeBaseUrl", "https://api.deepseek.com/v1");
        ReflectionTestUtils.setField(validator, "judgeContextWindow", 32768);
        ReflectionTestUtils.setField(validator, "structuredJsonResponse", true);
        ModelCallControl control = spy(new ModelCallControl(null));
        CodeDiffReviewService service = new CodeDiffReviewService(control, validator);
        ReflectionTestUtils.setField(service, "codeReviewTimeoutSeconds", 7);
        CodeDiffReviewService.Baseline baseline = service.capture(workspace);
        Files.writeString(workspace.resolve("index.html"), "<main>after</main>\n");
        return new Fixture(service, baseline, model, validator, control);
    }

    private static List<ChatRequest> requests(ChatModel model, int calls) {
        ArgumentCaptor<ChatRequest> requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(model, times(calls)).chat(requests.capture());
        return requests.getAllValues();
    }

    private static ChatResponse response(String text, String thinking, FinishReason finishReason) {
        return ChatResponse.builder().aiMessage(AiMessage.builder().text(text).thinking(thinking).build())
                .finishReason(finishReason).tokenUsage(new TokenUsage(100, 512)).build();
    }

    private record Fixture(CodeDiffReviewService service, CodeDiffReviewService.Baseline baseline,
                           ChatModel model, LlmJudgeTodoValidator validator, ModelCallControl control) {}
}
