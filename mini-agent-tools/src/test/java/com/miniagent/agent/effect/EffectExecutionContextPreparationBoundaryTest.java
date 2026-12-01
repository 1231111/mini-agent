package com.miniagent.agent.effect;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The external preparation boundary is opaque and fails closed by default. */
class EffectExecutionContextPreparationBoundaryTest {
    @TempDir Path root;

    @Test
    void legacyFiveArgumentContextCannotStartAnExternalPreparation() throws Exception {
        var workspace = EffectContract.AuthorizedWorkspace.pin("owner", root);
        var observer = new LocalFileEffectObserver(owner -> workspace, 1024 * 1024);
        var context = new EffectExecutionContext(false, workspace, observer, "a".repeat(64), (contract, before) -> { });
        assertThatThrownBy(context::beginExternalPreparation)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("EXTERNAL_PREPARATION_BOUNDARY_UNAVAILABLE");
    }

    @Test
    void trustedPipelineCallbackCanBeEnteredOnlyWhenTheCallerExplicitlyProvidesIt() throws Exception {
        var workspace = EffectContract.AuthorizedWorkspace.pin("owner", root);
        var observer = new LocalFileEffectObserver(owner -> workspace, 1024 * 1024);
        AtomicInteger calls = new AtomicInteger();
        var context = new EffectExecutionContext(false, workspace, observer, "b".repeat(64),
                (contract, before) -> { }, calls::incrementAndGet);
        context.beginExternalPreparation();
        context.beginExternalPreparation();
        assertThat(calls).hasValue(2);
    }
}
