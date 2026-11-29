package com.miniagent.config.service;

import com.miniagent.config.entity.AgentTaskRun;
import com.miniagent.config.repository.AgentTaskRunRepository;
import com.miniagent.replica.RedisTaskConcurrency;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TaskRunOrphanReaperTest {
    private final AgentTaskRunRepository repository = mock(AgentTaskRunRepository.class);
    private final RedisTaskConcurrency concurrency = mock(RedisTaskConcurrency.class);
    private TaskRunService service;

    @BeforeEach
    void setUp() {
        service = new TaskRunService();
        ReflectionTestUtils.setField(service, "repository", repository);
        ReflectionTestUtils.setField(service, "taskConcurrency", concurrency);
        ReflectionTestUtils.setField(service, "orphanReapPageSize", 100);
        ReflectionTestUtils.setField(service, "orphanReapMaxPages", 4);
        when(concurrency.inspectSessionLease(any())).thenReturn(RedisTaskConcurrency.SessionLeaseState.ABSENT);
        when(repository.finishIfRunning(anyLong(), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), anyString())).thenReturn(1);
    }

    @Test
    void startupWithLiveLeaseLeavesRunRunningAndLaterExpiryReapsIt() {
        AgentTaskRun run = running(7L, "session");
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), anyLong(), any(Pageable.class)))
                .thenReturn(List.of(run));
        when(concurrency.inspectSessionLease("session"))
                .thenReturn(RedisTaskConcurrency.SessionLeaseState.PRESENT,
                        RedisTaskConcurrency.SessionLeaseState.ABSENT);

        service.recoverOrphanedRuns();
        verify(repository, never()).finishIfRunning(anyLong(), any(), any(), any(), anyString());

        service.recoverOrphanedRuns();
        verify(repository).finishIfRunning(eq(7L), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), contains("lease expired"));
    }

    @Test
    void unknownRedisLeaseFailsClosedAndDoesNotInterruptRun() {
        AgentTaskRun run = running(8L, "redis-unavailable");
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), anyLong(), any(Pageable.class)))
                .thenReturn(List.of(run), List.of());
        when(concurrency.inspectSessionLease("redis-unavailable"))
                .thenReturn(RedisTaskConcurrency.SessionLeaseState.UNKNOWN);

        service.recoverOrphanedRuns();

        verify(repository, never()).finishIfRunning(anyLong(), any(), any(), any(), anyString());
    }

    @Test
    void scansPastFirstHundredRunningRowsWithKeysetCursor() {
        List<AgentTaskRun> rows = new ArrayList<>();
        for (long id = 1; id <= 101; id++) rows.add(running(id, "s-" + id));
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), anyLong(), any(Pageable.class)))
                .thenAnswer(invocation -> {
                    long after = invocation.getArgument(1, Long.class);
                    return rows.stream().filter(run -> run.getId() > after).limit(100).toList();
                });

        service.recoverOrphanedRuns();

        verify(repository, times(101)).finishIfRunning(anyLong(), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), anyString());
        var cursor = org.mockito.ArgumentCaptor.forClass(Long.class);
        verify(repository, atLeast(2)).findStatusAfter(eq(AgentTaskRun.Status.RUNNING), cursor.capture(), any(Pageable.class));
        assertThat(cursor.getAllValues()).contains(0L, 100L);
    }

    @Test
    void boundedSweepContinuesPastLiveFirstPageOnNextTick() {
        ReflectionTestUtils.setField(service, "orphanReapMaxPages", 1);
        List<AgentTaskRun> livePage = new ArrayList<>();
        for (long id = 1; id <= 100; id++) livePage.add(running(id, "live-" + id));
        AgentTaskRun orphan = running(101L, "orphan");
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), eq(0L), any(Pageable.class)))
                .thenReturn(livePage);
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), eq(100L), any(Pageable.class)))
                .thenReturn(List.of(orphan));
        when(concurrency.inspectSessionLease(startsWith("live-")))
                .thenReturn(RedisTaskConcurrency.SessionLeaseState.PRESENT);

        service.recoverOrphanedRuns();
        verify(repository, never()).finishIfRunning(anyLong(), any(), any(), any(), anyString());
        service.recoverOrphanedRuns();

        verify(repository).finishIfRunning(eq(101L), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), anyString());
        verify(repository, times(2)).findStatusAfter(any(), anyLong(), any(Pageable.class));
    }

    @Test
    void leaseObservationFailureDoesNotInterruptThatRunOrPreventOtherOrphans() {
        AgentTaskRun unknown = running(1L, "unknown");
        AgentTaskRun orphan = running(2L, "orphan");
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), anyLong(), any(Pageable.class)))
                .thenReturn(List.of(unknown, orphan));
        when(concurrency.inspectSessionLease("unknown")).thenThrow(new IllegalStateException("Redis unavailable"));

        service.recoverOrphanedRuns();

        verify(repository, never()).finishIfRunning(eq(1L), any(), any(), any(), anyString());
        verify(repository).finishIfRunning(eq(2L), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), anyString());
    }

    @Test
    void databaseScanFailureRetriesFromSameCursorOnNextTick() {
        AgentTaskRun orphan = running(1L, "orphan");
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), eq(0L), any(Pageable.class)))
                .thenThrow(new IllegalStateException("database unavailable")).thenReturn(List.of(orphan));

        service.recoverOrphanedRuns();
        service.recoverOrphanedRuns();

        verify(repository, times(2)).findStatusAfter(eq(AgentTaskRun.Status.RUNNING), eq(0L), any(Pageable.class));
        verify(repository).finishIfRunning(eq(1L), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void localWorkerRemainsRunningUntilItsLocalAuthorityIsReleased() {
        ReflectionTestUtils.setField(service, "taskConcurrency", null);
        var locks = (java.util.concurrent.ConcurrentHashMap<String, String>) ReflectionTestUtils.getField(service, "localSessionLocks");
        locks.put("local-session", "current-owner");
        AgentTaskRun local = running(4L, "local-session");
        local.setStartedAt(java.time.LocalDateTime.now().minusDays(2));
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), anyLong(), any(Pageable.class)))
                .thenReturn(List.of(local));

        service.recoverOrphanedRuns();
        verify(repository, never()).finishIfRunning(anyLong(), any(), any(), any(), anyString());
        locks.remove("local-session", "current-owner");
        service.recoverOrphanedRuns();

        verify(repository).finishIfRunning(eq(4L), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), anyString());
    }

    @Test
    void competingTerminalTransitionCannotBeOverwrittenOrCountedTwice() {
        TaskRunMetrics metrics = mock(TaskRunMetrics.class);
        ReflectionTestUtils.setField(service, "taskRunMetrics", metrics);
        AgentTaskRun stale = running(5L, "completed-meanwhile");
        when(repository.findStatusAfter(eq(AgentTaskRun.Status.RUNNING), anyLong(), any(Pageable.class)))
                .thenReturn(List.of(stale));
        when(repository.finishIfRunning(eq(5L), eq(AgentTaskRun.Status.RUNNING),
                eq(AgentTaskRun.Status.INTERRUPTED), any(), anyString())).thenReturn(0);

        service.recoverOrphanedRuns();

        verifyNoInteractions(metrics);
        verify(repository, never()).save(any());
    }

    private static AgentTaskRun running(long id, String session) {
        AgentTaskRun run = new AgentTaskRun();
        run.setId(id);
        run.setUserId(1L);
        run.setSessionId(session);
        run.setStatus(AgentTaskRun.Status.RUNNING);
        return run;
    }
}
