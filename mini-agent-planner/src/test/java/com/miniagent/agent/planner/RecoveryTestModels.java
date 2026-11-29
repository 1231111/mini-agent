package com.miniagent.agent.planner;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.Map;
import java.util.List;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Scripted diagnosis fixture: tests must never confuse this with a live-model acceptance run. */
final class RecoveryTestModels {
    private RecoveryTestModels() { }
    static void replan(ChatModel model) {
        when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0);
            var payload = PlannerStateJson.MAPPER.readTree(((UserMessage) request.messages().get(1)).singleText());
            Map<String, Object> decision = PlannerStateJson.MAPPER.convertValue(payload.path("identity"), Map.class);
            decision.put("schemaVersion", 1);
            decision.put("action", "REPLAN");
            decision.put("rootCause", "Collect the missing observation before selecting a replacement strategy.");
            decision.put("nextSteps", List.of("Read the current state and compile a contract-preserving replacement."));
            decision.put("evidenceNeeded", List.of("Current paired tool receipts"));
            return ChatResponse.builder().aiMessage(AiMessage.from(PlannerStateJson.MAPPER.writeValueAsString(decision))).build();
        });
    }
}
