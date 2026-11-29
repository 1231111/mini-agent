package com.miniagent.agent.memory;

import com.miniagent.agent.memory.entity.AgentMemoryEntryEntity;
import com.miniagent.agent.memory.entity.AgentMemoryIndexOutboxEntity;
import com.miniagent.agent.memory.repository.AgentMemoryEntryRepository;
import com.miniagent.agent.memory.repository.AgentMemoryIndexOutboxRepository;
import com.miniagent.agent.memory.retriever.MemoryEntryMapper;
import com.miniagent.agent.memory.retriever.MilvusHybridSearchEngine;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Durable at-least-once reconciliation of the vector index from canonical database state. */
@Service
public class MemoryIndexOutboxService {
    private static final Logger log = LoggerFactory.getLogger(MemoryIndexOutboxService.class);
    private static final int MAX_ATTEMPTS = 10;
    private static final String LOCK_NAME = "memory-index-outbox";
    private static final Duration LOCK_TTL = Duration.ofMinutes(5);
    private static final Duration PROCESSING_LEASE = Duration.ofMinutes(10);
    private static final Duration COMPLETED_RETENTION = Duration.ofDays(14);
    @Autowired private AgentMemoryIndexOutboxRepository outboxRepository;
    @Autowired private AgentMemoryEntryRepository memoryRepository;
    @Autowired private ObjectProvider<MilvusHybridSearchEngine> milvusProvider;
    @Autowired private MemoryTaskLock taskLock;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired(required = false) private MeterRegistry metrics;
    private MilvusHybridSearchEngine milvus;
    private TransactionTemplate txTemplate;

    @PostConstruct void init() {
        txTemplate = new TransactionTemplate(transactionManager);
        milvus = milvusProvider.getIfAvailable();
        if (metrics != null) {
            for (var status : AgentMemoryIndexOutboxEntity.Status.values()) {
                metrics.gauge("miniagent.memory.index.queue", List.of(io.micrometer.core.instrument.Tag.of("status", status.name())),
                        this, worker -> worker.outboxRepository.countByStatus(status));
            }
        }
    }

    @Transactional public void enqueueUpsert(Long memoryId) { enqueue(memoryId, AgentMemoryIndexOutboxEntity.Operation.UPSERT); }
    @Transactional public void enqueueDelete(Long memoryId) { enqueue(memoryId, AgentMemoryIndexOutboxEntity.Operation.DELETE); }
    private void enqueue(Long memoryId, AgentMemoryIndexOutboxEntity.Operation operation) {
        if (milvus == null || memoryId == null) return;
        AgentMemoryIndexOutboxEntity item = new AgentMemoryIndexOutboxEntity();
        item.setMemoryId(memoryId); item.setOperation(operation); item.setNextAttemptAt(LocalDateTime.now());
        outboxRepository.save(item);
    }

    @Scheduled(fixedDelayString = "${agent.memory.index-outbox.interval-ms:5000}")
    public void drain() {
        if (milvus == null || !taskLock.tryLock(LOCK_NAME, LOCK_TTL)) return;
        try {
            taskLock.assertHeld(LOCK_NAME);
            int reclaimed = outboxRepository.recoverExpired(LocalDateTime.now());
            if (reclaimed > 0) log.warn("Requeued {} expired memory index claims", reclaimed);
            purgeCompletedBatch();
            var batch = outboxRepository.findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                    AgentMemoryIndexOutboxEntity.Status.PENDING, LocalDateTime.now());
            for (var item : batch) {
                taskLock.assertHeld(LOCK_NAME);
                try { process(item.getId()); }
                catch (Exception failure) { log.warn("Memory index delivery failed id={}", item.getId(), failure); }
            }
        } finally { taskLock.unlock(LOCK_NAME); }
    }

    void process(Long itemId) {
        String token = UUID.randomUUID().toString();
        AgentMemoryIndexOutboxEntity item = txTemplate.execute(transaction -> {
            MemoryTaskLock.guardCurrentTransaction();
            LocalDateTime now = LocalDateTime.now();
            if (outboxRepository.claim(itemId, token, now, now.plus(PROCESSING_LEASE)) != 1) return null;
            return outboxRepository.findById(itemId).orElseThrow();
        });
        if (item == null) return;
        String error = null;
        try {
            // Never replay a historical DELETE blindly: later writes may have reactivated this memory.
            // Every event is a request to reconcile with the current authoritative row.
            MemoryTaskLock.guardCurrentTransaction();
            AgentMemoryEntryEntity memory = memoryRepository.findById(item.getMemoryId()).orElse(null);
            boolean delivered = memory == null || memory.getStatus() != AgentMemoryEntryEntity.Status.ACTIVE
                    ? milvus.delete(item.getMemoryId()) : milvus.upsert(MemoryEntryMapper.fromEntity(memory));
            if (!delivered) throw new IllegalStateException("Vector index reconciliation failed");
        } catch (Exception failure) { error = abbreviate(failure.getMessage(), 1000); }
        final String failureMessage = error;
        try {
            txTemplate.executeWithoutResult(transaction -> {
            MemoryTaskLock.guardCurrentTransaction();
            LocalDateTime now = LocalDateTime.now();
            int attempts = item.getAttempts() + (failureMessage == null ? 0 : 1);
            var result = failureMessage == null ? AgentMemoryIndexOutboxEntity.Status.DONE
                    : attempts >= MAX_ATTEMPTS ? AgentMemoryIndexOutboxEntity.Status.FAILED : AgentMemoryIndexOutboxEntity.Status.PENDING;
            int updated = outboxRepository.completeClaim(itemId, token, result, attempts, failureMessage,
                    now.plusSeconds(Math.min(3600L, 1L << Math.min(12, attempts))), now);
            if (updated == 0) {
                // External vector storage cannot fence an already in-flight RPC. Persist a new
                // reconciliation so any uncertain late delivery converges to current DB state.
                enqueue(item.getMemoryId(), AgentMemoryIndexOutboxEntity.Operation.UPSERT);
                log.warn("Expired index claimant rejected; reconciliation queued id={}", itemId);
            } else if (result == AgentMemoryIndexOutboxEntity.Status.FAILED) {
                log.error("Memory index dead letter id={} memoryId={}", itemId, item.getMemoryId());
            }
            });
        } catch (RuntimeException uncertainDelivery) {
            // Queueing a reconciliation is safe even after losing the scheduler lease: it carries
            // no historical payload and the next valid claimant must reload canonical memory.
            txTemplate.executeWithoutResult(transaction -> enqueue(item.getMemoryId(), AgentMemoryIndexOutboxEntity.Operation.UPSERT));
            throw uncertainDelivery;
        }
    }

    private void purgeCompletedBatch() {
        var completed = outboxRepository.findTop500ByStatusAndUpdatedAtBeforeOrderByIdAsc(
                AgentMemoryIndexOutboxEntity.Status.DONE, LocalDateTime.now().minus(COMPLETED_RETENTION));
        if (!completed.isEmpty()) outboxRepository.deleteByIds(completed.stream().map(AgentMemoryIndexOutboxEntity::getId).toList());
    }

    public Map<String, Long> queueCounts() {
        Map<String, Long> result = new LinkedHashMap<>();
        for (var status : AgentMemoryIndexOutboxEntity.Status.values()) result.put(status.name(), outboxRepository.countByStatus(status));
        return result;
    }
    public List<AgentMemoryIndexOutboxEntity> failedItems() {
        return outboxRepository.findTop50ByStatusOrderByUpdatedAtAsc(AgentMemoryIndexOutboxEntity.Status.FAILED);
    }
    @Transactional public int replayFailed() {
        requireEnabled();
        List<Long> ids = outboxRepository.findTop500ByStatusOrderByIdAsc(AgentMemoryIndexOutboxEntity.Status.FAILED)
                .stream().map(AgentMemoryIndexOutboxEntity::getId).toList();
        return ids.isEmpty() ? 0 : outboxRepository.replayFailed(ids, LocalDateTime.now());
    }
    /** Cursor-based, bounded rebuild includes tombstones so obsolete vectors are removed too. */
    @Transactional public RebuildBatch rebuild(long afterId) {
        requireEnabled();
        if (afterId < 0) throw new IllegalArgumentException("afterId must be nonnegative");
        var batch = memoryRepository.findTop500ByIdGreaterThanOrderByIdAsc(afterId);
        for (var memory : batch) enqueue(memory.getId(), memory.getStatus() == AgentMemoryEntryEntity.Status.ACTIVE
                ? AgentMemoryIndexOutboxEntity.Operation.UPSERT : AgentMemoryIndexOutboxEntity.Operation.DELETE);
        long next = batch.isEmpty() ? afterId : batch.get(batch.size() - 1).getId();
        return new RebuildBatch(batch.size(), next, batch.size() == 500);
    }
    private void requireEnabled() { if (milvus == null) throw new IllegalStateException("Vector indexing is not configured"); }
    private static String abbreviate(String value, int max) {
        if (value == null || value.isBlank()) return "Index delivery failed";
        return value.length() <= max ? value : value.substring(0, max);
    }
    public record RebuildBatch(int enqueued, long nextAfterId, boolean hasMore) {}
}
