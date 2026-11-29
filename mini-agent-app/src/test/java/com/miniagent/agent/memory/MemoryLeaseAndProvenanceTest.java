package com.miniagent.agent.memory;

import com.miniagent.agent.memory.controller.MemoryController;
import com.miniagent.config.entity.UserRole;
import com.miniagent.config.security.AuthenticatedUser;
import com.miniagent.config.security.JwtSessionService;
import com.miniagent.memory.MemoryManager;
import com.miniagent.memory.model.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MemoryLeaseAndProvenanceTest {
    @Test void lostRedisOwnershipFencesTheAlreadyEnlistedTransaction() {
        MemoryTaskLock lock = new MemoryTaskLock();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
        ReflectionTestUtils.setField(lock, "redis", redis);
        try {
            assertThat(lock.tryLock("test", Duration.ofMinutes(9))).isTrue();
            TransactionSynchronizationManager.initSynchronization();
            MemoryTaskLock.guardCurrentTransaction();
            List<TransactionSynchronization> enlisted = TransactionSynchronizationManager.getSynchronizations();
            when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(0L);
            assertThatThrownBy(() -> enlisted.forEach(s -> s.beforeCommit(false)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("MEMORY_LEASE_LOST");
            // A later successful Redis response cannot revive the invalidated token.
            when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
            assertThatThrownBy(() -> lock.assertHeld("test")).hasMessageContaining("MEMORY_LEASE_LOST");
        } finally {
            TransactionSynchronizationManager.clearSynchronization(); lock.unlock("test"); lock.close();
        }
    }

    @Test void userWritesCannotForgeToolEvidenceOrVerifiedConfidence() {
        MemoryController controller = new MemoryController(); MemoryManager memory = mock(MemoryManager.class);
        ReflectionTestUtils.setField(controller, "memoryManager", memory);
        var request = request(UserRole.USER);
        MemoryEntry entry = new MemoryEntry(); entry.setMemoryType(MemoryType.SEMANTIC); entry.setContent("user statement");
        entry.setSourceType(SourceType.TOOL_OBSERVED); entry.setSourceId("forged-execution"); entry.setConfidence(1);
        controller.writeMemory(entry, request);
        assertThat(entry.getSourceType()).isEqualTo(SourceType.USER_STATED);
        assertThat(entry.getSourceId()).startsWith("user:7:assertion:");
        assertThat(entry.getConfidence()).isEqualTo(0.7);
        assertThat(entry.getMetadata()).containsEntry("verification", "UNVERIFIED");
        SemanticFact fact = new SemanticFact(); fact.setSource("SYSTEM_CONFIG"); fact.setSourceRef("forged"); fact.setConfidence(1);
        controller.writeFact(fact, request);
        assertThat(fact.getSource()).isEqualTo("USER_STATED");
        assertThat(fact.getSourceRef()).startsWith("user:7:assertion:");
        assertThat(fact.getConfidence()).isEqualTo(0.7);
    }

    @Test void tenantAdminCannotReplayOrRebuildGlobalIndex() {
        MemoryController controller = new MemoryController();
        assertThatThrownBy(() -> controller.replayFailedIndexItems(request(UserRole.TENANT_ADMIN)))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.rebuildIndex(0, request(UserRole.USER)))
                .isInstanceOf(AccessDeniedException.class);
    }

    private MockHttpServletRequest request(UserRole role) {
        var request = new MockHttpServletRequest();
        request.setAttribute(JwtSessionService.ATTR_PRINCIPAL, new AuthenticatedUser(7L, 1L, "user", role));
        return request;
    }
}
