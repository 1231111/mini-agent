package com.miniagent.config;

import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.llm.ModelTokenBudget;
import com.miniagent.common.model.EffectiveModelContext;
import com.miniagent.config.cloud.ModelBillingPolicy;
import com.miniagent.config.model.ModelClientFactory;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ByokPrimaryModelRoutingTest {
    private final OpenAiModelProperties global = mock(OpenAiModelProperties.class);
    private final ModelTokenBudget budget = mock(ModelTokenBudget.class);
    private final ModelClientFactory factory = mock(ModelClientFactory.class);
    private final ChatRequest request = ChatRequest.builder().messages(UserMessage.from("fixture")).build();

    @SuppressWarnings("unchecked")
    private <T> T configure(T config) {
        ObjectProvider<ModelClientFactory> clients = mock(ObjectProvider.class);
        when(clients.getObject()).thenReturn(factory);
        ReflectionTestUtils.setField(config, "props", global);
        ReflectionTestUtils.setField(config, "tokenBudget", budget);
        ReflectionTestUtils.setField(config, "billingPolicy", new ModelBillingPolicy("byok"));
        ReflectionTestUtils.setField(config, "modelClients", clients);
        return config;
    }

    @AfterEach
    void clearContext() {
        OwnerContext.clearCurrentUser();
        EffectiveModelContext.clear();
    }

    @Test
    void primaryChatResolvesEachCurrentOwnerWithoutConstructingAGlobalProvider() {
        ChatModel first = mock(ChatModel.class), second = mock(ChatModel.class);
        ChatResponse firstResponse = ChatResponse.builder().aiMessage(AiMessage.from("first")).build();
        ChatResponse secondResponse = ChatResponse.builder().aiMessage(AiMessage.from("second")).build();
        when(factory.resolve(42L)).thenReturn(new ModelClientFactory.ResolvedModels(first, null, null));
        when(factory.resolve(84L)).thenReturn(new ModelClientFactory.ResolvedModels(second, null, null));
        when(first.chat(request)).thenReturn(firstResponse);
        when(second.chat(request)).thenReturn(secondResponse);
        ChatModel primary = configure(new ChatModelConfig()).chatModel();
        verifyNoInteractions(factory, global, budget);
        // Some auxiliary callers bind the global bean itself; dispatch must not recurse through it.
        EffectiveModelContext.set(primary, null);
        OwnerContext.setCurrentUser(42L);
        assertThat(primary.doChat(request)).isSameAs(firstResponse);
        OwnerContext.setCurrentUser(84L);
        assertThat(primary.doChat(request)).isSameAs(secondResponse);
        verify(factory).resolve(42L);
        verify(factory).resolve(84L);
        verifyNoInteractions(global, budget);
    }

    @Test
    void primaryStreamingResolvesCurrentOwnerAndForwardsTheOriginalHandler() {
        StreamingChatModel delegate = mock(StreamingChatModel.class);
        StreamingChatResponseHandler handler = mock(StreamingChatResponseHandler.class);
        when(factory.resolve(42L)).thenReturn(new ModelClientFactory.ResolvedModels(null, delegate, null));
        StreamingChatModel primary = configure(new StreamingChatModelConfig()).streamingChatModel();
        verifyNoInteractions(factory, global, budget);
        EffectiveModelContext.set(null, primary);
        OwnerContext.setCurrentUser(42L);
        primary.doChat(request, handler);
        verify(factory).resolve(42L);
        verify(delegate).chat(request, handler);
        verifyNoInteractions(global, budget);
    }

    @Test
    void missingOwnerFailsBeforeUserResolutionAndNeverFallsBackToGlobalSettings() {
        ChatModel chat = configure(new ChatModelConfig()).chatModel();
        StreamingChatModel streaming = configure(new StreamingChatModelConfig()).streamingChatModel();
        EffectiveModelContext.set(chat, streaming);
        assertThatThrownBy(() -> chat.doChat(request)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少当前用户身份");
        assertThatThrownBy(() -> streaming.doChat(request, mock(StreamingChatResponseHandler.class)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少当前用户身份");
        verifyNoInteractions(factory, global, budget);
    }
}
