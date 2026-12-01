package com.miniagent.agent.execution;

import com.miniagent.agent.tool.ToolDescriptor;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolSideEffect;
import com.miniagent.agent.tool.ToolExecutionDeadline;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Per-invocation preparation and handler deadline. Approval and resource-lock waits are separate. */
public final class ToolInvocationBudget {
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();
    private final long timeoutSeconds;
    private ScheduledFuture<?> deadline;
    private Thread handler;
    private boolean active;
    private boolean expired;
    private ToolExecutionDeadline.Deadline operationDeadline;

    public ToolInvocationBudget(long timeoutSeconds) {
        this.timeoutSeconds = Math.max(1L, timeoutSeconds);
    }

    public long timeoutSeconds() { return timeoutSeconds; }

    /** Called once on the executing thread after admission and locking, before any preparation. */
    public synchronized void start() {
        if (active || deadline != null) throw new IllegalStateException("Tool invocation budget already started");
        handler = Thread.currentThread();
        active = true;
        operationDeadline = ToolExecutionDeadline.after(timeoutSeconds, TimeUnit.SECONDS);
        deadline = DEADLINES.schedule(this::expire, timeoutSeconds, TimeUnit.SECONDS);
    }

    public synchronized ToolExecutionDeadline.Deadline deadline() {
        if (operationDeadline == null) throw new IllegalStateException("Tool invocation budget not started");
        return operationDeadline;
    }

    public synchronized void finish() {
        expired();
        active = false;
        handler = null;
        if (deadline != null) deadline.cancel(false);
    }

    public synchronized boolean expired() {
        if (active && !expired && operationDeadline != null) {
            try { operationDeadline.timeoutMillis(0); }
            catch (ToolExecutionDeadline.Expired elapsed) { expire(); }
        }
        return expired;
    }

    /** The loop and journal must report the same contract when this deadline fires. */
    public ToolResult timeoutResult(ToolDescriptor descriptor) {
        return timeoutResult(descriptor, timeoutSeconds);
    }

    /** Only the pipeline's fenced pre-dispatch boundary may assert this. */
    public ToolResult timeoutResult(ToolDescriptor descriptor, boolean handlerStarted) {
        return handlerStarted ? timeoutResult(descriptor)
                : ToolResult.failure(ToolErrorCode.TIMEOUT,
                        "工具准备超时（" + timeoutSeconds + "s），未派发执行", true);
    }

    public static ToolResult timeoutResult(ToolDescriptor descriptor, long timeoutSeconds) {
        String message = "工具执行超时（" + timeoutSeconds + "s）";
        // A handler deadline says nothing about whether a submitted write took
        // effect. VERIFY/RESUME are recovery instructions, not proof that retry
        // is safe; their timeout must still stop automatic action dispatch.
        if (descriptor.sideEffect() != ToolSideEffect.READ_ONLY) {
            return ToolResult.unknown(message + descriptor.recoveryHint(), null);
        }
        return switch (descriptor.timeoutRecovery()) {
            case AWAIT_USER -> ToolResult.failure(ToolErrorCode.CANCELLED,
                    "等待用户回答已结束，请根据用户下一条消息继续", false);
            case ABORT -> ToolResult.unknown(message + descriptor.recoveryHint(), null);
            default -> ToolResult.failure(ToolErrorCode.TIMEOUT,
                    message + descriptor.recoveryHint(), true);
        };
    }

    private synchronized void expire() {
        if (!active) return;
        expired = true;
        handler.interrupt();
    }

    private static ScheduledThreadPoolExecutor deadlines() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "tool-handler-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
