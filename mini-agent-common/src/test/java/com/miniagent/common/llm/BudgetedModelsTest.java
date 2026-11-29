package com.miniagent.common.llm;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class BudgetedModelsTest {
    private final ChatRequest request=ChatRequest.builder().messages(UserMessage.from("hello")).build();
    private final ChatResponse response=ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
    private final ModelTokenBudget budget=mock(ModelTokenBudget.class);
    private final ModelTokenBudget.Permit permit=mock(ModelTokenBudget.Permit.class);
    private void prepare(){when(budget.reserve(any())).thenReturn(permit);when(permit.request()).thenReturn(request);}
    @Test void synchronousAccountingFailureDoesNotBecomeProviderFailure(){
        prepare();ChatModel model=mock(ChatModel.class);when(model.chat(any(ChatRequest.class))).thenReturn(response);
        doThrow(new IllegalStateException("db write failed")).when(permit).complete(response);
        assertThatThrownBy(()->BudgetedModels.chat(model,budget).doChat(request)).hasMessage("db write failed");
        verify(permit).complete(response);verify(permit,never()).fail(any());
    }
    @Test void reservationRejectionNeverDispatchesToProvider(){
        ChatModel model=mock(ChatModel.class);when(budget.reserve(any())).thenThrow(new IllegalStateException("quota"));
        assertThatThrownBy(()->BudgetedModels.chat(model,budget).doChat(request)).hasMessage("quota");
        verify(model,never()).chat(any(ChatRequest.class));
    }
    @Test void duplicateAndLateCallbacksHaveOneTerminalAccountingOutcome(){
        prepare();var target=mock(StreamingChatResponseHandler.class);var callback=callback(target);
        callback.onCompleteResponse(response);callback.onCompleteResponse(response);callback.onError(new RuntimeException("late"));
        verify(permit,times(1)).complete(response);verify(permit,never()).fail(any());
        verify(target,times(1)).onCompleteResponse(response);verify(target,never()).onError(any());
    }
    @Test void disconnectedConsumerStillSettlesFinalProviderUsage(){
        prepare();var target=mock(StreamingChatResponseHandler.class);
        doThrow(new IllegalStateException("SSE disconnected")).when(target).onPartialResponse("one");
        var callback=callback(target);callback.onPartialResponse("one");callback.onPartialResponse("two");
        callback.onCompleteResponse(response);
        verify(target).onError(any());verify(target,never()).onPartialResponse("two");
        verify(target,never()).onCompleteResponse(any());verify(permit).complete(response);verify(permit,never()).fail(any());
    }
    @Test void consumerCompletionFailureDoesNotReleaseSettledProviderUsage(){
        prepare();var target=mock(StreamingChatResponseHandler.class);
        doThrow(new IllegalStateException("consumer")).when(target).onCompleteResponse(response);
        var callback=callback(target);callback.onCompleteResponse(response);
        verify(permit).complete(response);verify(permit,never()).fail(any());verify(target).onError(any());
    }
    @Test void duplicateProviderErrorsAndThrowingErrorConsumerOnlyFailOnce(){
        prepare();var target=mock(StreamingChatResponseHandler.class);doThrow(new RuntimeException("sink")).when(target).onError(any());
        var callback=callback(target);var failure=new RuntimeException("provider");
        assertThatCode(()->{callback.onError(failure);callback.onError(failure);callback.onCompleteResponse(response);}).doesNotThrowAnyException();
        verify(permit).fail(failure);verify(permit,never()).complete(any());verify(target).onError(failure);
    }
    private StreamingChatResponseHandler callback(StreamingChatResponseHandler target){
        var reference=new AtomicReference<StreamingChatResponseHandler>();var model=mock(StreamingChatModel.class);
        doAnswer(call->{reference.set(call.getArgument(1));return null;}).when(model).chat(any(ChatRequest.class),any());
        BudgetedModels.streaming(model,budget).doChat(request,target);return reference.get();
    }
}
