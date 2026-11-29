package com.miniagent.config.repository;

import com.miniagent.config.entity.AgentTaskRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;

public interface AgentTaskRunRepository extends JpaRepository<AgentTaskRun, Long> {

    Optional<AgentTaskRun> findFirstBySessionIdAndStatusOrderByStartedAtDesc(
            String sessionId, AgentTaskRun.Status status);

    long countByUserIdAndStatus(Long userId, AgentTaskRun.Status status);

    List<AgentTaskRun> findByStatus(AgentTaskRun.Status status);

    @Query("""
            select r from AgentTaskRun r where r.status = :status and r.id > :afterId
            order by r.id asc
            """)
    List<AgentTaskRun> findStatusAfter(@Param("status") AgentTaskRun.Status status,
                                      @Param("afterId") long afterId, Pageable page);

    @Query("""
            select r from AgentTaskRun r where r.status = :status and r.finishedAt >= :since
            and not exists (select n.id from AgentTaskRun n where n.sessionId = r.sessionId and n.id > r.id)
            order by r.id desc
            """)
    List<AgentTaskRun> findLatestInterrupted(@Param("status") AgentTaskRun.Status status,
                                           @Param("since") LocalDateTime since, Pageable page);

    @Query("""
            select r from AgentTaskRun r where r.status = :status and r.finishedAt >= :since and r.id < :beforeId
            and not exists (select n.id from AgentTaskRun n where n.sessionId = r.sessionId and n.id > r.id)
            order by r.id desc
            """)
    List<AgentTaskRun> findLatestInterruptedBefore(@Param("status") AgentTaskRun.Status status,
                                                 @Param("since") LocalDateTime since,
                                                 @Param("beforeId") long beforeId, Pageable page);

    boolean existsBySessionIdAndStatus(String sessionId, AgentTaskRun.Status status);

    /** 归属判定用：任务一 tryStart 就有行，比会话/ChatTask（跑完才写）早得多。 */
    boolean existsByUserIdAndSessionId(Long userId, String sessionId);

    @Modifying
    @Transactional
    @Query("""
            update AgentTaskRun r
               set r.status = :status,
                   r.finishedAt = :finishedAt,
                   r.errorMessage = :error
             where r.id = :runId
               and r.status = :running
            """)
    int finishIfRunning(
            @Param("runId") Long runId,
            @Param("running") AgentTaskRun.Status running,
            @Param("status") AgentTaskRun.Status status,
            @Param("finishedAt") LocalDateTime finishedAt,
            @Param("error") String error);
}
