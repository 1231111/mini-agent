package com.miniagent.agent.memory.repository;

import com.miniagent.agent.memory.entity.AgentMemoryEntryEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AgentMemoryEntryRepository extends JpaRepository<AgentMemoryEntryEntity, Long> {
    List<AgentMemoryEntryEntity> findTop500ByIdGreaterThanOrderByIdAsc(Long afterId);

    Optional<AgentMemoryEntryEntity> findByIdAndTenantId(Long id, String tenantId);

    List<AgentMemoryEntryEntity> findByTenantIdAndStatus(
        String tenantId, AgentMemoryEntryEntity.Status status);

    @Query("SELECT DISTINCT e.tenantId FROM AgentMemoryEntryEntity e " +
           "WHERE e.status = 'ACTIVE' AND e.tenantId IS NOT NULL")
    List<String> findDistinctActiveTenantIds();

    List<AgentMemoryEntryEntity> findByTenantIdAndScopeTypeAndScopeIdAndStatus(
        String tenantId, AgentMemoryEntryEntity.ScopeType scopeType,
        String scopeId, AgentMemoryEntryEntity.Status status);

    List<AgentMemoryEntryEntity> findByTenantIdAndScopeTypeAndScopeIdAndMemoryTypeAndStatus(
        String tenantId, AgentMemoryEntryEntity.ScopeType scopeType,
        String scopeId, AgentMemoryEntryEntity.MemoryType memoryType,
        AgentMemoryEntryEntity.Status status);

    @Query("SELECT e FROM AgentMemoryEntryEntity e WHERE e.tenantId = :tenantId " +
           "AND e.status = 'ACTIVE' AND e.content LIKE %:keyword%")
    List<AgentMemoryEntryEntity> searchByKeyword(@Param("tenantId") String tenantId,
                                                  @Param("keyword") String keyword);

    @Query("SELECT e FROM AgentMemoryEntryEntity e WHERE e.tenantId = :tenantId " +
           "AND e.scopeType = :scopeType AND e.scopeId = :scopeId " +
           "AND e.status = 'ACTIVE' AND e.content LIKE %:keyword%")
    List<AgentMemoryEntryEntity> searchByKeywordInScope(
            @Param("tenantId") String tenantId,
            @Param("scopeType") AgentMemoryEntryEntity.ScopeType scopeType,
            @Param("scopeId") String scopeId,
            @Param("keyword") String keyword);

    @Modifying
    @Transactional
    @Query("UPDATE AgentMemoryEntryEntity e SET e.accessCount = e.accessCount + 1, " +
           "e.lastAccessedAt = CURRENT_TIMESTAMP WHERE e.id = :id")
    void touchAccess(@Param("id") Long id);

    /**
     * 批量更新访问计数与最近访问时间。
     *
     * <p>召回后必须调用 —— 否则 {@code accessCount} 恒为 0、{@code lastAccessedAt} 恒为空，
     * {@code RetentionForgettingPolicy} 里的 accessFreq 与 recency 两个因子永远失效，
     * 遗忘会退化成"只看 importance 和 confidence"。
     */
    @Modifying
    @Transactional
    @Query("UPDATE AgentMemoryEntryEntity e SET e.accessCount = COALESCE(e.accessCount, 0) + 1, " +
           "e.lastAccessedAt = CURRENT_TIMESTAMP WHERE e.id IN :ids")
    void touchAccessBatch(@Param("ids") Collection<Long> ids);

    long countByTenantIdAndStatus(String tenantId, AgentMemoryEntryEntity.Status status);

    long countByTenantIdAndScopeTypeAndScopeId(String tenantId,
        AgentMemoryEntryEntity.ScopeType scopeType, String scopeId);

    long countByTenantIdAndScopeTypeAndScopeIdAndStatus(String tenantId,
        AgentMemoryEntryEntity.ScopeType scopeType, String scopeId,
        AgentMemoryEntryEntity.Status status);

    Page<AgentMemoryEntryEntity> findByTenantIdAndScopeTypeAndScopeIdAndStatusOrderByUpdatedAtDesc(
        String tenantId, AgentMemoryEntryEntity.ScopeType scopeType, String scopeId,
        AgentMemoryEntryEntity.Status status, Pageable pageable);

    @Query("SELECT e.memoryType, COUNT(e) FROM AgentMemoryEntryEntity e " +
           "WHERE e.tenantId = :tenantId AND e.status = 'ACTIVE' GROUP BY e.memoryType")
    List<Object[]> countByType(@Param("tenantId") String tenantId);

    List<AgentMemoryEntryEntity> findByTenantIdAndStatusAndImportanceLessThan(
        String tenantId, AgentMemoryEntryEntity.Status status, double importance);
}
