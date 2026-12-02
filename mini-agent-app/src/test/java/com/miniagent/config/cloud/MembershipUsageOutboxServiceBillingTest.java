package com.miniagent.config.cloud;

import com.miniagent.agent.core.TokenUsageTracker;
import com.miniagent.config.entity.MembershipUsageOutbox;
import com.miniagent.config.repository.MembershipUsageOutboxRepository;
import com.miniagent.config.repository.UserRepository;
import com.miniagent.config.service.DatabaseConversationStore;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MembershipUsageOutboxServiceBillingTest {
    @Test
    void byokKeepsLocalUsageButDoesNotCreateCloudUsageEvents() {
        var outbox=mock(MembershipUsageOutboxRepository.class);
        var conversations=mock(DatabaseConversationStore.class);
        var users=mock(UserRepository.class);
        var membership=mock(CloudMembershipClient.class);
        var transactions=mock(PlatformTransactionManager.class);
        when(membership.available()).thenReturn(true);
        var service=new MembershipUsageOutboxService(outbox,conversations,users,membership,transactions,
                new ModelBillingPolicy("byok"));
        String session="byok-usage-"+UUID.randomUUID();
        TokenUsageTracker.setEventListener(service::enqueue);
        try {
            TokenUsageTracker.add(session,"byok-event",42L,19,7,0);
            assertThat(TokenUsageTracker.get(session).totalTokens()).isEqualTo(26);
            assertThat(TokenUsageTracker.get(session).llmCalls).isEqualTo(1);
            verifyNoInteractions(outbox,conversations,users,membership,transactions);
        } finally {
            TokenUsageTracker.setEventListener(null);
            TokenUsageTracker.clear(session);
        }
    }

    @Test
    void byokStillDrainsPreviouslyPersistedAccountEvents() {
        var outbox=mock(MembershipUsageOutboxRepository.class);
        var conversations=mock(DatabaseConversationStore.class);
        var users=mock(UserRepository.class);
        var membership=mock(CloudMembershipClient.class);
        var transactions=mock(PlatformTransactionManager.class);
        when(membership.available()).thenReturn(true);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var row=new MembershipUsageOutbox();
        ReflectionTestUtils.setField(row,"id",17L);
        row.setEventId("persisted-account-event");row.setCloudUserId(9001L);
        row.setInputTokens(19);row.setOutputTokens(7);row.setBudgeted(true);
        row.setStatus(MembershipUsageOutbox.Status.PENDING);
        when(outbox.findTop100ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                eq(MembershipUsageOutbox.Status.PENDING),any(LocalDateTime.class))).thenReturn(List.of(row));
        when(outbox.claim(eq(17L),eq(MembershipUsageOutbox.Status.PENDING),eq(MembershipUsageOutbox.Status.PROCESSING),
                any(LocalDateTime.class),any(LocalDateTime.class),anyString())).thenReturn(1);
        when(outbox.findById(17L)).thenReturn(Optional.of(row));
        var service=new MembershipUsageOutboxService(outbox,conversations,users,membership,transactions,
                new ModelBillingPolicy("byok"));
        service.drain();
        verify(membership).reportUsage("persisted-account-event",9001L,19L,7L,1,true);
        verify(outbox).complete(eq(17L),eq(MembershipUsageOutbox.Status.PROCESSING),eq(MembershipUsageOutbox.Status.DONE),anyString());
        verifyNoInteractions(conversations,users);
    }
}
