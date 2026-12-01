package com.miniagent.application;

import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.planner.DoneWhen;
import com.miniagent.agent.planner.Goal;
import com.miniagent.agent.planner.StateSnapshot;
import com.miniagent.agent.planner.TaskGraph;
import com.miniagent.agent.planner.TaskNode;
import com.miniagent.agent.planner.TaskNodeStatus;
import com.miniagent.common.RunStatus;
import com.miniagent.config.service.TaskRunService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The authenticated cancel endpoint must revoke durable continuations and active run tokens. */
class AgentChatContinuationCancellationTest {
    private static final long NOW = 100_000;
    private static final long USER = 7;
    private static final String SESSION = "cancel-session";
    private static final StateSnapshot SNAPSHOT = snapshot();

    @Test void cancelRevokesQueuedContinuationEvenWhenNoTaskRunTokenExists() {
        Fixture f = new Fixture(GoalQueue.State.QUEUED, Optional.empty());

        f.chats.cancel(USER, SESSION);
        f.goals.tick();

        assertThat(f.queue.row.state()).isEqualTo(GoalQueue.State.CANCELLED);
        assertThat(f.runnerCalls).hasValue(0);
        verify(f.runs).activeRunToken(SESSION);
        verify(f.control, never()).cancel(eq(SESSION), anyString());
    }

    @Test void cancelWinsWhenGoalWasClaimedButItsWorkerHasNotStarted() {
        Fixture f = new Fixture(GoalQueue.State.QUEUED, Optional.empty());
        f.goals.tick();
        assertThat(f.queue.row.state()).isEqualTo(GoalQueue.State.CLAIMED);
        Runnable scheduledButNotStarted = f.scheduled.get();
        assertThat(scheduledButNotStarted).isNotNull();

        f.chats.cancel(USER, SESSION);
        scheduledButNotStarted.run(); // execute() must fail its initial claim renewal
        f.goals.tick();

        assertThat(f.queue.row.state()).isEqualTo(GoalQueue.State.CANCELLED);
        assertThat(f.runnerCalls).hasValue(0);
        verify(f.control, never()).cancel(eq(SESSION), anyString());
    }

    @Test void cancelRevokesQueuedGoalAndStopsTheActiveTaskRunThroughBothAuthorities() {
        Fixture f = new Fixture(GoalQueue.State.QUEUED, Optional.of("active-run-fence"));

        f.chats.cancel(USER, SESSION);

        assertThat(f.queue.row.state()).isEqualTo(GoalQueue.State.CANCELLED);
        verify(f.control).cancel(SESSION, "active-run-fence");
        verify(f.runs).activeRunToken(SESSION);
    }

    @Test void taskRunCancellationIsStillAttemptedWhenQueueRevocationFails() {
        Fixture f = new Fixture(GoalQueue.State.QUEUED, Optional.of("active-run-fence"));
        doThrow(new IllegalStateException("queue unavailable"))
                .when(f.queue).cancel(USER, SESSION, NOW);

        assertThatThrownBy(() -> f.chats.cancel(USER, SESSION))
                .isInstanceOf(IllegalStateException.class).hasMessage("queue unavailable");

        verify(f.control).cancel(SESSION, "active-run-fence");
    }

    @Test void queueFailureIsReportedWhenItIsTheOnlyCancellationAuthority() {
        Fixture f = new Fixture(GoalQueue.State.QUEUED, Optional.empty());
        doThrow(new IllegalStateException("queue unavailable"))
                .when(f.queue).cancel(USER, SESSION, NOW);

        assertThatThrownBy(() -> f.chats.cancel(USER, SESSION))
                .isInstanceOf(IllegalStateException.class).hasMessage("queue unavailable");

        verify(f.runs).activeRunToken(SESSION);
        verify(f.control, never()).cancel(eq(SESSION), anyString());
    }

    private static StateSnapshot snapshot() {
        TaskNode node = new TaskNode("read", "Read current state", "research", List.of(), List.of(),
                List.of("facts"), TaskNodeStatus.PENDING, 50, DoneWhen.note(), "read_file", "", 0, "");
        return new StateSnapshot(1, SESSION, "execution", new Goal("goal", "Read current state", "", Map.of(),
                List.of(), List.of()), new TaskGraph(List.of(node)), Map.of(), Map.of(), List.of(), 0);
    }

    private static GoalQueue.Goal goal(GoalQueue.State state) {
        return new GoalQueue.Goal("durable-goal", USER, "tenant-3", SESSION, 0, "execution", "round",
                "Read current state", Path.of("workspace").toAbsolutePath().toString(), state, "retry",
                NOW, NOW + 60_000, 0, 0, AutonomousGoalService.progress(SNAPSHOT), null, 0, 1);
    }

    private static final class Fixture {
        final FakeGoalQueue queue;
        final AutonomousGoalService goals;
        final AgentChatApplicationService chats = new AgentChatApplicationService();
        final TaskRunService runs = mock(TaskRunService.class);
        final ExecutionControl control = mock(ExecutionControl.class);
        final AtomicReference<Runnable> scheduled = new AtomicReference<>();
        final AtomicInteger runnerCalls = new AtomicInteger();

        Fixture(GoalQueue.State initialState, Optional<String> activeToken) {
            queue = spy(new FakeGoalQueue(goal(initialState)));
            when(runs.activeRunToken(SESSION)).thenReturn(activeToken);
            goals = new AutonomousGoalService(queue, unused -> {
                runnerCalls.incrementAndGet();
                return new AutonomousGoalService.Outcome(RunStatus.SUCCESS, "done", SNAPSHOT);
            }, scheduled::set, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
            ReflectionTestUtils.setField(chats, "autonomousGoalService", goals);
            ReflectionTestUtils.setField(chats, "taskRunService", runs);
            ReflectionTestUtils.setField(chats, "executionControl", control);
        }
    }

    /** Small deterministic queue model for the SQL claim/cancel row-version race. */
    private static final class FakeGoalQueue extends GoalQueue {
        private GoalQueue.Goal row;
        FakeGoalQueue(GoalQueue.Goal row) {
            super(mock(JdbcTemplate.class), mock(PlatformTransactionManager.class));
            this.row = row;
        }

        @Override public synchronized List<GoalQueue.Goal> due(long now, int limit) {
            boolean due = row.state() == GoalQueue.State.QUEUED && row.nextWakeup() <= now
                    || row.state() == GoalQueue.State.CLAIMED && row.leaseUntil() <= now;
            return due ? List.of(row) : List.of();
        }

        @Override public synchronized Optional<GoalQueue.Goal> claim(GoalQueue.Goal expected, long now, long leaseMillis,
                                                                      int maximumAttempts) {
            if (row.version() != expected.version() || row.state() != GoalQueue.State.QUEUED
                    || row.nextWakeup() > now || row.deadline() <= now) return Optional.empty();
            row = new GoalQueue.Goal(row.id(), row.userId(), row.tenantId(), row.sessionId(), row.taskId(), row.executionId(),
                    row.roundId(), row.objective(), row.workspaceRoot(), GoalQueue.State.CLAIMED, row.reason(),
                    row.nextWakeup(), row.deadline(), row.attempts() + 1, row.noProgress(), row.progressHash(),
                    "claimed-fence", now + leaseMillis, row.version() + 1);
            return Optional.of(row);
        }

        @Override public synchronized boolean renew(GoalQueue.Goal claim, long now, long leaseMillis) {
            return row.state() == GoalQueue.State.CLAIMED && claim.leaseToken() != null
                    && claim.leaseToken().equals(row.leaseToken()) && row.leaseUntil() > now
                    && row.deadline() > now;
        }

        @Override public synchronized boolean finish(GoalQueue.Goal claim, GoalQueue.State state, String reason, String hash,
                                                       int noProgress, long nextWake, long now) {
            if (!renew(claim, now, 1)) return false;
            row = new GoalQueue.Goal(row.id(), row.userId(), row.tenantId(), row.sessionId(), row.taskId(), row.executionId(),
                    row.roundId(), row.objective(), row.workspaceRoot(), state, reason, nextWake, row.deadline(),
                    row.attempts(), noProgress, hash, null, 0, row.version() + 1);
            return true;
        }

        @Override public synchronized void cancel(long user, String session, long now) {
            if (row.userId() != user || !row.sessionId().equals(session)
                    || row.state() == GoalQueue.State.COMPLETED || row.state() == GoalQueue.State.CANCELLED
                    || row.state() == GoalQueue.State.SUPERSEDED) return;
            row = new GoalQueue.Goal(row.id(), row.userId(), row.tenantId(), row.sessionId(), row.taskId(), row.executionId(),
                    row.roundId(), row.objective(), row.workspaceRoot(), GoalQueue.State.CANCELLED, "USER_CANCELLED",
                    row.nextWakeup(), row.deadline(), row.attempts(), row.noProgress(), row.progressHash(),
                    null, 0, row.version() + 1);
        }
    }
}
