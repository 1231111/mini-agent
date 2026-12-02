package com.miniagent.config;

import com.miniagent.common.context.OwnerContext;
import com.miniagent.config.cloud.ModelBillingPolicy;
import com.miniagent.config.model.ModelClientFactory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.ObjectProvider;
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
    @Autowired
    private ModelBillingPolicy billingPolicy = ModelBillingPolicy.accountDefault();
    @Autowired
    private ObjectProvider<ModelClientFactory> modelClients;

    @Bean
    @Primary
    public StreamingChatModel streamingChatModel() {
        if (!billingPolicy.accountMetered()) {
            return new StreamingChatModel() {
                @Override
                public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                    Long userId = OwnerContext.currentUserId();
                    if (userId == null || userId <= 0)
                        throw new IllegalStateException("BYOK 模型调用缺少当前用户身份");
                    StreamingChatModel delegate = modelClients.getObject().resolve(userId).streaming();
                    if (delegate == null || delegate == this)
                        throw new IllegalStateException("BYOK 用户流式模型未正确解析");
                    delegate.chat(request, handler);
                }
            };
        }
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
