package com.miniagent.agent.memory;

import com.miniagent.agent.memory.entity.*;
import com.miniagent.agent.memory.manager.DefaultMemoryManager;
import com.miniagent.agent.memory.manager.SemanticFactIdentity;
import com.miniagent.agent.memory.manager.SemanticFactWriteLock;
import com.miniagent.agent.memory.repository.*;
import com.miniagent.agent.memory.retriever.MilvusHybridSearchEngine;
import com.miniagent.memory.model.MemoryScope;
import com.miniagent.memory.model.SemanticFact;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MemoryReliabilityTest {
    private AnnotationConfigApplicationContext context;
    private AgentSemanticFactRepository facts;
    private AgentMemoryEntryRepository memories;
    private AgentMemoryIndexOutboxRepository outbox;
    private DefaultMemoryManager manager;
    private TransactionTemplate transaction;
    private MilvusHybridSearchEngine vector;
    private MemoryIndexOutboxService worker;

    @BeforeAll void start() {
        context = new AnnotationConfigApplicationContext(Configuration.class);
        facts = context.getBean(AgentSemanticFactRepository.class);
        memories = context.getBean(AgentMemoryEntryRepository.class);
        outbox = context.getBean(AgentMemoryIndexOutboxRepository.class);
        transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        manager = new DefaultMemoryManager();
        ReflectionTestUtils.setField(manager, "factRepository", facts);
        ReflectionTestUtils.setField(manager, "factWriteLock", context.getBean(SemanticFactWriteLock.class));
        ReflectionTestUtils.setField(manager, "entryRepository", memories);
        ReflectionTestUtils.setField(manager, "objectMapper", new com.fasterxml.jackson.databind.ObjectMapper());
        vector = mock(MilvusHybridSearchEngine.class);
        worker = new MemoryIndexOutboxService();
        @SuppressWarnings("unchecked") ObjectProvider<MilvusHybridSearchEngine> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(vector);
        ReflectionTestUtils.setField(worker, "outboxRepository", outbox); ReflectionTestUtils.setField(worker, "memoryRepository", memories);
        ReflectionTestUtils.setField(worker, "milvusProvider", provider); ReflectionTestUtils.setField(worker, "taskLock", context.getBean(MemoryTaskLock.class));
        ReflectionTestUtils.setField(worker, "transactionManager", context.getBean(PlatformTransactionManager.class)); worker.init();
    }
    @BeforeEach void clear() { outbox.deleteAll(); facts.deleteAll(); memories.deleteAll(); reset(vector); }
    @AfterAll void stop() { if (context != null) context.close(); }

    @Test void concurrentFirstInsertAndReplacementsKeepOneActiveVersionAndAllHistory() throws Exception {
        int writers = 6;
        var barrier = new CyclicBarrier(writers);
        try (var executor = Executors.newFixedThreadPool(writers)) {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                int version = i;
                results.add(executor.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    transaction.executeWithoutResult(s -> manager.writeFact(fact("value-" + version)));
                    return null;
                }));
            }
            for (Future<?> result : results) result.get(20, TimeUnit.SECONDS);
        }
        var history = facts.findAll();
        assertThat(history).hasSize(writers);
        assertThat(history.stream().filter(row -> row.getValidTo() == null)).hasSize(1);
        assertThat(history.stream().filter(row -> row.getSupersededBy() == null)).hasSize(1);
        assertThat(history).allSatisfy(row -> assertThat(row.getFactIdentityKey()).isEqualTo(
                SemanticFactIdentity.key("tenant", "USER", "7", "database", "uses")));
        long winner = history.stream().filter(row -> row.getValidTo() == null).findFirst().orElseThrow().getId();
        transaction.executeWithoutResult(s -> assertThat(manager.removeFact("tenant", "USER", "7", winner)).isTrue());
        transaction.executeWithoutResult(s -> manager.writeFact(fact("after-delete")));
        assertThat(facts.findActiveFacts("tenant", AgentMemoryEntryEntity.ScopeType.USER, "7"))
                .singleElement().satisfies(row -> assertThat(row.getObjectValue()).isEqualTo("after-delete"));
    }

    @Test void factReplacementRollbackKeepsOldCurrentAndSourceReference() {
        SemanticFact original = fact("one");
        transaction.executeWithoutResult(s -> manager.writeFact(original));
        assertThatThrownBy(() -> transaction.executeWithoutResult(s -> {
            manager.writeFact(fact("two")); throw new IllegalStateException("crash");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(facts.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getObjectValue()).isEqualTo("one"); assertThat(row.getValidTo()).isNull();
            assertThat(row.getSourceRef()).isEqualTo("event:42");
        });
    }

    @Test void claimIsExclusiveAndExpiredWorkerCannotAcknowledgeOrOverwriteNewClaim() {
        var row = pending(123L, AgentMemoryIndexOutboxEntity.Operation.UPSERT);
        LocalDateTime now = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        assertThat(outbox.claim(row.getId(), "old", now, now.plusMinutes(1))).isOne();
        assertThat(outbox.claim(row.getId(), "other", now, now.plusMinutes(1))).isZero();
        LocalDateTime later = now.plusMinutes(2);
        assertThat(outbox.recoverExpired(later)).isOne();
        assertThat(outbox.claim(row.getId(), "new", later, later.plusMinutes(1))).isOne();
        assertThat(outbox.completeClaim(row.getId(), "old", AgentMemoryIndexOutboxEntity.Status.DONE, 0, null, later, later)).isZero();
        assertThat(outbox.completeClaim(row.getId(), "new", AgentMemoryIndexOutboxEntity.Status.DONE, 0, null, later, later)).isOne();
    }

    @Test void oldDeleteReplaysCanonicalActiveMemoryWithoutHoldingDatabaseTransactionDuringRpc() {
        var memory = memory("restored");
        var row = pending(memory.getId(), AgentMemoryIndexOutboxEntity.Operation.DELETE);
        when(vector.upsert(any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse(); return true;
        });
        worker.process(row.getId());
        verify(vector).upsert(argThat(value -> value.getContent().equals("restored")));
        verify(vector, never()).delete(any());
        assertThat(outbox.findById(row.getId()).orElseThrow().getStatus()).isEqualTo(AgentMemoryIndexOutboxEntity.Status.DONE);
    }

    @Test void terminalFailureIsVisibleReplayableAndRebuildIncludesTombstones() {
        var memory = memory("one");
        var failed = pending(memory.getId(), AgentMemoryIndexOutboxEntity.Operation.UPSERT);
        failed.setAttempts(9); outbox.saveAndFlush(failed);
        when(vector.upsert(any())).thenReturn(false);
        worker.process(failed.getId());
        assertThat(worker.queueCounts()).containsEntry("FAILED", 1L);
        assertThat(worker.failedItems()).extracting(AgentMemoryIndexOutboxEntity::getId).contains(failed.getId());
        transaction.executeWithoutResult(s -> assertThat(worker.replayFailed()).isOne());
        when(vector.upsert(any())).thenReturn(true);
        worker.process(failed.getId());
        assertThat(worker.queueCounts()).containsEntry("DONE", 1L).containsEntry("FAILED", 0L);
        memory.setStatus(AgentMemoryEntryEntity.Status.DELETED); memories.saveAndFlush(memory);
        transaction.executeWithoutResult(s -> assertThat(worker.rebuild(0).enqueued()).isOne());
        var delete = outbox.findByStatus(AgentMemoryIndexOutboxEntity.Status.PENDING).get(0);
        assertThat(delete.getOperation()).isEqualTo(AgentMemoryIndexOutboxEntity.Operation.DELETE);
        // Test tombstone delivery when the rebuilt item is eligible. The worker
        // may legitimately defer a not-yet-due row; do not rely on two wall-clock
        // samples spanning a database timestamp precision boundary.
        delete.setNextAttemptAt(LocalDateTime.now().minusMinutes(1));
        outbox.saveAndFlush(delete);
        when(vector.delete(memory.getId())).thenReturn(true);
        worker.process(delete.getId()); verify(vector).delete(memory.getId());
        assertThat(outbox.findById(delete.getId()).orElseThrow().getStatus())
                .isEqualTo(AgentMemoryIndexOutboxEntity.Status.DONE);
    }

    @Test void sourceAndUnverifiedMetadataSurviveStorageAndRetrieval() {
        var entry = new com.miniagent.memory.model.MemoryEntry();
        entry.setTenantId("tenant"); entry.setScope(MemoryScope.ofUser("tenant", "7"));
        entry.setMemoryType(com.miniagent.memory.model.MemoryType.SEMANTIC); entry.setContent("asserted preference");
        entry.setSourceType(com.miniagent.memory.model.SourceType.USER_STATED);
        entry.setSourceId("user:7:assertion:receipt");
        entry.setMetadata(Map.of("verification", "UNVERIFIED", "assertedBy", "7"));
        transaction.executeWithoutResult(s -> manager.writeMemory(entry));
        var fetched = manager.getMemory("tenant", entry.getId()).orElseThrow();
        assertThat(fetched.getSourceType()).isEqualTo(com.miniagent.memory.model.SourceType.USER_STATED);
        assertThat(fetched.getSourceId()).isEqualTo("user:7:assertion:receipt");
        assertThat(fetched.getMetadata()).containsEntry("verification", "UNVERIFIED");
        var retrieved = com.miniagent.agent.memory.retriever.MemoryEntryMapper.fromEntity(memories.findById(entry.getId()).orElseThrow());
        assertThat(retrieved.getSourceId()).isEqualTo(fetched.getSourceId());
        assertThat(retrieved.getMetadata()).isEqualTo(fetched.getMetadata());
        assertThat(retrieved.getUpdatedAt()).isPositive();
    }

    private SemanticFact fact(String value) {
        SemanticFact fact = new SemanticFact(); fact.setTenantId("tenant"); fact.setScope(MemoryScope.ofUser("tenant", "7"));
        fact.setSubject("database"); fact.setPredicate("uses"); fact.setObjectValue(value);
        fact.setSource("TOOL_OBSERVED"); fact.setSourceRef("event:42"); return fact;
    }
    private AgentMemoryEntryEntity memory(String content) {
        var memory = new AgentMemoryEntryEntity(); memory.setTenantId("tenant"); memory.setScopeId("7");
        memory.setScopeType(AgentMemoryEntryEntity.ScopeType.USER); memory.setMemoryType(AgentMemoryEntryEntity.MemoryType.SEMANTIC);
        memory.setContent(content); memory.setStatus(AgentMemoryEntryEntity.Status.ACTIVE);
        return memories.saveAndFlush(memory);
    }
    private AgentMemoryIndexOutboxEntity pending(Long id, AgentMemoryIndexOutboxEntity.Operation operation) {
        var item = new AgentMemoryIndexOutboxEntity(); item.setMemoryId(id); item.setOperation(operation);
        item.setNextAttemptAt(LocalDateTime.now().minusMinutes(1)); return outbox.saveAndFlush(item);
    }

    @org.springframework.context.annotation.Configuration
    @EnableJpaRepositories(basePackageClasses = AgentEpisodeRepository.class)
    static class Configuration {
        @Bean DataSource dataSource() { return new DriverManagerDataSource("jdbc:h2:mem:memory-reliability-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000", "sa", ""); }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource source) {
            var factory = new LocalContainerEntityManagerFactoryBean(); factory.setDataSource(source);
            factory.setPackagesToScan("com.miniagent.agent.memory.entity"); factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop",
                    "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return factory;
        }
        @Bean PlatformTransactionManager transactionManager(jakarta.persistence.EntityManagerFactory factory) { return new JpaTransactionManager(factory); }
        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean SemanticFactWriteLock factLock(JdbcTemplate jdbc, PlatformTransactionManager manager) { return new SemanticFactWriteLock(jdbc, manager); }
        @Bean MemoryTaskLock taskLock() { return new MemoryTaskLock(); }
    }
}
