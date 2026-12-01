package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import java.util.function.Consumer;

/** Trusted journal callback bound by the invocation pipeline, inaccessible to tool arguments. */
public final class SandboxDispatchContext {
    private static final ThreadLocal<Consumer<SandboxExecutionRequest>> CURRENT = new ThreadLocal<>();
    private SandboxDispatchContext() { }
    @FunctionalInterface public interface Scope extends AutoCloseable { @Override void close(); }
    public static Scope bind(Consumer<SandboxExecutionRequest> callback) {
        var previous = CURRENT.get();
        if (callback == null) CURRENT.remove(); else CURRENT.set(callback);
        return () -> { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); };
    }
    public static void beforeDispatch(SandboxExecutionRequest request) {
        var callback = CURRENT.get();
        if (callback == null) throw new IllegalStateException("SANDBOX_DURABLE_CORRELATION_REQUIRED");
        callback.accept(request);
    }
}
