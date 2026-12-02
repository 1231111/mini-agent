package com.miniagent.config.cloud;

import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.llm.ModelTokenBudget;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.DependsOn;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Durable intent precedes provider dispatch; an uncertain provider charge keeps its reservation. */
@Component
@DependsOnDatabaseInitialization
@DependsOn("postJpaSchemaMigrationBarrier")
public class CloudModelTokenBudget implements ModelTokenBudget {
    private final CloudMembershipClient account;
    private final CloudAccountIdentity identities;
    private final JdbcTemplate jdbc;
    private final int defaultOutput;
    private final TransactionTemplate durable;
    private final ModelBillingPolicy billingPolicy;
    public CloudModelTokenBudget(CloudMembershipClient account,CloudAccountIdentity identities,JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            @Value("${agent.quota.max-output-tokens-per-call:4096}") int defaultOutput) {
        this(account,identities,jdbc,transactions,defaultOutput,ModelBillingPolicy.accountDefault());
    }
    @Autowired
    public CloudModelTokenBudget(CloudMembershipClient account,CloudAccountIdentity identities,JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            @Value("${agent.quota.max-output-tokens-per-call:4096}") int defaultOutput,
            ModelBillingPolicy billingPolicy) {
        this.account=account;this.identities=identities;this.jdbc=jdbc;this.defaultOutput=Math.max(1,defaultOutput);
        this.billingPolicy=billingPolicy;
        this.durable=new TransactionTemplate(transactions);
        this.durable.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override public Permit reserve(ChatRequest original) {
        if(!billingPolicy.accountMetered() || !account.configured()) return new Permit(){
            public ChatRequest request(){return original;}
            public void complete(ChatResponse ignored){}
            public void fail(Throwable ignored){}
        };
        Long localUserId=OwnerContext.currentUserId();
        var identity=identities.resolve(localUserId);
        String requestId=UUID.randomUUID().toString();
        int output=original.maxOutputTokens()==null?defaultOutput:Math.max(1,Math.min(original.maxOutputTokens(),defaultOutput));
        ChatRequest request=original.toBuilder().parameters(original.parameters().overrideWith(
                dev.langchain4j.model.chat.request.ChatRequestParameters.builder().maxOutputTokens(output).build())).build();
        long input=estimateInput(request);
        long tokens=Math.addExact(input,output);
        durable.executeWithoutResult(tx->jdbc.update("INSERT INTO agent_model_budget_operations(request_id,local_user_id,account_user_id,"
                +"reserved_tokens,actual_tokens,state,updated_at_ms) VALUES(?,?,?,?,0,'RESERVING',?)",
                requestId,localUserId,identity.accountUserId(),tokens,System.currentTimeMillis()));
        try {
            var receipt=account.reserveBudget(localUserId,requestId,tokens);
            if(receipt==null || !requestId.equals(receipt.requestId()) || !"RESERVED".equals(receipt.status())
                    || receipt.reservedTokens()!=tokens)
                throw new IllegalStateException("Token 预占未得到确认");
            if(!state(requestId,"RESERVING","RESERVED",0))
                throw new IllegalStateException("Token 预占已被恢复任务取消，未发起模型调用");
        } catch(RuntimeException reserveFailure) {
            state(requestId,"RESERVING","RELEASE_PENDING",0);
            tryRelease(identity.accountUserId(),requestId,false);
            throw reserveFailure;
        }
        AtomicBoolean finished=new AtomicBoolean();
        return new Permit(){
            public ChatRequest request(){return request;}
            public void complete(ChatResponse response){
                if(!finished.compareAndSet(false,true))return;
                var usage=response==null?null:response.tokenUsage();
                // A provider which omitted usage cannot be safely refunded; reserve remains visible for reconciliation.
                if(usage==null || usage.totalTokenCount()==null){
                    completionState(requestId,"UNCERTAIN_PENDING",0);tryRelease(identity.accountUserId(),requestId,true);return;
                }
                long actual=Math.max(0,usage.totalTokenCount());
                completionState(requestId,"SETTLE_PENDING",actual);
                trySettle(identity.accountUserId(),requestId,actual);
            }
            public void fail(Throwable failure){
                if(!finished.compareAndSet(false,true))return;
                // Validation/auth/rate-limit rejections did not dispatch a billable generation.
                boolean knownRejected=knownRejected(failure);
                completionState(requestId,knownRejected?"RELEASE_PENDING":"UNCERTAIN_PENDING",0);
                tryRelease(identity.accountUserId(),requestId,!knownRejected);
            }
        };
    }

    private static long estimateInput(ChatRequest request) {
        long bytes=request.toString().getBytes(StandardCharsets.UTF_8).length;
        // Text bytes dominate supported tokenizers; include protocol/tool framing and a conservative media allowance.
        String rendered=request.messages().toString();
        long media=rendered.contains("ImageContent")||rendered.contains("AudioContent")||rendered.contains("VideoContent")?262144:0;
        return Math.addExact(Math.addExact(bytes,1024L+request.messages().size()*32L),media);
    }
    private static boolean knownRejected(Throwable failure) {
        for(Throwable cause=failure;cause!=null;cause=cause.getCause()) {
            String name=cause.getClass().getSimpleName();
            if(name.contains("Authentication")||name.contains("RateLimit")||name.contains("InvalidRequest")
                    || name.contains("UnresolvedAddress"))return true;
        }
        return false;
    }
    private boolean state(String id,String expected,String next,long actual) {
        return Boolean.TRUE.equals(durable.execute(tx->jdbc.update(
                "UPDATE agent_model_budget_operations SET state=?,actual_tokens=?,updated_at_ms=? WHERE request_id=? AND state=?",
                next,actual,System.currentTimeMillis(),id,expected)==1));
    }
    private void completionState(String id,String next,long actual) {
        durable.executeWithoutResult(tx->{
            if(jdbc.update("UPDATE agent_model_budget_operations SET state=?,actual_tokens=?,updated_at_ms=?"
                    +" WHERE request_id=? AND state IN ('RESERVED','UNCERTAIN_PENDING','UNCERTAIN')",
                    next,actual,System.currentTimeMillis(),id)!=1)
                throw new IllegalStateException("计费终态写入冲突，需要管理员核对 requestId="+id);
        });
    }
    private void trySettle(Long accountUserId,String id,long actual) {
        try {
            var receipt=account.settleBudgetForAccount(accountUserId,id,actual);
            if(receipt!=null && id.equals(receipt.requestId()) && "SETTLED".equals(receipt.status())
                    && receipt.actualTokens()==actual)state(id,"SETTLE_PENDING","DONE",actual);
        }
        catch(RuntimeException retryLater){/* durable SETTLE_PENDING retains the charge and retries below */}
    }
    private void tryRelease(Long accountUserId,String id,boolean uncertain) {
        try {
            var receipt=account.releaseBudgetForAccount(accountUserId,id,uncertain);
            if(receipt==null||!id.equals(receipt.requestId()))return;
            String next=switch(receipt.status()) {case "UNCERTAIN"->"UNCERTAIN";
                case "SETTLED","RELEASED"->"DONE";default->null;};
            if(next!=null)state(id,uncertain?"UNCERTAIN_PENDING":"RELEASE_PENDING",next,receipt.actualTokens());
        }
        catch(RuntimeException retryLater){/* durable intent survives process restart */}
    }
    @Scheduled(fixedDelayString="${agent.quota.reconcile-interval-ms:5000}")
    public void reconcile() {
        // Previously persisted account operations keep their owner and must settle
        // even if later model calls have switched to BYOK.
        if(!account.configured())return;
        long now=System.currentTimeMillis();
        // No generation starts before RESERVING becomes RESERVED. Abandoned reserving RPCs are cancellable.
        durable.executeWithoutResult(tx->jdbc.update("UPDATE agent_model_budget_operations SET state='RELEASE_PENDING',updated_at_ms=?"
                +" WHERE state='RESERVING' AND updated_at_ms<?",now,now-60000));
        // Process death can hide the provider outcome. Never automatically refund a dispatched attempt.
        durable.executeWithoutResult(tx->jdbc.update("UPDATE agent_model_budget_operations SET state='UNCERTAIN_PENDING',updated_at_ms=?"
                +" WHERE state='RESERVED' AND updated_at_ms<?",now,now-3600000));
        var pending=jdbc.query("SELECT request_id,account_user_id,actual_tokens,state FROM agent_model_budget_operations"
                +" WHERE state IN ('SETTLE_PENDING','RELEASE_PENDING','UNCERTAIN_PENDING') ORDER BY updated_at_ms LIMIT 100",
                (rs,index)->new Pending(rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getString(4)));
        for(var row:pending) {
            if("SETTLE_PENDING".equals(row.state()))trySettle(row.accountUserId(),row.id(),row.actual());
            else tryRelease(row.accountUserId(),row.id(),"UNCERTAIN_PENDING".equals(row.state()));
        }
    }
    private record Pending(String id,long accountUserId,long actual,String state){}
}
