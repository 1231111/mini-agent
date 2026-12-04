package com.miniagent.application;

import com.miniagent.agent.context.SessionHistoryVectorStore;
import com.miniagent.agent.planner.EvidenceSnapshotStore;
import com.miniagent.common.event.SessionEvictedEvent;
import com.miniagent.config.service.DatabaseConversationStore;
import com.miniagent.config.service.DatabaseConversationStore.Conversation;
import com.miniagent.config.service.DatabaseConversationStore.ConversationSummary;
import com.miniagent.config.service.AuthService;
import com.miniagent.config.service.DbSharedAskPersistence;
import com.miniagent.config.repository.ChatTaskRepository;
import com.miniagent.common.context.OwnerContext;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Objects;

/**
 * 会话 CRUD 管理（供 Controller 调用）。
 * 从 AgentChatApplicationService 提取而来。
 */
@Service
@Slf4j
public class ConversationService {

    @Autowired
    private DatabaseConversationStore conversationStore;
    @Autowired
    private DbSharedAskPersistence approvals;
    @Autowired
    private AuthService authService;
    @Autowired
    private ChatTaskRepository chatTasks;
    @Autowired(required = false)
    private SessionHistoryVectorStore sessionHistoryVectorStore;
    /**
     * 会话被清空/删除时广播 {@link SessionEvictedEvent}，让各处的会话级进程内状态一起回收。
     *
     * <p>为什么放在这一层：这里是"会话被永久丢弃"的唯一收口 —— 以前清理动作只写了
     * "删库 + 删向量"，而 {@code ChatMemoryConfig.memories}、压缩状态、任务作用域、
     * 执行租约、token 统计这些进程内副本没人通知。<b>消息窗口不清还有更直接的后果</b>：
     * {@code chatMemoryProvider} 取到已缓存的实例就直接返回，清空会话后接着聊，
     * 模型仍能看到被"清空"的历史，直到重启进程。</p>
     */
    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Transactional
    public void resetConversation(Long userId, String sessionId) {
        if (StringUtils.isNotBlank(sessionId)) {
            deleteOwnedConversation(userId, sessionId.trim());
        }
    }

    public List<ConversationSummary> listConversations(Long userId) {
        return conversationStore.list(userId);
    }

    public Conversation getConversation(String sessionId) {
        return conversationStore.get(sessionId);
    }

    public Conversation getConversationForUser(Long userId, String sessionId) {
        return conversationStore.getForUserBounded(userId, sessionId);
    }

    @Transactional
    public boolean deleteConversation(String sessionId) {
        OwnerContext owner = OwnerContext.capture();
        if (owner.userId() == null || StringUtils.isBlank(owner.tenantId())) return false;
        var user = authService.getUserById(owner.userId()).orElse(null);
        if (user == null || user.getTenantId() == null
                || !owner.tenantId().equals(user.getTenantId().toString())) return false;
        return deleteOwnedConversation(owner.userId(), sessionId);
    }

    @Transactional
    public boolean deleteConversationForUser(Long userId, String sessionId) {
        return deleteOwnedConversation(userId, sessionId);
    }

    private boolean deleteOwnedConversation(Long userId, String sessionId) {
        if (userId == null || StringUtils.isBlank(sessionId)) return false;
        String sid = sessionId.trim();
        var user = authService.getUserById(userId).orElse(null);
        if (user == null || user.getTenantId() == null) return false;
        OwnerContext owner = new OwnerContext(userId, user.getTenantId().toString());
        if (!approvals.eraseSession(sid, owner)) return false;
        chatTasks.softDeleteByUserIdAndSessionId(userId, sid);
        if (!conversationStore.deleteForUser(userId, sid))
            throw new IllegalStateException("SESSION_DELETION_CHANGED_AFTER_LOCK");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                deleteSessionEvidence(owner, sid);
                deleteSessionHistoryVectors(sid);
                evictSessionCaches(sid);
            }
        });
        return true;
    }

    private void deleteSessionEvidence(OwnerContext owner, String sessionId) {
        try { EvidenceSnapshotStore.deleteSession(owner, sessionId); }
        catch (RuntimeException failure) {
            log.warn("删除会话验收证据失败 sessionId={}: {}", sessionId, failure.getMessage());
        }
    }

    public boolean renameConversation(String sessionId, String newTitle) {
        return conversationStore.rename(sessionId, newTitle);
    }

    private void deleteSessionHistoryVectors(String sessionId) {
        if (sessionHistoryVectorStore != null && StringUtils.isNotBlank(sessionId)) {
            try {
                sessionHistoryVectorStore.deleteSession(sessionId.trim());
            } catch (Exception e) {
                log.warn("删除会话历史向量失败 sessionId={}: {}", sessionId, e.getMessage());
            }
        }
    }

    /**
     * 广播「会话已删除」，回收各处的会话级进程内状态。
     *
     * <p>失败只记日志、不打断删除本身：库已经删掉了，不能因为某个缓存没清干净就把
     * 一次成功的删除回滚成失败。</p>
     */
    private void evictSessionCaches(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            return;
        }
        try {
            eventPublisher.publishEvent(SessionEvictedEvent.deleted(sessionId.trim()));
        } catch (Exception e) {
            log.warn("回收会话进程内缓存失败 sessionId={}: {}", sessionId, e.getMessage());
        }
    }
}
