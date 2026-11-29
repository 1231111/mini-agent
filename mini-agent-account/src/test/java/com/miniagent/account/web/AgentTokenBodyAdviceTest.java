package com.miniagent.account.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.account.service.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.Mockito.*;

class AgentTokenBodyAdviceTest {
    private MockMvc mvc;
    private MembershipService membership;
    private MembershipUsageEventService events;
    @BeforeEach void setUp(){
        membership=mock(MembershipService.class);events=mock(MembershipUsageEventService.class);
        var controller=new MembershipController();
        ReflectionTestUtils.setField(controller,"membership",membership);
        ReflectionTestUtils.setField(controller,"usageEvents",events);
        mvc=MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new AgentTokenBodyAdvice(new ObjectMapper()),new AccountExceptionHandler()).build();
    }
    @Test void foreignUserInOrderBodyIsDeniedBeforeBusinessMutation() throws Exception {
        mvc.perform(post("/api/membership/orders").requestAttr(InternalKeyFilter.ATTR_AGENT_USER_ID,7L)
                .contentType("application/json").content("{\"userId\":8,\"planCode\":\"pro\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(membership);
    }
    @Test void foreignUsageAndCancelBodyAreDenied() throws Exception {
        mvc.perform(post("/api/membership/usage").requestAttr(InternalKeyFilter.ATTR_AGENT_USER_ID,7L)
                .contentType("application/json").content("{\"userId\":8,\"inputTokens\":9}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/membership/orders/cancel").requestAttr(InternalKeyFilter.ATTR_AGENT_USER_ID,7L)
                .contentType("application/json").content("{\"userId\":8,\"orderNo\":\"other-order\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(membership,events);
    }
    @Test void matchingUsageOwnerIsAccepted() throws Exception {
        mvc.perform(post("/api/membership/usage").requestAttr(InternalKeyFilter.ATTR_AGENT_USER_ID,7L)
                .contentType("application/json").content("{\"userId\":7,\"inputTokens\":9,\"eventId\":\"event-a\"}"))
                .andExpect(status().isOk());
        verify(events).recordUsage(7L,9L,0L,0,"event-a");
    }
}
