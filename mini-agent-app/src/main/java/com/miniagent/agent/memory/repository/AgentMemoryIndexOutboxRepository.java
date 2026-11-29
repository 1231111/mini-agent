package com.miniagent.agent.memory.repository;

import com.miniagent.agent.memory.entity.AgentMemoryIndexOutboxEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

public interface AgentMemoryIndexOutboxRepository extends JpaRepository<AgentMemoryIndexOutboxEntity, Long> {
    // Scheduler reads intentionally have no pessimistic lock; claims are conditional writes in short transactions.
    List<AgentMemoryIndexOutboxEntity> findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
            AgentMemoryIndexOutboxEntity.Status status, LocalDateTime nextAttemptAt);
    List<AgentMemoryIndexOutboxEntity> findByStatus(AgentMemoryIndexOutboxEntity.Status status);
    List<AgentMemoryIndexOutboxEntity> findTop500ByStatusAndUpdatedAtBeforeOrderByIdAsc(
            AgentMemoryIndexOutboxEntity.Status status, LocalDateTime updatedAt);
    List<AgentMemoryIndexOutboxEntity> findTop500ByStatusOrderByIdAsc(AgentMemoryIndexOutboxEntity.Status status);
    List<AgentMemoryIndexOutboxEntity> findTop50ByStatusOrderByUpdatedAtAsc(AgentMemoryIndexOutboxEntity.Status status);
    long countByStatus(AgentMemoryIndexOutboxEntity.Status status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE AgentMemoryIndexOutboxEntity i SET i.status = 'PROCESSING', i.claimToken = :token, "
            + "i.leaseUntil = :leaseUntil, i.updatedAt = :now WHERE i.id = :id AND i.status = 'PENDING' "
            + "AND i.nextAttemptAt <= :now")
    int claim(@Param("id") Long id, @Param("token") String token, @Param("now") LocalDateTime now,
              @Param("leaseUntil") LocalDateTime leaseUntil);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE AgentMemoryIndexOutboxEntity i SET i.status = :status, i.attempts = :attempts, "
            + "i.lastError = :error, i.nextAttemptAt = :next, i.claimToken = NULL, i.leaseUntil = NULL, "
            + "i.updatedAt = :now WHERE i.id = :id AND i.status = 'PROCESSING' AND i.claimToken = :token "
            + "AND i.leaseUntil > :now")
    int completeClaim(@Param("id") Long id, @Param("token") String token,
                      @Param("status") AgentMemoryIndexOutboxEntity.Status status, @Param("attempts") int attempts,
                      @Param("error") String error, @Param("next") LocalDateTime next, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE AgentMemoryIndexOutboxEntity i SET i.status = 'PENDING', i.claimToken = NULL, "
            + "i.leaseUntil = NULL, i.nextAttemptAt = :now, i.updatedAt = :now "
            + "WHERE i.status = 'PROCESSING' AND (i.leaseUntil IS NULL OR i.leaseUntil <= :now)")
    int recoverExpired(@Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE AgentMemoryIndexOutboxEntity i SET i.status = 'PENDING', i.attempts = 0, i.lastError = NULL, "
            + "i.claimToken = NULL, i.leaseUntil = NULL, i.nextAttemptAt = :now, i.updatedAt = :now "
            + "WHERE i.id IN :ids AND i.status = 'FAILED'")
    int replayFailed(@Param("ids") List<Long> ids, @Param("now") LocalDateTime now);

    @Modifying
    @Transactional
    @Query("DELETE FROM AgentMemoryIndexOutboxEntity item WHERE item.id IN :ids")
    int deleteByIds(@Param("ids") List<Long> ids);
}
