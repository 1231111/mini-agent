package com.miniagent.application;

import com.miniagent.agent.planner.PlannerStateStore;
import com.miniagent.agent.planner.RecoveryBudget;
import com.miniagent.agent.scope.TaskScopeRegistry;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.config.entity.AgentTaskRun;
import com.miniagent.config.repository.AgentTaskRunRepository;
import com.miniagent.config.repository.ChatConversationRepository;
import com.miniagent.config.repository.UserRepository;
import com.miniagent.config.service.TaskRunService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.LocalDateTime;
import java.util.Objects;

/** Repairs a process crash between persisting the DAG and registering its continuation. */
@Component
public class RestartGoalRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(RestartGoalRecovery.class);
    private final AgentTaskRunRepository runs;
    private final UserRepository users;
    private final ChatConversationRepository conversations;
    private final TaskRunService runService;
    private final PlannerStateStore states;
    private final TaskScopeRegistry scopes;
    private final ConversationWorkspaceService workspaces;
    private final AutonomousGoalService goals;
    @Value("${agent.goals.restart-lookback-ms:900000}") private long lookbackMillis = 900_000;
    private long beforeRunId = Long.MAX_VALUE;

    public RestartGoalRecovery(AgentTaskRunRepository runs, UserRepository users,
            ChatConversationRepository conversations, TaskRunService runService, PlannerStateStore states,
            TaskScopeRegistry scopes, ConversationWorkspaceService workspaces, AutonomousGoalService goals) {
        this.runs=runs; this.users=users; this.conversations=conversations; this.runService=runService;
        this.states=states; this.scopes=scopes; this.workspaces=workspaces; this.goals=goals;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() { recover(); }

    @Scheduled(fixedDelayString = "${agent.goals.restart-scan-ms:60000}")
    public synchronized void recover() {
        long window = Math.max(1000, Math.min(3_600_000, lookbackMillis));
        var recent = runs.findLatestInterruptedBefore(AgentTaskRun.Status.INTERRUPTED,
                LocalDateTime.now().minusNanos(window * 1_000_000), beforeRunId, PageRequest.of(0, 100));
        // Keep moving past rows which were already repaired; a full first page must not starve older runs.
        beforeRunId = recent.size() < 100 ? Long.MAX_VALUE : recent.get(recent.size() - 1).getId();
        for (var run : recent) {
            try {
                var user = users.findById(run.getUserId()).filter(u -> u.isEnabled() && u.getTenantId() != null)
                        .orElse(null);
                if (user == null || runService.isRunning(run.getSessionId())
                        || !conversations.existsByIdAndUserIdAndDeletedFalse(run.getSessionId(), user.getId())) continue;
                try (var owner = OwnerContext.bind(new OwnerContext(user.getId(), user.getTenantId().toString()))) {
                    var scope = scopes.current(run.getSessionId());
                    var snapshot = states.get(run.getSessionId()).orElse(null);
                    if (snapshot == null || scope == null || !scope.scopeKey().equals(snapshot.sessionId())) continue;
                    String round = Objects.toString(snapshot.execution().get(RecoveryBudget.ROUND_ID), "");
                    if (round.isBlank()) continue;
                    String pinnedWorkspace = Objects.toString(snapshot.environment().get(PlannerStateStore.ENV_WORKSPACE_ROOT), "");
                    goals.recoverInterrupted(user.getId(), user.getTenantId().toString(), run.getSessionId(),
                            scope.taskId(), round, pinnedWorkspace, snapshot);
                }
            } catch (RuntimeException unavailable) {
                LOG.warn("Interrupted goal registration deferred run={}", run.getId(), unavailable);
            }
        }
    }
}
