package com.miniagent.config;

import com.miniagent.common.context.OwnerContext;
import com.miniagent.config.cloud.ModelBillingPolicy;
import com.miniagent.config.model.ModelClientFactory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.beans.factory.ObjectProvider;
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
    @Autowired
    private ModelBillingPolicy billingPolicy = ModelBillingPolicy.accountDefault();
    @Autowired
    private ObjectProvider<ModelClientFactory> modelClients;

    @Bean
    @Primary
    public ChatModel chatModel() {
        if (!billingPolicy.accountMetered()) {
            return new ChatModel() {
                @Override
                public ChatResponse doChat(ChatRequest request) {
                    Long userId = OwnerContext.currentUserId();
                    if (userId == null || userId <= 0)
                        throw new IllegalStateException("BYOK 模型调用缺少当前用户身份");
                    ChatModel delegate = modelClients.getObject().resolve(userId).chat();
                    if (delegate == null || delegate == this)
                        throw new IllegalStateException("BYOK 用户模型未正确解析");
                    // Resolve the owner directly; EffectiveModelContext may hold this dispatcher.
                    return delegate.chat(request);
                }
            };
        }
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
