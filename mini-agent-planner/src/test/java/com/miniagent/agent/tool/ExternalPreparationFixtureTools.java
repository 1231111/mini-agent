package com.miniagent.agent.tool;

import com.miniagent.agent.tool.impl.WriteFileParams;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Protocol fixture only: no browser or external service is contacted. */
public final class ExternalPreparationFixtureTools {
    private ExternalPreparationFixtureTools() { }

    public static final class State {
        public boolean blockBefore;
        public boolean blockAfter;
        public boolean failAfter;
        public final CountDownLatch before = new CountDownLatch(1);
        public final CountDownLatch after = new CountDownLatch(1);
        public final CountDownLatch release = new CountDownLatch(1);
        public final AtomicInteger externalCalls = new AtomicInteger();
    }

    public static void register(ToolRegistry registry, State state) {
        registry.registerPreparedEffect("browser_screenshot", "external preparation fixture", WriteFileParams.class,
                (params, context) -> PreparedDocumentEffectSupport.prepare(context, params.getPath(), false, original -> {
                    state.before.countDown();
                    if (state.blockBefore) await(state.release);
                    context.beginExternalPreparation();
                    state.externalCalls.incrementAndGet();
                    state.after.countDown();
                    if (state.blockAfter) await(state.release);
                    if (state.failAfter) throw new IllegalStateException("external preparation failed");
                    return "artifact".getBytes(StandardCharsets.UTF_8);
                }));
    }

    private static void await(CountDownLatch latch) {
        for (;;) {
            try { latch.await(); return; }
            catch (InterruptedException ignored) { /* emulate uncooperative provider */ }
        }
    }
}
