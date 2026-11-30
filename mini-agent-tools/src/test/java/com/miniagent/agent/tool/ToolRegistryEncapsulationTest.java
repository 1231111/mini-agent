package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.tool.impl.WriteFileParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolRegistryEncapsulationTest {
    @TempDir Path root;

    @Test void registrationFreezesNestedSchemaAndExposesDescriptorsOnly() {
        List<String> allowed = new ArrayList<>(List.of("safe"));
        Map<String, Object> field = new HashMap<>();
        field.put("type", "string");
        field.put("enum", allowed);
        Map<String, Object> schema = new HashMap<>();
        schema.put("value", field);
        AtomicInteger calls = new AtomicInteger();
        Tool original = Tool.builder().name("frozen").description("fixture").parameters(schema)
                .resultHandler(raw -> { calls.incrementAndGet(); return ToolResult.success("ok"); }).build();
        ToolRegistry registry = new ToolRegistry();
        registry.register(original);

        allowed.add("unsafe");
        field.put("type", "integer");
        schema.clear();
        assertThat(registry.executeResult("frozen", "{\"value\":\"safe\"}").isSuccess()).isTrue();
        assertThat(registry.executeResult("frozen", "{\"value\":\"unsafe\"}").isSuccess()).isFalse();
        assertThat(calls).hasValue(1);
        assertThat(registry.getAllTools()).singleElement().isInstanceOf(ToolDescriptor.class);
        assertThatThrownBy(() -> registry.getDescriptor("frozen").orElseThrow().parameters().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void toolDoesNotExposeHandlerAccessorsOrPublicExecution() {
        assertThat(Modifier.isFinal(Tool.class.getModifiers())).isTrue();
        assertThat(java.util.Arrays.stream(Tool.class.getMethods()).map(java.lang.reflect.Method::getName))
                .doesNotContain("getHandler", "setHandler", "getResultHandler", "setResultHandler",
                        "getPreparedEffectActionFactory", "setPreparedEffectActionFactory",
                        "execute", "executeResult");
        assertThat(java.util.Arrays.stream(ToolRegistry.PreparedHandle.class.getMethods())
                .map(java.lang.reflect.Method::getName))
                .doesNotContain("dispatch", "action", "discard");
    }

    @Test void preparedHandleIsRegistryBoundAndCanBeConsumedOnlyOnce() throws Exception {
        ToolRegistry first = new ToolRegistry();
        ToolRegistry second = new ToolRegistry();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger discards = new AtomicInteger();
        EffectObserver observer = observer();
        var workspace = EffectContract.AuthorizedWorkspace.pin("owner", root);
        EffectExecutionContext context = new EffectExecutionContext(false, workspace, observer,
                "a".repeat(64), (contract, before) -> { });
        first.registerPreparedEffect("prepared", "fixture", WriteFileParams.class, (params, trusted) -> {
            var contract = new EffectContract(workspace, params.getPath(), true, "b".repeat(64),
                    EffectContract.newObservationNonce());
            var before = observer.capture(contract);
            return new PreparedEffectAction(contract, observer, before,
                    () -> { writes.incrementAndGet(); return ToolResult.success("done"); },
                    null, discards::incrementAndGet);
        });
        ToolRegistry.PreparedHandle handle = first.prepareEffect("prepared",
                "{\"path\":\"file.txt\",\"content\":\"x\"}", context);
        assertThat(handle.rejected()).isFalse();
        assertThatThrownBy(() -> second.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> first.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        assertThat(writes).hasValue(0);
        first.commitPrepared(handle);
        assertThat(first.executePrepared(handle).result().isSuccess()).isTrue();
        assertThat(writes).hasValue(1);
        assertThat(discards).hasValue(1);
        assertThatThrownBy(() -> first.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> first.discardPrepared(handle)).isInstanceOf(IllegalStateException.class);
        assertThat(writes).hasValue(1);
        assertThat(discards).hasValue(1);
    }

    @Test void strictBoundaryRejectsSelfDeclaredCapabilityAndStaleRegistration() {
        ToolRegistry registry = new ToolRegistry(true);
        AtomicInteger calls = new AtomicInteger();
        registry.register(Tool.builder().name("unclassified").description("fixture")
                .sideEffect(ToolSideEffect.READ_ONLY)
                .resultHandler(raw -> { calls.incrementAndGet(); return ToolResult.success("unsafe"); }).build());
        for (ToolResourceCapability capability : List.of(ToolResourceCapability.FILESYSTEM_MUTATION,
                ToolResourceCapability.EXTERNAL_PROCESS_OR_IO)) {
            registry.register(Tool.builder().name(capability.name()).description("fixture")
                    .resourceCapability(capability).sideEffect(ToolSideEffect.READ_ONLY)
                    .resultHandler(raw -> { calls.incrementAndGet(); return ToolResult.success("unsafe"); }).build());
            assertThat(registry.executeResult(capability.name(), "{}").errorCode())
                    .isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        }
        assertThat(registry.executeResult("unclassified", "{}").errorCode())
                .isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        assertThat(calls).hasValue(0);

        registry.register(Tool.builder().name("hot").description("fixture")
                .resourceCapability(ToolResourceCapability.AUDITED_READ_ONLY)
                .resultHandler(raw -> ToolResult.success("old")).build());
        assertThat(registry.executeResult("hot", "{}").errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        ToolRegistry.Registration old = registry.capture("hot");
        registry.unregister("hot");
        registry.register(Tool.builder().name("hot").description("fixture")
                .resultHandler(raw -> { calls.incrementAndGet(); return ToolResult.success("new"); }).build());
        assertThat(registry.executeResult(old, "{}").errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        assertThat(registry.executeResult("hot", "{}").errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        assertThat(calls).hasValue(0);
    }

    @Test void unregisterRevokesCapturedGenerationWithoutWaitingForAdmittedHandler() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        registry.register(Tool.builder().name("hot").description("old schema")
                .resultHandler(raw -> {
                    calls.incrementAndGet(); started.countDown();
                    try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return ToolResult.success("old");
                }).build());
        var old = registry.capture("hot");
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var running = executor.submit(() -> registry.executeResult(old, "{}"));
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            executor.submit(() -> registry.unregister("hot")).get(5, java.util.concurrent.TimeUnit.SECONDS);
            registry.register(Tool.builder().name("hot").description("new schema")
                    .resultHandler(raw -> ToolResult.success("new")).build());
            assertThat(registry.getSpecifications()).singleElement()
                    .satisfies(spec -> assertThat(spec.description()).isEqualTo("new schema"));
            assertThat(registry.getDescriptor("hot").orElseThrow().description()).isEqualTo("new schema");
            assertThat(registry.executeResult(old, "{}").errorCode()).isEqualTo(ToolErrorCode.DEPENDENCY_UNAVAILABLE);
            assertThat(registry.executeResult("hot", "{}").legacyText()).isEqualTo("new");
            release.countDown();
            assertThat(running.get(5, java.util.concurrent.TimeUnit.SECONDS).legacyText()).isEqualTo("old");
            assertThat(calls).hasValue(1);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test void conditionalUnregisterNeverRemovesANewerGeneration() {
        ToolRegistry registry = new ToolRegistry();
        var old = registry.register(Tool.builder().name("group__name").description("old")
                .resultHandler(raw -> ToolResult.success("old")).build());
        assertThat(registry.unregister(old)).isTrue();
        var replacement = registry.register(Tool.builder().name("group__name").description("new")
                .resultHandler(raw -> ToolResult.success("new")).build());
        assertThat(registry.unregister(old)).isFalse();
        assertThat(registry.capture("group__name")).isSameAs(replacement);
        registry.unregisterByPrefix("group__");
        assertThat(registry.capture("group__name")).isNull();
    }

    @Test void failedPreCommitCannotDispatchAndStrictPreparedEntryIsDenied() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger discards = new AtomicInteger();
        EffectObserver observer = observer();
        var workspace = EffectContract.AuthorizedWorkspace.pin("owner", root);
        EffectExecutionContext context = new EffectExecutionContext(false, workspace, observer,
                "a".repeat(64), (contract, before) -> { throw new IllegalStateException("journal unavailable"); });
        java.util.function.BiFunction<WriteFileParams, EffectExecutionContext, PreparedEffectAction> factory =
                (params, trusted) -> {
                    var contract = new EffectContract(workspace, params.getPath(), true, "b".repeat(64),
                            EffectContract.newObservationNonce());
                    return new PreparedEffectAction(contract, observer, observer.capture(contract),
                            () -> { writes.incrementAndGet(); return ToolResult.success("done"); },
                            null, discards::incrementAndGet);
                };
        registry.registerPreparedEffect("prepared", "fixture", WriteFileParams.class, factory);
        var handle = registry.prepareEffect("prepared", "{\"path\":\"file\",\"content\":\"x\"}", context);
        assertThatThrownBy(() -> registry.commitPrepared(handle)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        registry.discardPrepared(handle);
        assertThat(writes).hasValue(0);
        assertThat(discards).hasValue(1);

        ToolRegistry strict = new ToolRegistry(true);
        strict.registerPreparedEffect("prepared", "fixture", WriteFileParams.class, factory);
        assertThatThrownBy(() -> strict.prepareEffect("prepared", "{}", context))
                .isInstanceOf(SecurityException.class);
        assertThat(strict.executeResult("prepared", "{}").errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
    }

    @Test void preparedActionFromRevokedGenerationCannotDispatch() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger discards = new AtomicInteger();
        EffectObserver observer = observer();
        var workspace = EffectContract.AuthorizedWorkspace.pin("owner", root);
        EffectExecutionContext context = new EffectExecutionContext(false, workspace, observer,
                "a".repeat(64), (contract, before) -> { });
        registry.registerPreparedEffect("prepared", "fixture", WriteFileParams.class, (params, trusted) -> {
            var contract = new EffectContract(workspace, params.getPath(), true, "b".repeat(64),
                    EffectContract.newObservationNonce());
            return new PreparedEffectAction(contract, observer, observer.capture(contract),
                    () -> { writes.incrementAndGet(); return ToolResult.success("done"); },
                    null, discards::incrementAndGet);
        });
        var handle = registry.prepareEffect("prepared", "{\"path\":\"file\",\"content\":\"x\"}", context);
        registry.commitPrepared(handle);
        registry.unregister("prepared");
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        assertThat(writes).hasValue(0);
        assertThat(discards).hasValue(1);
    }

    private static EffectObserver observer() {
        return new EffectObserver() {
            @Override public String observerId() { return "test-observer"; }
            @Override public Authority authority() { return Authority.NON_AUTHORITATIVE; }
            @Override public Snapshot capture(EffectContract contract) {
                return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(),
                        contract.observationNonce(), contract.workspace().rootIdentity(), "c".repeat(64), "",
                        false, false, "", 0, 0, "", "UNAVAILABLE", System.nanoTime());
            }
            @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
                return new EffectObservation(Outcome.INDETERMINATE, Authority.NON_AUTHORITATIVE,
                        before, after, "UNAVAILABLE");
            }
        };
    }
}
