package com.miniagent.web;
import com.miniagent.config.cloud.CloudMembershipClient;
import com.miniagent.config.security.CurrentUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class UserTokenQuotaControllerTest {
    private UserTokenQuotaController controller(CloudMembershipClient client) {
        var controller=new UserTokenQuotaController();var current=mock(CurrentUser.class);when(current.userId()).thenReturn(42L);
        var provider=mock(ObjectProvider.class);when(provider.getIfAvailable()).thenReturn(client);
        ReflectionTestUtils.setField(controller,"currentUser",current);ReflectionTestUtils.setField(controller,"clients",provider);
        return controller;
    }
    @Test void unreachableAccountIsExplicitlyUnavailableRatherThanUnlimited(){
        var client=mock(CloudMembershipClient.class);when(client.configured()).thenReturn(true);
        when(client.entitlementForLocalUser(42L)).thenThrow(new IllegalStateException("offline"));
        var data=controller(client).tokenQuota().getData();
        assertThat(data).containsEntry("source","unreachable").containsEntry("available",false).containsEntry("availableTokens",0L);
    }
    @Test void quotaUsesFieldsConsumedByMembershipAndChatAndIncludesInflightHold(){
        var client=mock(CloudMembershipClient.class);when(client.configured()).thenReturn(true);
        when(client.entitlementForLocalUser(42L)).thenReturn(new CloudMembershipClient.EntitlementView(true,"free",1000,200,500,"2026-11-29",""));
        assertThat(controller(client).tokenQuota().getData()).containsEntry("usedTokens",200L)
                .containsEntry("dailyLimitTokens",1000L).containsEntry("availableTokens",500L).containsEntry("reservedTokens",300L);
    }

    @Test void byokShowsProviderBillingInsteadOfAPlatformQuota(){
        var controller=controller(mock(CloudMembershipClient.class));
        ReflectionTestUtils.setField(controller,"billingPolicy",new com.miniagent.config.cloud.ModelBillingPolicy("byok"));
        assertThat(controller.tokenQuota().getData()).containsEntry("source","byok")
                .containsEntry("available",true).containsEntry("availableTokens",null)
                .containsEntry("dailyLimitTokens",null).containsKey("message");
    }
}
