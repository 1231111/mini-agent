package com.miniagent.common.llm;

import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

/** A provider attempt may start only after a durable reservation has been acknowledged. */
public interface ModelTokenBudget {
    Permit reserve(ChatRequest request);
    interface Permit {
        ChatRequest request();
        void complete(ChatResponse response);
        void fail(Throwable failure);
    }
}
