package com.miniagent.agent.memory.manager;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.memory.entity.*;
import com.miniagent.agent.memory.MemoryIndexOutboxService;
import com.miniagent.agent.memory.MemoryTaskLock;
import com.miniagent.agent.memory.lifecycle.DefaultConsolidationService;
import com.miniagent.agent.memory.lifecycle.RetentionForgettingPolicy;
import com.miniagent.agent.memory.lifecycle.WorkingMemoryManager;
import com.miniagent.agent.memory.repository.*;
import com.miniagent.agent.memory.retriever.MilvusHybridSearchEngine;
import com.miniagent.common.embedding.SharedEmbeddingModel;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.agent.planner.ProcedurePromptInput;
import com.miniagent.agent.planner.ProcedurePromptPort;
import com.miniagent.common.ErrorCode;
import com.miniagent.common.exception.BusinessException;
import com.miniagent.application.SubjectErasureService;
import org.apache.commons.lang3.StringUtils;
import com.miniagent.memory.MemoryManager;
import com.miniagent.memory.SecurityScanner;
import com.miniagent.memory.lifecycle.ForgettingPolicy;
import com.miniagent.memory.model.*;
import com.miniagent.memory.retriever.ContextCompressor;
import com.miniagent.memory.retriever.HybridSearchEngine;
import com.miniagent.memory.retriever.Reranker;
import com.miniagent.memory.writer.EventProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 默认记忆管理器：编排写入、检索、生命周期各组件。
 */
@Service
public class DefaultMemoryManager implements MemoryManager, ProcedurePromptPort {

    private static final Logger log = LoggerFactory.getLogger(DefaultMemoryManager.class);

    @Autowired
    private EventProcessor eventProcessor;

    @Autowired
    private HybridSearchEngine searchEngine;

    @Autowired
    private Reranker reranker;

    @Autowired
    private ContextCompressor compressor;

    @Autowired
    private WorkingMemoryManager workingMemoryManager;

    @Autowired
    private DefaultConsolidationService consolidationService;

    @Autowired
    private RetentionForgettingPolicy forgettingPolicy;

    @Autowired
    private AgentMemoryEntryRepository entryRepository;

    @Autowired
    private AgentEpisodeRepository episodeRepository;

    @Autowired
    private AgentSemanticFactRepository factRepository;

    @Autowired
    private SemanticFactWriteLock factWriteLock;

    @Autowired
    private AgentProcedureRepository procedureRepository;

    @Autowired
    private ProcedureUpsertService procedureUpsertService;

    @Autowired
    private AgentEventRepository eventRepository;

    @Autowired(required = false)
    private SharedEmbeddingModel embeddingModel;

    @Autowired(required = false)
    private MilvusHybridSearchEngine milvusSearchEngine;

    @Autowired(required = false)
    private MemoryIndexOutboxService indexOutbox;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired(required = false)
    private ProcedureCloudSync cloudSync;

    @Autowired
    private SubjectErasureService subjectErasureService;

    @Value("${agent.memory.context.max-tokens:4000}")
    private int contextMaxTokens;

    @Value("${agent.memory.context.max-episodes:5}")
    private int maxEpisodes;

    private void assertSubjectWritable() {
        MemoryTaskLock.guardCurrentTransaction();
        Long userId = OwnerContext.currentUserId();
        if (userId != null && subjectErasureService != null) {
            subjectErasureService.assertWritable(OwnerContext.effectiveTenantId(), userId);
        }
    }

    private void assertOwnerWritable(String tenantId, AgentMemoryEntryEntity.ScopeType scopeType,
                                     String scopeId) {
        MemoryTaskLock.guardCurrentTransaction();
        if (subjectErasureService == null) return;
        Long contextUser = OwnerContext.currentUserId();
        String contextTenant = OwnerContext.effectiveTenantId();
        if (contextUser != null && contextTenant != null) {
            subjectErasureService.assertWritable(contextTenant, contextUser);
        }
        if (scopeType == AgentMemoryEntryEntity.ScopeType.USER && scopeId != null) {
            try {
                long scopeUser = Long.parseLong(scopeId);
                if (contextUser == null || !contextUser.equals(scopeUser)
                        || !Objects.equals(contextTenant, tenantId)) {
                    subjectErasureService.assertWritable(tenantId, scopeUser);
                }
            } catch (NumberFormatException ignored) {
                // A non-local user scope cannot match the local subject tombstone.
            }
        }
    }

    private void assertOwnerWritable(AgentMemoryEntryEntity entity) {
        assertOwnerWritable(entity.getTenantId(), entity.getScopeType(), entity.getScopeId());
    }

    // === 写入 ===

    @Override
    @Transactional
    public void recordEvent(AgentEvent event) {
        assertSubjectWritable();
        if (event.getActor() != null && event.getActor().startsWith("user:")) {
            try {
                subjectErasureService.assertWritable(event.getTenantId(),
                        Long.parseLong(event.getActor().substring("user:".length())));
            } catch (NumberFormatException ignored) {
                // Events without a local user actor are not subject-scoped.
            }
        }
        // 持久化事件
        AgentEventEntity entity = new AgentEventEntity();
        entity.setTenantId(event.getTenantId());
        entity.setSessionId(event.getSessionId());
        entity.setTaskId(event.getTaskId());
        entity.setEventType(AgentEventEntity.EventType.valueOf(event.getEventType().name()));
        entity.setActor(event.getActor());
        entity.setPayloadJson(writeJson(event.getPayload()));
        entity.setStatus(event.getStatus() != null ?
            AgentEventEntity.EventStatus.valueOf(event.getStatus().name()) : null);
        entity.setProcessed(false);
        entity = eventRepository.save(entity);
        event.setId(entity.getId());

        // 异步处理事件转化为记忆
        try {
            MemoryEntry memory = eventProcessor.process(event);
            if (memory != null && memory.getId() != null && indexOutbox != null) {
                indexOutbox.enqueueUpsert(memory.getId());
            }
        } catch (Exception e) {
            log.warn("事件处理失败: {}", e.getMessage());
        }
    }

    @Override
    @Transactional
    public void writeMemory(MemoryEntry entry) {
        assertOwnerWritable(entry.getTenantId(),
                AgentMemoryEntryEntity.ScopeType.valueOf(entry.getScope().scopeType().name()),
                entry.getScope().scopeId());
        requireSafeForPrompt(entry.getContent(), entry.getSummary(), "记忆条目");
        AgentMemoryEntryEntity entity = toEntity(entry);
        entity = entryRepository.save(entity);
        entry.setId(entity.getId());

        // 写入向量
        if (indexOutbox != null) {
            indexOutbox.enqueueUpsert(entity.getId());
        }
    }

    /**
     * 写入前的内容闸门。
     *
     * <p><b>为什么是硬拒绝</b>：记忆会作为系统提示的一部分注入**之后每一轮**对话。
     * 一条被注入的记忆等于给会话装了一个持久后门 —— 而它可能来自网页正文、文件内容或
     * 工具输出（模型"顺手"记下来），所以写入侧的每一条路径都必须过扫描，
     * 不能只在 {@code MemoryStore.add} 那一处做（那条路径只覆盖 memory 工具的 blob 写入，
     * REST 的 {@code /memories}、{@code /facts}、{@code /procedures} 与巩固期的 LLM 提炼
     * 都不经过它）。</p>
     *
     * <p>命中即抛：调用方（REST 请求或巩固流程）需要知道"这条没写进去"，
     * 而不是静默存一条被改写的记忆。</p>
     */
    private void requireSafeForPrompt(String content, String summary, String what) {
        String reason = SecurityScanner.scan(content);
        if (reason == null) {
            reason = SecurityScanner.scan(summary);
        }
        if (reason != null) {
            log.warn("{}被安全扫描拒绝: {}", what, reason);
            throw new BusinessException(ErrorCode.MEMORY_CONTENT_REJECTED, what + "未写入：" + reason);
        }
    }

    @Override
    @Transactional
    public void updateMemory(Long id, MemoryEntry update) {
        assertSubjectWritable();
        entryRepository.findById(id).ifPresent(entity -> {
            assertOwnerWritable(entity);
            applyUpdate(id, update, entity);
        });
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<MemoryEntry> getMemory(String tenantId, Long id) {
        if (tenantId == null || tenantId.isBlank() || id == null) {
            return Optional.empty();
        }
        return entryRepository.findByIdAndTenantId(id, tenantId)
                .filter(entity -> entity.getStatus() != AgentMemoryEntryEntity.Status.DELETED)
                .map(this::toMemoryEntryModel);
    }

    @Override
    @Transactional
    public void updateMemory(String tenantId, Long id, MemoryEntry update) {
        assertSubjectWritable();
        if (tenantId == null || tenantId.isBlank() || id == null || update == null) {
            return;
        }
        entryRepository.findByIdAndTenantId(id, tenantId)
                .filter(entity -> entity.getStatus() != AgentMemoryEntryEntity.Status.DELETED)
                .ifPresent(entity -> {
                    assertOwnerWritable(entity);
                    applyUpdate(id, update, entity);
                });
    }

    private void applyUpdate(Long id, MemoryEntry update, AgentMemoryEntryEntity entity) {
        // 更新同样要过闸门：改一条已存在的记忆也能把注入载荷写进未来的系统提示
        requireSafeForPrompt(update.getContent(), update.getSummary(), "记忆更新");
        if (update.getContent() != null) {
            entity.setContent(update.getContent());
        }
        if (update.getSummary() != null) {
            entity.setSummary(update.getSummary());
        }
        if (update.getImportance() > 0) {
            entity.setImportance(update.getImportance());
        }
        if (update.getConfidence() > 0) {
            entity.setConfidence(update.getConfidence());
        }
        if (update.getSourceType() != null) entity.setSourceType(
                AgentMemoryEntryEntity.SourceType.valueOf(update.getSourceType().name()));
        if (update.getSourceId() != null) entity.setSourceId(update.getSourceId());
        if (update.getMetadata() != null) entity.setMetadataJson(writeJson(update.getMetadata()));
        entryRepository.save(entity);
        if (indexOutbox != null && update.getContent() != null) {
            indexOutbox.enqueueUpsert(id);
        }
    }

    @Override
    @Transactional
    public void deleteMemory(Long id) {
        entryRepository.findById(id).ifPresent(entity -> {
            assertOwnerWritable(entity);
            entity.setStatus(AgentMemoryEntryEntity.Status.DELETED);
            entryRepository.save(entity);
            if (indexOutbox != null) {
                indexOutbox.enqueueDelete(id);
            }
        });
    }

    @Override
    @Transactional
    public void deleteMemory(String tenantId, Long id) {
        if (tenantId == null || tenantId.isBlank() || id == null) {
            return;
        }
        entryRepository.findByIdAndTenantId(id, tenantId).ifPresent(entity -> {
            assertOwnerWritable(entity);
            entity.setStatus(AgentMemoryEntryEntity.Status.DELETED);
            entryRepository.save(entity);
            if (indexOutbox != null) {
                indexOutbox.enqueueDelete(id);
            }
        });
    }

    // === 检索 ===

    @Override
    public List<ScoredMemory> retrieve(MemoryQuery query) {
        List<ScoredMemory> results = searchEngine.search(query);
        return reranker.rerank(query.getQuery(), results, query.getTopK());
    }

    @Override
    public MemoryContext buildContext(AgentContext ctx) {
        MemoryContext context = new MemoryContext();

        // 1. 工作记忆
        if (ctx.getSessionId() != null) {
            WorkingMemory wm = workingMemoryManager.get(ctx.getSessionId());
            context.setWorkingMemory(wm);
        }

        // 2. 检索相关记忆
        MemoryScope scope = ctx.getProjectId() != null
            ? MemoryScope.ofProject(ctx.getTenantId(), ctx.getProjectId())
            : MemoryScope.ofUser(ctx.getTenantId(), ctx.getUserId());

        if (ctx.getGoal() != null && !ctx.getGoal().isBlank()) {
            MemoryQuery query = MemoryQuery.of(ctx.getGoal(), scope);
            query.setTopK(20);
            List<ScoredMemory> memories = searchEngine.search(query);
            memories = reranker.rerank(ctx.getGoal(), memories, 10);

            // 分类注入
            List<Long> touchedIds = new ArrayList<>();
            for (ScoredMemory sm : memories) {
                MemoryEntry m = sm.getMemory();
                m.touch(); // 内存侧更新访问计数
                if (m.getId() != null) {
                    touchedIds.add(m.getId());
                }

                switch (m.getMemoryType()) {
                    case SEMANTIC -> context.addFact(m.getContent());
                    case USER -> context.addPreference(m.getContent());
                    case PROCEDURAL -> context.addSkill(m.getContent());
                    case EPISODIC -> {
                        if (context.getEpisodes().size() < maxEpisodes) {
                            Episode ep = new Episode();
                            ep.setTaskSummary(m.getSummary() != null ? m.getSummary() : m.getContent());
                            ep.setImportance(m.getImportance());
                            context.getEpisodes().add(ep);
                        }
                    }
                    default -> context.getRawMemories().add(m);
                }
            }

            // 持久化「被召回」这一事实：遗忘策略依赖 accessCount 与 lastAccessedAt，
            // 只改内存对象等于让这两个因子永远失效。
            persistAccess(touchedIds);
        }

        // 3. 查询语义事实
        if (ctx.getProjectId() != null) {
            List<AgentSemanticFactEntity> facts = factRepository.findActiveFacts(
                ctx.getTenantId(),
                AgentMemoryEntryEntity.ScopeType.PROJECT,
                ctx.getProjectId());
            for (AgentSemanticFactEntity f : facts) {
                context.addFact(f.getSubject() + " " + f.getPredicate() + " " + f.getObjectValue());
            }
        }

        // 4. 查询可用 SOP
        //
        // 作用域必须与 ProcedurePromptPort.findForCurrentOwner 一致：那条路径是
        // 规划器拿候选的唯一来源，只认 USER scope（tenant + userId）。这里若继续只查
        // PROJECT，对话执行又没有 projectId，结果就是「用户写的 SOP 在规划器里可见、
        // 在系统提示的可用方法里不可见」—— 同一份记忆两个视图，排查时会被引到错方向。
        // 有项目上下文时仍以 PROJECT 为准，没有才回落到 USER。
        if (ctx.getGoal() != null) {
            if (remote()) {
                cloudSync.pull();
            }
            AgentMemoryEntryEntity.ScopeType sopScope = null;
            String sopScopeId = null;
            if (StringUtils.isNotBlank(ctx.getProjectId())) {
                sopScope = AgentMemoryEntryEntity.ScopeType.PROJECT;
                sopScopeId = ctx.getProjectId();
            } else if (StringUtils.isNotBlank(ctx.getUserId())) {
                sopScope = AgentMemoryEntryEntity.ScopeType.USER;
                sopScopeId = ctx.getUserId();
            }
            if (sopScope != null) {
                List<AgentProcedureEntity> procs = procedureRepository
                        .findByTenantIdAndScopeTypeAndScopeIdAndStatus(
                                ctx.getTenantId(), sopScope, sopScopeId,
                                AgentMemoryEntryEntity.Status.ACTIVE);
                for (AgentProcedureEntity p : procs) {
                    context.addSkill(p.getName() + ": "
                            + (p.getDescription() != null ? p.getDescription() : ""));
                }
            }
        }

        return context;
    }

    /**
     * 批量持久化访问记录。刻意不抛异常：召回已经完成，
     * 访问统计失败不应让整轮上下文装配失败。
     */
    private void persistAccess(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        try {
            entryRepository.touchAccessBatch(ids);
        } catch (Exception e) {
            log.debug("更新记忆访问计数失败: count={}, {}", ids.size(), e.getMessage());
        }
    }

    // === 工作记忆 ===

    @Override
    public WorkingMemory getWorkingMemory(String sessionId) {
        return workingMemoryManager.get(sessionId);
    }

    @Override
    @Transactional
    public void updateWorkingMemory(String sessionId, WorkingMemory update) {
        assertSubjectWritable();
        workingMemoryManager.update(sessionId, update);
    }

    // === 语义事实 ===

    @Override
    @Transactional
    public void writeFact(SemanticFact fact) {
        SemanticFactFieldValidator.validate(fact);
        assertOwnerWritable(fact.getTenantId(),
                AgentMemoryEntryEntity.ScopeType.valueOf(fact.getScope().scopeType().name()),
                fact.getScope().scopeId());
        // 事实会以"已知事实"注入提示（DefaultMemoryService 的 facts 段），同样要过闸门。
        // 巩固期由模型从工具输出/网页内容里提炼出来的"事实"尤其危险：
        // 攻击者只要让模型把一句话总结成事实，就能让它出现在之后每一次系统提示里。
        requireSafeForPrompt(
                fact.getSubject() + " " + fact.getPredicate() + " " + fact.getObjectValue(),
                null, "语义事实");
        AgentMemoryEntryEntity.ScopeType scopeType =
                AgentMemoryEntryEntity.ScopeType.valueOf(fact.getScope().scopeType().name());
        // 三元组的身份包含归属域；同租户的其他用户/项目不能被这次写入归档。
        String identity = SemanticFactIdentity.key(fact.getTenantId(), scopeType.name(),
                fact.getScope().scopeId(), fact.getSubject(), fact.getPredicate());
        factWriteLock.lock(identity);
        List<AgentSemanticFactEntity> existing = factRepository.findCurrentForUpdate(identity);
        // Release the unique current-version slot before inserting its replacement.
        // The identity row stays locked until this whole history transaction commits.
        LocalDateTime now = LocalDateTime.now();
        for (AgentSemanticFactEntity old : existing) old.setValidTo(now);
        factRepository.saveAllAndFlush(existing);

        AgentSemanticFactEntity entity = new AgentSemanticFactEntity();
        entity.setTenantId(fact.getTenantId());
        entity.setScopeType(scopeType);
        entity.setScopeId(fact.getScope().scopeId());
        entity.setSubject(fact.getSubject());
        entity.setPredicate(fact.getPredicate());
        entity.setObjectValue(fact.getObjectValue());
        entity.setConfidence(fact.getConfidence());
        entity.setSource(fact.getSource());
        entity.setSourceRef(fact.getSourceRef());

        entity = factRepository.save(entity);
        fact.setId(entity.getId());

        // 归档旧版本
        for (AgentSemanticFactEntity old : existing) {
            old.setSupersededBy(entity.getId());
            old.setValidTo(LocalDateTime.now());
            factRepository.save(old);
        }
    }

    @Override
    @Transactional
    public boolean removeFact(String tenantId, String scopeType, String scopeId, Long id) {
        Optional<AgentSemanticFactEntity> found =
                factRepository.findByIdAndTenantIdAndScopeTypeAndScopeId(id, tenantId,
                        AgentMemoryEntryEntity.ScopeType.valueOf(scopeType), scopeId);
        if (found.isEmpty() || found.get().getValidTo() != null
                || found.get().getSupersededBy() != null) {
            return false;
        }
        AgentSemanticFactEntity fact = found.get();
        assertOwnerWritable(fact.getTenantId(), fact.getScopeType(), fact.getScopeId());
        String identity = SemanticFactIdentity.key(fact.getTenantId(), fact.getScopeType().name(),
                fact.getScopeId(), fact.getSubject(), fact.getPredicate());
        factWriteLock.lock(identity);
        AgentSemanticFactEntity current = factRepository.findCurrentForUpdate(identity).stream()
                .filter(row -> Objects.equals(row.getId(), id)).findFirst().orElse(null);
        if (current == null) return false;
        fact = current;
        fact.setValidTo(LocalDateTime.now());
        factRepository.save(fact);
        return true;
    }

    @Override
    public List<SemanticFact> queryFacts(String tenantId, String scopeType, String scopeId, String subject) {
        List<AgentSemanticFactEntity> entities;
        if (subject != null) {
            entities = factRepository.findByTenantIdAndScopeTypeAndScopeIdAndSubject(
                tenantId, AgentMemoryEntryEntity.ScopeType.valueOf(scopeType), scopeId, subject);
        } else {
            entities = factRepository.findByTenantIdAndScopeTypeAndScopeId(
                tenantId, AgentMemoryEntryEntity.ScopeType.valueOf(scopeType), scopeId);
        }
        return entities.stream().map(this::toFactModel).collect(Collectors.toList());
    }

    // === 程序性记忆 ===

    @Override
    @Transactional
    public Procedure writeProcedure(Procedure procedure) {
        assertOwnerWritable(procedure.getTenantId(),
                AgentMemoryEntryEntity.ScopeType.valueOf(procedure.getScope().scopeType().name()),
                procedure.getScope().scopeId());
        // SOP 会以"可用方法"注入提示，是"持久化指令"最容易被忽视的一条路径
        requireSafeForPrompt(
                procedure.getName() + " " + procedure.getDescription(),
                null, "程序性记忆(SOP)");
        ProcedureUpsertService.Upserted upserted = procedureUpsertService.upsert(procedure);
        if (remote()) {
            try {
                cloudSync.push(upserted.entity().getId());
            } catch (RuntimeException e) {
                log.warn("SOP 已写入本地，同步到云端失败 id={}: {}", upserted.entity().getId(),
                        e.getMessage());
            }
            return toProcedureModel(procedureRepository.findById(upserted.entity().getId())
                    .orElse(upserted.entity()));
        }
        return toProcedureModel(upserted.entity());
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProcedurePromptInput> findForCurrentOwner(String query) {
        OwnerContext owner = OwnerContext.capture();
        if (owner.userId() == null || owner.tenantId() == null || owner.tenantId().isBlank()) {
            return List.of();
        }
        if (remote()) {
            cloudSync.pull();
        }
        String projectId = OwnerContext.currentProjectId();
        List<AgentProcedureEntity> candidates = new ArrayList<>(procedureRepository
                .findByTenantIdAndScopeTypeAndScopeIdAndStatus(owner.tenantId(),
                        AgentMemoryEntryEntity.ScopeType.USER, String.valueOf(owner.userId()),
                        AgentMemoryEntryEntity.Status.ACTIVE));
        if (projectId != null && !projectId.isBlank()) {
            candidates.addAll(procedureRepository.findByTenantIdAndScopeTypeAndScopeIdAndStatus(
                    owner.tenantId(), AgentMemoryEntryEntity.ScopeType.PROJECT, projectId,
                    AgentMemoryEntryEntity.Status.ACTIVE));
        }
        List<ProcedurePromptInput> stored = ProcedureRelevanceRanker.rank(candidates, query, 20).stream()
                .map(this::promptOf)
                .toList();
        return stored;
    }

    @Override
    public List<Procedure> queryProcedures(String tenantId, String scopeType, String scopeId, String name) {
        if (remote()) {
            cloudSync.pull();
        }
        List<AgentProcedureEntity> entities;
        if (name != null) {
            entities = procedureRepository.findByTenantIdAndScopeTypeAndScopeIdAndNameContainingAndStatus(
                tenantId, AgentMemoryEntryEntity.ScopeType.valueOf(scopeType), scopeId, name,
                AgentMemoryEntryEntity.Status.ACTIVE);
        } else {
            entities = procedureRepository.findByTenantIdAndScopeTypeAndScopeIdAndStatus(
                tenantId, AgentMemoryEntryEntity.ScopeType.valueOf(scopeType), scopeId,
                AgentMemoryEntryEntity.Status.ACTIVE);
        }
        return entities.stream().map(this::toProcedureModel).collect(Collectors.toList());
    }

    // === 情景记忆 ===

    @Override
    public List<Episode> recallEpisodes(String query, String tenantId, String projectId, int topK) {
        // 先用关键词搜索
        List<AgentEpisodeEntity> entities = episodeRepository.findByTenantIdAndTaskSummaryContaining(
            tenantId, query);

        return entities.stream()
            .limit(topK)
            .map(this::toEpisodeModel)
            .collect(Collectors.toList());
    }

    @Override
    public List<Episode> recallEpisodes(String query, String tenantId, String userId,
                                        String projectId, int topK) {
        List<AgentEpisodeEntity> entities = episodeRepository
                .findByTenantIdAndUserIdAndTaskSummaryContaining(tenantId, userId, query);
        return entities.stream()
                .filter(e -> projectId == null || Objects.equals(projectId, e.getProjectId()))
                .limit(Math.max(0, topK))
                .map(this::toEpisodeModel)
                .collect(Collectors.toList());
    }

    // === 生命周期 ===

    @Override
    public void consolidate(String sessionId) {
        consolidationService.consolidate(sessionId);
    }

    @Override
    public void consolidate(String tenantId, String sessionId) {
        consolidationService.consolidate(tenantId, sessionId);
    }

    @Override
    @Transactional
    public void forget(String tenantId) {
        MemoryTaskLock.guardCurrentTransaction();
        List<AgentMemoryEntryEntity> actives = entryRepository.findByTenantIdAndStatus(
            tenantId, AgentMemoryEntryEntity.Status.ACTIVE);

        int archived = 0, deleted = 0;
        for (AgentMemoryEntryEntity entity : actives) {
            MemoryEntry memory = toMemoryEntryModel(entity);
            MemoryStatus newStatus = forgettingPolicy.evaluate(memory);

            if (newStatus == MemoryStatus.ARCHIVED && entity.getStatus() != AgentMemoryEntryEntity.Status.ARCHIVED) {
                entity.setStatus(AgentMemoryEntryEntity.Status.ARCHIVED);
                entryRepository.save(entity);
                if (indexOutbox != null) {
                    indexOutbox.enqueueDelete(entity.getId());
                }
                archived++;
            } else if (newStatus == MemoryStatus.DELETED && entity.getStatus() != AgentMemoryEntryEntity.Status.DELETED) {
                entity.setStatus(AgentMemoryEntryEntity.Status.DELETED);
                entryRepository.save(entity);
                if (indexOutbox != null) {
                    indexOutbox.enqueueDelete(entity.getId());
                }
                deleted++;
            }
        }

        log.info("遗忘执行: tenantId={}, archived={}, deleted={}", tenantId, archived, deleted);
    }

    // === 统计 ===

    @Override
    public MemoryStats getStats(String tenantId, String scopeType, String scopeId) {
        MemoryStats stats = new MemoryStats();

        stats.setTotalMemories(entryRepository.countByTenantIdAndScopeTypeAndScopeId(
            tenantId,
            scopeType != null ? AgentMemoryEntryEntity.ScopeType.valueOf(scopeType) : AgentMemoryEntryEntity.ScopeType.TENANT,
            scopeId != null ? scopeId : tenantId));
        stats.setActiveMemories(entryRepository.countByTenantIdAndStatus(tenantId, AgentMemoryEntryEntity.Status.ACTIVE));
        stats.setArchivedMemories(entryRepository.countByTenantIdAndStatus(tenantId, AgentMemoryEntryEntity.Status.ARCHIVED));
        stats.setDeletedMemories(entryRepository.countByTenantIdAndStatus(tenantId, AgentMemoryEntryEntity.Status.DELETED));
        stats.setTotalEpisodes(episodeRepository.countByTenantId(tenantId));
        stats.setTotalFacts(factRepository.countByTenantId(tenantId));
        stats.setTotalProcedures(procedureRepository.countByTenantId(tenantId));
        stats.setTotalEvents(eventRepository.countByTenantId(tenantId));
        stats.setUnprocessedEvents(eventRepository.countByProcessedFalse());

        // 类型分布
        List<Object[]> typeCounts = entryRepository.countByType(tenantId);
        Map<MemoryType, Long> dist = new HashMap<>();
        for (Object[] row : typeCounts) {
            if (row[0] instanceof AgentMemoryEntryEntity.MemoryType type && row[1] instanceof Long count) {
                dist.put(MemoryType.valueOf(type.name()), count);
            }
        }
        stats.setTypeDistribution(dist);

        return stats;
    }

    // === 转换工具 ===

    private AgentMemoryEntryEntity toEntity(MemoryEntry entry) {
        AgentMemoryEntryEntity entity = new AgentMemoryEntryEntity();
        entity.setTenantId(entry.getTenantId());
        entity.setMemoryType(AgentMemoryEntryEntity.MemoryType.valueOf(entry.getMemoryType().name()));
        entity.setScopeType(AgentMemoryEntryEntity.ScopeType.valueOf(entry.getScope().scopeType().name()));
        entity.setScopeId(entry.getScope().scopeId());
        entity.setContent(entry.getContent());
        entity.setSummary(entry.getSummary());
        entity.setImportance(entry.getImportance());
        entity.setConfidence(entry.getConfidence());
        entity.setStatus(AgentMemoryEntryEntity.Status.valueOf(entry.getStatus().name()));
        entity.setSourceType(entry.getSourceType() != null ?
            AgentMemoryEntryEntity.SourceType.valueOf(entry.getSourceType().name()) : null);
        entity.setSourceId(entry.getSourceId());
        entity.setVersionNum(entry.getVersionNum());
        entity.setParentId(entry.getParentId());
        if (entry.getMetadata() != null) entity.setMetadataJson(writeJson(entry.getMetadata()));
        entity.setAccessCount(entry.getAccessCount());
        return entity;
    }

    private MemoryEntry toMemoryEntryModel(AgentMemoryEntryEntity entity) {
        MemoryEntry entry = new MemoryEntry();
        entry.setId(entity.getId());
        entry.setTenantId(entity.getTenantId());
        entry.setMemoryType(MemoryType.valueOf(entity.getMemoryType().name()));
        entry.setScope(new MemoryScope(entity.getTenantId(),
            MemoryScope.ScopeType.valueOf(entity.getScopeType().name()), entity.getScopeId()));
        entry.setContent(entity.getContent());
        entry.setSummary(entity.getSummary());
        entry.setImportance(entity.getImportance() != null ? entity.getImportance() : 0.5);
        entry.setConfidence(entity.getConfidence() != null ? entity.getConfidence() : 0.5);
        entry.setAccessCount(entity.getAccessCount() != null ? entity.getAccessCount() : 0);
        // 必须映射：RetentionForgettingPolicy 的 recency 因子读的就是这个值，
        // 漏掉它会让 recencyDecay 永远走「从未访问」分支（恒 0.5）。
        entry.setLastAccessedAt(entity.getLastAccessedAt() != null ?
            entity.getLastAccessedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : 0);
        entry.setStatus(MemoryStatus.valueOf(entity.getStatus().name()));
        entry.setVersionNum(entity.getVersionNum() != null ? entity.getVersionNum() : 1);
        if (entity.getSourceType() != null) entry.setSourceType(SourceType.valueOf(entity.getSourceType().name()));
        entry.setSourceId(entity.getSourceId());
        entry.setParentId(entity.getParentId());
        if (entity.getMetadataJson() != null) {
            try { entry.setMetadata(objectMapper.readValue(entity.getMetadataJson(), new TypeReference<>() {})); }
            catch (Exception ignored) { }
        }
        entry.setUpdatedAt(entity.getUpdatedAt() != null ?
                entity.getUpdatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : 0);
        entry.setCreatedAt(entity.getCreatedAt() != null ?
            entity.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : 0);
        return entry;
    }

    private Episode toEpisodeModel(AgentEpisodeEntity entity) {
        Episode ep = new Episode();
        ep.setId(entity.getId());
        ep.setTenantId(entity.getTenantId());
        ep.setUserId(entity.getUserId());
        ep.setProjectId(entity.getProjectId());
        ep.setSessionId(entity.getSessionId());
        ep.setTaskId(entity.getTaskId());
        ep.setTaskSummary(entity.getTaskSummary());
        ep.setOutcome(Episode.Outcome.valueOf(entity.getOutcome().name()));
        ep.setFailureCode(entity.getFailureCode());
        ep.setActions(parseJsonList(entity.getActionsJson()));
        ep.setObservations(parseJsonList(entity.getObservationsJson()));
        ep.setResolution(entity.getResolution());
        ep.setImportance(entity.getImportance() != null ? entity.getImportance() : 0.5);
        ep.setAccessCount(entity.getAccessCount() != null ? entity.getAccessCount() : 0);
        ep.setLastAccessedAt(entity.getLastAccessedAt() != null ?
            entity.getLastAccessedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : 0);
        ep.setCreatedAt(entity.getCreatedAt() != null ?
            entity.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : 0);
        return ep;
    }

    private SemanticFact toFactModel(AgentSemanticFactEntity entity) {
        SemanticFact fact = new SemanticFact();
        fact.setId(entity.getId());
        fact.setTenantId(entity.getTenantId());
        fact.setScope(new MemoryScope(entity.getTenantId(),
            MemoryScope.ScopeType.valueOf(entity.getScopeType().name()), entity.getScopeId()));
        fact.setSubject(entity.getSubject());
        fact.setPredicate(entity.getPredicate());
        fact.setObjectValue(entity.getObjectValue());
        fact.setConfidence(entity.getConfidence() != null ? entity.getConfidence() : 0.5);
        fact.setSource(entity.getSource());
        fact.setSourceRef(entity.getSourceRef());
        fact.setSupersededBy(entity.getSupersededBy());
        fact.setValidFrom(entity.getValidFrom() == null ? null :
                entity.getValidFrom().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        fact.setValidTo(entity.getValidTo() == null ? null :
                entity.getValidTo().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        fact.setCreatedAt(entity.getCreatedAt() == null ? 0 :
                entity.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        fact.setUpdatedAt(entity.getUpdatedAt() == null ? 0 :
                entity.getUpdatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        return fact;
    }

    private boolean remote() {
        return cloudSync != null;
    }

    private ProcedurePromptInput promptOf(AgentProcedureEntity procedure) {
        return new ProcedurePromptInput(procedure.getId(), procedure.getProcedureVersion(),
                procedure.getName(), procedure.getDescription(),
                parseJsonList(procedure.getPreconditionsJson()),
                parseJsonList(procedure.getStepsJson()),
                parseJsonList(procedure.getSuccessConditionsJson()));
    }

    private Procedure toProcedureModel(AgentProcedureEntity entity) {
        Procedure proc = new Procedure();
        proc.setId(entity.getId());
        proc.setVersion(entity.getProcedureVersion());
        proc.setTenantId(entity.getTenantId());
        proc.setScope(new MemoryScope(entity.getTenantId(),
            MemoryScope.ScopeType.valueOf(entity.getScopeType().name()), entity.getScopeId()));
        proc.setName(entity.getName());
        proc.setDescription(entity.getDescription());
        proc.setSteps(parseJsonList(entity.getStepsJson()));
        proc.setPreconditions(parseJsonList(entity.getPreconditionsJson()));
        proc.setSuccessConditions(parseJsonList(entity.getSuccessConditionsJson()));
        proc.setUsageCount(entity.getUsageCount() != null ? entity.getUsageCount() : 0);
        proc.setSuccessRate(entity.getSuccessRate() != null ? entity.getSuccessRate() : 0);
        proc.setAttemptCount(entity.getAttemptCount() != null ? entity.getAttemptCount() : 0L);
        proc.setSuccessCount(entity.getSuccessCount() != null ? entity.getSuccessCount() : 0L);
        proc.setImportance(entity.getImportance() != null ? entity.getImportance() : 0.5);
        if (entity.getStatus() != null) {
            proc.setStatus(MemoryStatus.valueOf(entity.getStatus().name()));
        }
        return proc;
    }

    private List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private String writeJson(Object obj) {
        if (obj == null) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
