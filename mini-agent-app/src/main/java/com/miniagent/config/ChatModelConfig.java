package com.miniagent.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class ChatModelConfig {

    @Autowired
    private OpenAiModelProperties props;
    @Autowired(required = false)
    private com.miniagent.common.llm.ModelTokenBudget tokenBudget;

    @Bean
    @Primary
    public ChatModel chatModel() {
        return com.miniagent.common.llm.BudgetedModels.chat(OpenAiChatModel.builder()
                .httpClientBuilder(props.buildHttpClient(props.getChatTimeout()))
                .apiKey(props.getChatApiKey())
                .baseUrl(props.getChatBaseUrl())
                .modelName(props.getChatModelName())
                .timeout(props.getChatTimeout())
                .returnThinking(true)
                .sendThinking(false)
                .maxRetries(0)
                .build(), tokenBudget);
    }
}
