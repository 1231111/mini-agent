package com.miniagent.account.web;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.account.service.AgentTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class TokenBudgetCredentialTest {
    private InternalKeyFilter filter(){
        var filter=new InternalKeyFilter();ReflectionTestUtils.setField(filter,"configuredKey","internal");
        ReflectionTestUtils.setField(filter,"configuredAdminKey","admin");
        ReflectionTestUtils.setField(filter,"configuredBillingKey","billing");
        ReflectionTestUtils.setField(filter,"objectMapper",new ObjectMapper());
        ReflectionTestUtils.setField(filter,"agentTokens",mock(AgentTokenService.class));filter.init();return filter;
    }
    @Test void deviceAndOrdinaryInternalCredentialsCannotSettleOrAdministerBudget() throws Exception {
        for(String path:new String[]{"/api/membership/token-budget/settle","/api/membership/admin/token-budget/reconcile"}){
            var request=new MockHttpServletRequest("POST",path);request.addHeader("X-Account-Internal-Key","internal");
            request.addHeader("X-Agent-Token","device");var response=new MockHttpServletResponse();
            AtomicBoolean accepted=new AtomicBoolean();filter().doFilter(request,response,(req,res)->accepted.set(true));
            assertThat(response.getStatus()).isEqualTo(403);assertThat(accepted).isFalse();
        }
    }
    @Test void trustedBillingCanWriteButCannotPerformAdministration() throws Exception {
        var filter=filter();var request=new MockHttpServletRequest("POST","/api/membership/token-budget/settle");
        request.addHeader("X-Account-Billing-Key","billing");AtomicBoolean accepted=new AtomicBoolean();
        filter.doFilter(request,new MockHttpServletResponse(),(req,res)->accepted.set(true));
        assertThat(accepted).isTrue();
        var admin=new MockHttpServletRequest("POST","/api/membership/admin/token-budget/reconcile");
        admin.addHeader("X-Account-Billing-Key","billing");var denied=new MockHttpServletResponse();
        filter.doFilter(admin,denied,(req,res)->{throw new AssertionError("billing key must not administer");});
        assertThat(denied.getStatus()).isEqualTo(403);
    }
    @Test void independentAdminKeyAllowsQueryAndAudit() throws Exception {
        var request=new MockHttpServletRequest("GET","/api/membership/admin/token-budget/pending");
        request.addHeader("X-Account-Admin-Key","admin");AtomicBoolean accepted=new AtomicBoolean();
        filter().doFilter(request,new MockHttpServletResponse(),(req,res)->accepted.set(true));assertThat(accepted).isTrue();
    }
}
