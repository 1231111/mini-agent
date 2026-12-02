package com.miniagent.config.cloud;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.migration.V47__DurableModelBudgetOperations;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
class CloudModelTokenBudgetTest {
    CloudMembershipClient account;CloudAccountIdentity identities;JdbcTemplate jdbc;
    CloudModelTokenBudget budget;DataSourceTransactionManager transactions;
    ChatRequest request=ChatRequest.builder().messages(UserMessage.from("hello")).maxOutputTokens(9000).build();
    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:budget-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(source);transactions=new DataSourceTransactionManager(source);
        try(var connection=source.getConnection()){
            Context context=mock(Context.class);when(context.getConnection()).thenReturn(connection);
            new V47__DurableModelBudgetOperations().migrate(context);
        }
        account=mock(CloudMembershipClient.class);identities=mock(CloudAccountIdentity.class);
        when(account.configured()).thenReturn(true);
        when(identities.resolve(42L)).thenReturn(new CloudAccountIdentity.Identity(42,9001,"device"));
        when(account.reserveBudget(eq(42L),anyString(),anyLong())).thenAnswer(call->new CloudMembershipClient.BudgetReceipt(
                call.getArgument(1),"RESERVED",call.getArgument(2),0));
        when(account.settleBudgetForAccount(eq(9001L),anyString(),anyLong())).thenAnswer(call->new CloudMembershipClient.BudgetReceipt(
                call.getArgument(1),"SETTLED",10000,call.getArgument(2)));
        when(account.releaseBudgetForAccount(eq(9001L),anyString(),anyBoolean())).thenAnswer(call->new CloudMembershipClient.BudgetReceipt(
                call.getArgument(1),Boolean.TRUE.equals(call.getArgument(2))?"UNCERTAIN":"RELEASED",10000,0));
        budget=new CloudModelTokenBudget(account,identities,jdbc,transactions,4096);OwnerContext.setCurrentUser(42L);
    }
    @AfterEach void clear(){OwnerContext.clearCurrentUser();}
    private ChatResponse response(){return ChatResponse.builder().aiMessage(AiMessage.from("ok")).tokenUsage(new TokenUsage(10,5)).build();}
    private String state(){return jdbc.queryForObject("SELECT state FROM agent_model_budget_operations",String.class);}
    private String id(){return jdbc.queryForObject("SELECT request_id FROM agent_model_budget_operations",String.class);}
    @Test void reservationCapsOutputAndExactUsageSettlesOnlyOnce(){
        var permit=budget.reserve(request);assertThat(permit.request().maxOutputTokens()).isEqualTo(4096);
        assertThat(state()).isEqualTo("RESERVED");permit.complete(response());permit.complete(response());permit.fail(new RuntimeException());
        assertThat(state()).isEqualTo("DONE");verify(account).settleBudgetForAccount(9001L,id(),15L);
        assertThat(jdbc.queryForObject("SELECT actual_tokens FROM agent_model_budget_operations",Long.class)).isEqualTo(15);
    }
    @Test void byokWithConfiguredAccountPreservesRequestWithoutReservationOrDurableOperation(){
        var byok=new CloudModelTokenBudget(account,identities,jdbc,transactions,4096,new ModelBillingPolicy("byok"));
        var permit=byok.reserve(request);
        assertThat(permit.request()).isSameAs(request);
        assertThat(permit.request().maxOutputTokens()).isEqualTo(9000);
        permit.complete(response());permit.fail(new RuntimeException("provider failure"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_model_budget_operations",Long.class)).isZero();
        verifyNoInteractions(account,identities);
    }
    @Test void switchingToByokStillReconcilesAnExistingAccountSettlement(){
        doThrow(new IllegalStateException("offline")).when(account).settleBudgetForAccount(anyLong(),anyString(),anyLong());
        budget.reserve(request).complete(response());
        assertThat(state()).isEqualTo("SETTLE_PENDING");
        doReturn(new CloudMembershipClient.BudgetReceipt(id(),"SETTLED",10000,15))
                .when(account).settleBudgetForAccount(eq(9001L),eq(id()),eq(15L));
        clearInvocations(account,identities);
        new CloudModelTokenBudget(account,identities,jdbc,transactions,4096,new ModelBillingPolicy("byok")).reconcile();
        assertThat(state()).isEqualTo("DONE");
        verify(account).settleBudgetForAccount(9001L,id(),15L);
        verifyNoInteractions(identities);
    }
    @Test void settlementIntentSurvivesOuterRollbackAndRetriesAfterRestart(){
        doThrow(new IllegalStateException("offline")).when(account).settleBudgetForAccount(anyLong(),anyString(),anyLong());
        new TransactionTemplate(transactions).executeWithoutResult(tx->{var permit=budget.reserve(request);permit.complete(response());tx.setRollbackOnly();});
        assertThat(state()).isEqualTo("SETTLE_PENDING");
        reset(account);when(account.configured()).thenReturn(true);
        when(account.settleBudgetForAccount(eq(9001L),eq(id()),eq(15L)))
                .thenReturn(new CloudMembershipClient.BudgetReceipt(id(),"SETTLED",10000,15));
        // Identity can be deleted or rebound; recovery uses the immutable account owner on the intent.
        reset(identities);new CloudModelTokenBudget(account,identities,jdbc,transactions,4096).reconcile();
        assertThat(state()).isEqualTo("DONE");verifyNoInteractions(identities);
    }
    @Test void missingUsageKeepsHoldAndKnownRejectionReleases(){
        var permit=budget.reserve(request);permit.complete(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
        assertThat(state()).isEqualTo("UNCERTAIN");verify(account).releaseBudgetForAccount(9001L,id(),true);
    }
    @Test void reserveFailureNeverStartsAndPersistsCancellationTombstoneIntent(){
        when(account.reserveBudget(anyLong(),anyString(),anyLong())).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(()->budget.reserve(request)).hasMessage("offline");assertThat(state()).isEqualTo("DONE");
        verify(account).releaseBudgetForAccount(9001L,id(),false);
    }
    @Test void staleReservingIsCancelledAndLateReserveAckCannotDispatch(){
        when(account.reserveBudget(anyLong(),anyString(),anyLong())).thenAnswer(call->{
            jdbc.update("UPDATE agent_model_budget_operations SET updated_at_ms=0");budget.reconcile();
            return new CloudMembershipClient.BudgetReceipt(call.getArgument(1),"RESERVED",call.getArgument(2),0);
        });
        assertThatThrownBy(()->budget.reserve(request)).hasMessageContaining("取消");assertThat(state()).isEqualTo("DONE");
    }
    @Test void lateCompletionWinsOverStaleUncertainRecoverySnapshot(){
        var permit=budget.reserve(request);jdbc.update("UPDATE agent_model_budget_operations SET updated_at_ms=0");
        when(account.releaseBudgetForAccount(eq(9001L),anyString(),eq(true))).thenAnswer(call->{
            permit.complete(response());return new CloudMembershipClient.BudgetReceipt(call.getArgument(1),"UNCERTAIN",10000,0);
        });
        budget.reconcile();assertThat(state()).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT actual_tokens FROM agent_model_budget_operations",Long.class)).isEqualTo(15);
    }
}
