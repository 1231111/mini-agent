package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.effect.PreparedToolExecution;
import com.miniagent.agent.tool.impl.WriteFileParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** In-process acknowledgement protocol fixtures, not durable storage or native writer acceptance. */
class PreparedCompletionHandleTest {
    @TempDir Path root;

    @Test void completionIsDeferredBoundToTheIssuingRegistryAndConsumedOnce() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger completions = new AtomicInteger();
        AtomicReference<EffectObserver.EffectObservation> completedObservation = new AtomicReference<>();
        PreparedToolExecution execution = execute(registry, ToolResult.success("done"),
                EffectObserver.Authority.AUTHORITATIVE, EffectObserver.Outcome.APPLIED, observation -> {
                    completions.incrementAndGet(); completedObservation.set(observation);
                });
        assertThat(execution.result().isSuccess()).isTrue();
        assertThat(execution.completionHandle()).isNotNull();
        assertThat(completions).hasValue(0);
        assertThatThrownBy(() -> new ToolRegistry().acknowledgePreparedCompletion(execution.completionHandle()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(completions).hasValue(0);
        registry.acknowledgePreparedCompletion(execution.completionHandle());
        assertThat(completions).hasValue(1);
        assertThat(completedObservation.get()).isSameAs(execution.observation());
        assertThatThrownBy(() -> registry.acknowledgePreparedCompletion(execution.completionHandle()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(completions).hasValue(1);
    }

    @Test void failedFinalizationCannotBeAutomaticallyReplayed() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger completions = new AtomicInteger();
        PreparedToolExecution execution = execute(registry, ToolResult.success("done"),
                EffectObserver.Authority.AUTHORITATIVE, EffectObserver.Outcome.APPLIED, observation -> {
                    completions.incrementAndGet(); throw new IllegalStateException("finalization unavailable");
                });
        assertThatThrownBy(() -> registry.acknowledgePreparedCompletion(execution.completionHandle()))
                .isInstanceOf(IllegalStateException.class).hasMessage("finalization unavailable");
        assertThatThrownBy(() -> registry.acknowledgePreparedCompletion(execution.completionHandle()))
                .isInstanceOf(IllegalStateException.class).hasMessage("PREPARED_COMPLETION_HANDLE_INVALID_OR_CONSUMED");
        assertThat(completions).hasValue(1);
    }

    @Test void unsuccessfulOrUnverifiedExecutionsCannotIssueCompletionCapabilities() throws Exception {
        AtomicInteger completions = new AtomicInteger();
        PreparedToolExecution unverified = execute(new ToolRegistry(), ToolResult.success("done"),
                EffectObserver.Authority.NON_AUTHORITATIVE, EffectObserver.Outcome.APPLIED,
                observation -> completions.incrementAndGet());
        assertThat(unverified.completionHandle()).isNull();
        PreparedToolExecution indeterminate = execute(new ToolRegistry(), ToolResult.success("done"),
                EffectObserver.Authority.AUTHORITATIVE, EffectObserver.Outcome.INDETERMINATE,
                observation -> completions.incrementAndGet());
        assertThat(indeterminate.completionHandle()).isNull();
        PreparedToolExecution unsuccessful = execute(new ToolRegistry(), ToolResult.unknown("unconfirmed", null),
                EffectObserver.Authority.AUTHORITATIVE, EffectObserver.Outcome.APPLIED,
                observation -> completions.incrementAndGet());
        assertThat(unsuccessful.observation().outcome()).isEqualTo(EffectObserver.Outcome.INDETERMINATE);
        assertThat(unsuccessful.completionHandle()).isNull();
        assertThat(completions).hasValue(0);
    }

    @Test void publicObservationDtoDoesNotMintACompletionCapability() throws Exception {
        PreparedToolExecution execution = execute(new ToolRegistry(), ToolResult.success("done"),
                EffectObserver.Authority.AUTHORITATIVE, EffectObserver.Outcome.APPLIED, observation -> { });
        PreparedToolExecution rebuilt = new PreparedToolExecution(execution.result(), execution.contract(),
                execution.observer(), execution.before(), execution.after(), execution.observation());
        assertThat(rebuilt.completionHandle()).isNull();
        assertThat(ToolRegistry.CompletionHandle.class.getDeclaredConstructors())
                .allSatisfy(constructor -> assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue());
        assertThat(ToolRegistry.CompletionHandle.class.getDeclaredMethods()).isEmpty();
    }

    private PreparedToolExecution execute(ToolRegistry registry, ToolResult result,
                                           EffectObserver.Authority authority, EffectObserver.Outcome outcome,
                                           Consumer<EffectObserver.EffectObservation> completion) throws Exception {
        var workspace = EffectContract.AuthorizedWorkspace.pin("fixture-owner", root);
        EffectObserver observer = new EffectObserver() {
            @Override public String observerId() { return "completion-fixture"; }
            @Override public Authority authority() { return authority; }
            @Override public Snapshot capture(EffectContract contract) {
                return new Snapshot(observerId(), workspace.ownerId(), contract.intentDigest(), contract.observationNonce(),
                        workspace.rootIdentity(), "b".repeat(64), "c".repeat(64), authority == Authority.AUTHORITATIVE,
                        true, "fixture-file", 1, 0, "a".repeat(64), "", System.nanoTime());
            }
            @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
                return new EffectObservation(outcome, authority, before, after, "FIXTURE_ONLY");
            }
        };
        registry.registerPreparedEffect("completion_fixture", "fixture", WriteFileParams.class, (params, context) -> {
            var contract = new EffectContract(workspace, "fixture.txt", true, "a".repeat(64),
                    EffectContract.newObservationNonce());
            return new PreparedEffectAction(contract, observer, observer.capture(contract), () -> result,
                    null, () -> { }, completion);
        });
        var context = new EffectExecutionContext(false, workspace, observer, "d".repeat(64), (contract, before) -> { });
        var prepared = registry.prepareEffect("completion_fixture", "{\"path\":\"fixture.txt\",\"content\":\"x\"}", context);
        registry.commitPrepared(prepared);
        return registry.executePrepared(prepared);
    }
}
