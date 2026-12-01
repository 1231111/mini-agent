package com.miniagent.agent.sandbox.managed;

import java.util.Objects;
import java.util.UUID;

/** Trusted planner identity for one sandbox dispatch; never populated from tool arguments. */
public final class SandboxInvocationContext {
    public record Invocation(UUID executionId, UUID actionId) {
        public Invocation {
            Objects.requireNonNull(executionId, "execution id");
            Objects.requireNonNull(actionId, "action id");
        }
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable { @Override void close(); }

    private static final ThreadLocal<Invocation> CURRENT = new ThreadLocal<>();
    private SandboxInvocationContext() { }

    public static Invocation current() { return CURRENT.get(); }

    public static Scope bind(Invocation invocation) {
        Invocation previous = CURRENT.get();
        if (invocation == null) CURRENT.remove(); else CURRENT.set(invocation);
        return () -> { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); };
    }
}
