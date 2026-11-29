package com.miniagent.application;

import com.miniagent.agent.planner.*;
import com.miniagent.agent.scope.TaskScope;
import com.miniagent.agent.scope.TaskScopeRegistry;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.config.entity.AgentTaskRun;
import com.miniagent.config.entity.User;
import com.miniagent.config.repository.*;
import com.miniagent.config.service.TaskRunService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RestartGoalRecoveryTest {
    private final AgentTaskRunRepository runs = mock(AgentTaskRunRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ChatConversationRepository conversations = mock(ChatConversationRepository.class);
    private final TaskRunService runner = mock(TaskRunService.class);
    private final PlannerStateStore states = mock(PlannerStateStore.class);
    private final TaskScopeRegistry scopes = mock(TaskScopeRegistry.class);
    private final ConversationWorkspaceService workspaces = mock(ConversationWorkspaceService.class);
    private final AutonomousGoalService goals = mock(AutonomousGoalService.class);
    private RestartGoalRecovery recovery;
    private StateSnapshot snapshot;
    @BeforeEach void setup() {
        recovery = new RestartGoalRecovery(runs, users, conversations, runner, states, scopes, workspaces, goals);
        var run = new AgentTaskRun(); run.setId(9L); run.setUserId(1L); run.setSessionId("s");
        when(runs.findLatestInterruptedBefore(any(), any(), anyLong(), any())).thenReturn(List.of(run));
        var user = new User(); user.setId(1L); user.setTenantId(2L); user.setEnabled(true);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        when(conversations.existsByIdAndUserIdAndDeletedFalse("s", 1L)).thenReturn(true);
        var scope = new TaskScope("s", 3, 1, "restored");
        when(scopes.current("s")).thenReturn(scope);
        var node = new TaskNode("r", "Read sources", "research", List.of(), List.of(), List.of("facts"),
                TaskNodeStatus.PENDING, 50, DoneWhen.note(), "", "", 0, "");
        snapshot = new StateSnapshot(5, scope.scopeKey(), "e", new Goal("g", "Find facts", "", Map.of(), List.of(), List.of()),
                new TaskGraph(List.of(node)), Map.of(RecoveryBudget.ROUND_ID, "original-round"),
                Map.of(PlannerStateStore.ENV_WORKSPACE_ROOT, "original-project"), List.of(), 2);
        when(states.get("s")).thenReturn(Optional.of(snapshot));
        when(workspaces.effectiveRoot("s", 1L)).thenReturn(Path.of("workspace", "1"));
    }
    @Test void repairsRegistrationUnderOwnerWithoutResettingRecoveryRound() {
        doAnswer(call -> {
            assertThat(OwnerContext.currentUserId()).isEqualTo(1L);
            assertThat(OwnerContext.currentTenantId()).isEqualTo("2");
            return null;
        }).when(goals).recoverInterrupted(eq(1L), eq("2"), eq("s"), eq(3L), eq("original-round"), anyString(), eq(snapshot));
        recovery.recover();
        verify(goals).recoverInterrupted(eq(1L), eq("2"), eq("s"), eq(3L), eq("original-round"), anyString(), eq(snapshot));
        assertThat(OwnerContext.currentUserId()).isNull();
        assertThat(OwnerContext.currentTenantId()).isNull();
    }
    @Test void doesNotRecoverForeignConversationOrAnAlreadyRunningSession() {
        when(conversations.existsByIdAndUserIdAndDeletedFalse("s", 1L)).thenReturn(false);
        recovery.recover(); verifyNoInteractions(goals);
        when(conversations.existsByIdAndUserIdAndDeletedFalse("s", 1L)).thenReturn(true);
        when(runner.isRunning("s")).thenReturn(true);
        recovery.recover(); verifyNoInteractions(goals);
    }
    @Test void refusesDifferentTaskScopeAndMissingPersistedRound() {
        when(scopes.current("s")).thenReturn(new TaskScope("s", 4, 1, "new"));
        recovery.recover(); verifyNoInteractions(goals);
        when(scopes.current("s")).thenReturn(new TaskScope("s", 3, 1, "restored"));
        when(states.get("s")).thenReturn(Optional.of(snapshot.withExecution(Map.of())));
        recovery.recover(); verifyNoInteractions(goals);
    }
    @Test void movesPastFullFirstPageInsteadOfStarvingOlderInterruptedRuns() {
        var firstPage = new ArrayList<AgentTaskRun>();
        for (long id = 200; id > 100; id--) {
            var row = new AgentTaskRun(); row.setId(id); row.setUserId(1L); row.setSessionId("s");
            firstPage.add(row);
        }
        when(runs.findLatestInterruptedBefore(any(), any(), eq(Long.MAX_VALUE), any())).thenReturn(firstPage);
        when(runs.findLatestInterruptedBefore(any(), any(), eq(101L), any())).thenReturn(List.of());
        recovery.recover(); recovery.recover();
        verify(runs).findLatestInterruptedBefore(any(), any(), eq(101L), any());
        recovery.recover();
        verify(runs, times(2)).findLatestInterruptedBefore(any(), any(), eq(Long.MAX_VALUE), any());
    }
}
