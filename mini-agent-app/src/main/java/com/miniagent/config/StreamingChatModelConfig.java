package com.miniagent.config;

import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class StreamingChatModelConfig {

    @Autowired
    private OpenAiModelProperties props;
    @Autowired(required = false)
    private com.miniagent.common.llm.ModelTokenBudget tokenBudget;

    @Bean
    @Primary
    public StreamingChatModel streamingChatModel() {
        return com.miniagent.common.llm.BudgetedModels.streaming(OpenAiStreamingChatModel.builder()
                .httpClientBuilder(props.buildHttpClient(props.getStreamingTimeout()))
                .apiKey(props.getStreamingApiKey())
                .baseUrl(props.getStreamingBaseUrl())
                .modelName(props.getStreamingModelName())
                .timeout(props.getStreamingTimeout())
                .returnThinking(true)
                .sendThinking(false)
                .build(), tokenBudget);
    }
}
