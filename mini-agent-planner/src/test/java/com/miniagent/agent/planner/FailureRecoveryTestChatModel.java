package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Identity-bound structured replies for planner orchestration tests. */
final class FailureRecoveryTestChatModel {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RESUME_ROUTE = """
            {"route":"dag","reason":"继续同一未完成任务","taskBoundary":"SAME",
             "dagAction":"RESUME_EXISTING","artifactDelivery":{"requested":false,"evidence":""}}
            """;

    private FailureRecoveryTestChatModel() { }

    static ChatModel replanning() {
        return responding(FailureRecoveryPlanner.Action.REPLAN);
    }

    static ChatModel waitingForUser() {
        return responding(FailureRecoveryPlanner.Action.WAIT_FOR_USER);
    }

    private static ChatModel responding(FailureRecoveryPlanner.Action action) {
        ChatModel chat = mock(ChatModel.class);
        when(chat.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            String input = request.messages().stream()
                    .filter(UserMessage.class::isInstance)
                    .map(UserMessage.class::cast)
                    .map(UserMessage::singleText)
                    .filter(java.util.Objects::nonNull)
                    .reduce((first, second) -> second)
                    .orElse("");
            return response(isRecoveryRequest(input)
                    ? recoveryDecision(input, action) : RESUME_ROUTE);
        });
        return chat;
    }

    private static boolean isRecoveryRequest(String input) {
        try {
            JsonNode root = JSON.readTree(input);
            JsonNode identity = root == null ? null : root.get("identity");
            return root != null && "UNTRUSTED_RECOVERY_DATA".equals(root.path("kind").asText())
                    && identity != null && identity.isObject()
                    && identity.path("sessionId").isTextual()
                    && identity.path("executionId").isTextual()
                    && identity.path("nodeId").isTextual()
                    && identity.path("planVersion").canConvertToLong();
        } catch (Exception notRecoveryPayload) {
            return false;
        }
    }

    private static String recoveryDecision(String input, FailureRecoveryPlanner.Action action) {
        try {
            JsonNode identity = JSON.readTree(input).path("identity");
            String sessionId = identity.path("sessionId").asText();
            String executionId = identity.path("executionId").asText();
            long planVersion = identity.path("planVersion").asLong(-1);
            String nodeId = identity.path("nodeId").asText();
            if (sessionId.isBlank() || executionId.isBlank() || planVersion < 0 || nodeId.isBlank())
                throw new IllegalArgumentException("recovery request identity is incomplete");
            return JSON.writeValueAsString(Map.of(
                    "schemaVersion", 1,
                    "sessionId", sessionId,
                    "executionId", executionId,
                    "planVersion", planVersion,
                    "nodeId", nodeId,
                    "action", action.name(),
                    "rootCause", "测试模型依据当前失败回执提出受限恢复决策",
                    "nextSteps", action == FailureRecoveryPlanner.Action.REPLAN
                            ? List.of("保留成功节点，按原验收契约重新规划失败节点") : List.of(),
                    "evidenceNeeded", List.of()));
        } catch (Exception invalidRequest) {
            throw new IllegalStateException("Recovery test received an invalid structured request", invalidRequest);
        }
    }

    private static ChatResponse response(String text) {
        ChatResponse response = mock(ChatResponse.class);
        when(response.aiMessage()).thenReturn(AiMessage.from(text));
        return response;
    }
}
