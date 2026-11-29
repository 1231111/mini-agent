package com.miniagent.common.llm;

import dev.langchain4j.model.chat.*;
import dev.langchain4j.model.chat.request.*;
import dev.langchain4j.model.chat.response.*;
import dev.langchain4j.model.ModelProvider;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Wrap at model construction, so planning, judges, compression and memory calls share the same boundary. */
public final class BudgetedModels {
    private BudgetedModels() {}

    public static ChatModel chat(ChatModel delegate,ModelTokenBudget budget) {
        if(delegate==null || budget==null) return delegate;
        return new ChatModel() {
            @Override public ChatRequestParameters defaultRequestParameters(){return delegate.defaultRequestParameters();}
            @Override public ModelProvider provider(){return delegate.provider();}
            @Override public Set<Capability> supportedCapabilities(){return delegate.supportedCapabilities();}
            @Override public ChatResponse doChat(ChatRequest request) {
                var permit=budget.reserve(request);
                ChatResponse response;
                try {
                    response=delegate.chat(permit.request());
                } catch(RuntimeException|Error failure){permit.fail(failure);throw failure;}
                // An accounting failure after a provider response is not a failed provider request.
                permit.complete(response);
                return response;
            }
        };
    }

    public static StreamingChatModel streaming(StreamingChatModel delegate,ModelTokenBudget budget) {
        if(delegate==null || budget==null) return delegate;
        return new StreamingChatModel() {
            @Override public ChatRequestParameters defaultRequestParameters(){return delegate.defaultRequestParameters();}
            @Override public ModelProvider provider(){return delegate.provider();}
            @Override public Set<Capability> supportedCapabilities(){return delegate.supportedCapabilities();}
            @Override public void doChat(ChatRequest request,StreamingChatResponseHandler target) {
                var permit=budget.reserve(request);
                AtomicBoolean ended=new AtomicBoolean();
                try {
                    delegate.chat(permit.request(),new StreamingChatResponseHandler(){
                        private boolean consumerFailed;
                        private void partial(Runnable callback){
                            if(ended.get()||consumerFailed)return;
                            try{callback.run();}catch(RuntimeException failure){
                                // Keep receiving the provider's final usage even if the SSE client disconnected.
                                consumerFailed=true;notifyError(failure);
                            }
                        }
                        private void notifyError(Throwable failure){
                            try{target.onError(failure);}catch(RuntimeException ignored){/* consumer is already unavailable */}
                        }
                        @Override public void onPartialResponse(String value){partial(()->target.onPartialResponse(value));}
                        @Override public void onPartialResponse(PartialResponse value,PartialResponseContext context){partial(()->target.onPartialResponse(value,context));}
                        @Override public void onPartialThinking(PartialThinking value){partial(()->target.onPartialThinking(value));}
                        @Override public void onPartialThinking(PartialThinking value,PartialThinkingContext context){partial(()->target.onPartialThinking(value,context));}
                        @Override public void onPartialToolCall(PartialToolCall value){partial(()->target.onPartialToolCall(value));}
                        @Override public void onPartialToolCall(PartialToolCall value,PartialToolCallContext context){partial(()->target.onPartialToolCall(value,context));}
                        @Override public void onCompleteToolCall(CompleteToolCall value){partial(()->target.onCompleteToolCall(value));}
                        @Override public void onCompleteResponse(ChatResponse response){
                            if(!ended.compareAndSet(false,true))return;
                            try {permit.complete(response);}catch(RuntimeException failure){notifyError(failure);return;}
                            if(!consumerFailed)try{target.onCompleteResponse(response);}
                            catch(RuntimeException failure){notifyError(failure);}
                        }
                        @Override public void onError(Throwable failure){
                            if(!ended.compareAndSet(false,true))return;
                            try{permit.fail(failure);}finally{if(!consumerFailed)notifyError(failure);}
                        }
                    });
                }catch(RuntimeException|Error failure){if(ended.compareAndSet(false,true))permit.fail(failure);throw failure;}
            }
        };
    }
}
