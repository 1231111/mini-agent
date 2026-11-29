package com.miniagent.application;

import com.miniagent.agent.planner.*;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.common.RunStatus;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AutonomousGoalServiceTest {
    private final GoalQueue queue = mock(GoalQueue.class);
    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
    private final AutonomousGoalService service = new AutonomousGoalService(queue, goal -> {
        throw new AssertionError("registration must not dispatch a task");
    }, Runnable::run, clock);

    @Test void restartPreservesRoundAndExistingQueueNeverReplenishesBudgets() {
        var snapshot = snapshot(TaskNodeStatus.PENDING, "research");
        service.recoverInterrupted(1, "tenant", "s", 3, "old-round", "workspace", snapshot);
        var row = org.mockito.ArgumentCaptor.forClass(GoalQueue.Goal.class);
        verify(queue).register(row.capture(), eq(1000L));
        assertThat(row.getValue().state()).isEqualTo(GoalQueue.State.QUEUED);
        assertThat(row.getValue().roundId()).isEqualTo("old-round");
        when(queue.get(row.getValue().id())).thenReturn(Optional.of(row.getValue()));
        clearInvocations(queue);
        service.recoverInterrupted(1, "tenant", "s", 3, "another-round", "workspace", snapshot);
        verify(queue, never()).register(any(), anyLong());
    }
    @Test void unknownOrInFlightActionsRequireHumanReconciliation() {
        for (var state : List.of(TaskNodeStatus.RUNNING, TaskNodeStatus.OUTCOME_UNKNOWN, TaskNodeStatus.AWAITING_CONFIRM)) {
            assertThat(AutonomousGoalService.canWake(RunStatus.FAILURE, "PROCESS_RESTARTED", snapshot(state, "research"))).isFalse();
        }
        assertThat(AutonomousGoalService.canWake(RunStatus.FAILURE, "PROCESS_RESTARTED", snapshot(TaskNodeStatus.PENDING, "file_write"))).isFalse();
        assertThat(AutonomousGoalService.canWake(RunStatus.FAILURE, "PROCESS_RESTARTED", snapshot(TaskNodeStatus.PENDING, "research"))).isTrue();
    }
    @Test void unavailableClaimStoreDoesNotLeakAllWorkerPermits() {
        var goal = new GoalQueue.Goal("g", 1, "t", "s", 3, "e", "r", "read", "workspace",
                GoalQueue.State.QUEUED, "retry", 0, 90000, 0, 0, "hash", null, 0, 0);
        when(queue.due(anyLong(), anyInt())).thenReturn(List.of(goal));
        when(queue.claim(any(), anyLong(), anyLong(), anyInt())).thenThrow(new IllegalStateException("database unavailable"));
        service.tick(); service.tick(); service.tick();
        verify(queue, times(3)).claim(any(), anyLong(), anyLong(), anyInt());
    }
    private StateSnapshot snapshot(TaskNodeStatus status, String capability) {
        var node = new TaskNode("r", "Read facts", capability, List.of(), List.of(), List.of("facts"), status,
                50, DoneWhen.note(), "", "", 0, "");
        return new StateSnapshot(5, "s#3", "e", new Goal("g", "Read facts", "", Map.of(), List.of(), List.of()),
                new TaskGraph(List.of(node)), Map.of(RecoveryBudget.ROUND_ID, "old-round"), Map.of(), List.of(), 2);
    }
}
