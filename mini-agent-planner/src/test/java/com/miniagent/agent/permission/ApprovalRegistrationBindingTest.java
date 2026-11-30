package com.miniagent.agent.permission;

import com.miniagent.agent.tool.Tool;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ApprovalRegistrationBindingTest {
    private final OwnerContext owner = new OwnerContext(7L, "tenant");

    private static ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(Tool.builder().name("write_file").description("test")
                .resultHandler(raw -> ToolResult.success("done")).build());
        return registry;
    }

    @Test void boundSingleUseGrantIsConsumedOnlyOnceAndNeverMatchesReplacement() throws Exception {
        ToolRegistry registry = registry();
        var old = registry.capture("write_file").identity();
        SessionPermissionStore store = new SessionPermissionStore();
        var grant = store.issueAskGrant("session", "write_file", "{}", 60_000, old, owner);
        try (var ignored = OwnerContext.bind(owner)) {
            assertThat(store.grantAskToken("session", grant.token(), "write_file")).isPresent();
        }
        var bound = store.findExecutableGrant("session", "write_file", "{}", old).orElseThrow();
        registry.unregister("write_file");
        registry.register(Tool.builder().name("write_file").description("new")
                .resultHandler(raw -> ToolResult.success("new")).build());
        assertThat(store.findExecutableGrant("session", "write_file", "{}",
                registry.capture("write_file").identity())).isEmpty();
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var a = executor.submit(() -> { start.await(); return store.consumeExecutableGrant("session", bound); });
            var b = executor.submit(() -> { start.await(); return store.consumeExecutableGrant("session", bound); });
            start.countDown();
            assertThat((a.get(5, TimeUnit.SECONDS) ? 1 : 0) + (b.get(5, TimeUnit.SECONDS) ? 1 : 0)).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }

    @Test void standingRequiresHumanAndCannotSurviveRevocationOrReplacement() throws Exception {
        ToolRegistry registry = registry();
        var identity = registry.capture("write_file").identity();
        SessionPermissionStore store = new SessionPermissionStore();
        var grant = store.issueAskGrant("session", "write_file", "{}", 60_000, identity, owner);
        assertThat(store.attachAskResume("session", grant.token(), owner)).isTrue();
        assertThat(store.grantAskTokenAndAlwaysAllowForResume("session", grant.token(), "write_file", owner)).isPresent();
        var decision = store.awaitAskApproval("session", grant.token(), 1000, () -> false, owner).orElseThrow();
        assertThat(decision.decisionSource()).isEqualTo(SharedAskPersistence.DecisionSource.HUMAN);
        assertThat(store.isStandingAllowed("session", "write_file", identity, owner)).isTrue();
        registry.unregister("write_file");
        registry.register(Tool.builder().name("write_file").description("replacement")
                .resultHandler(raw -> ToolResult.success("new")).build());
        assertThat(store.isStandingAllowed("session", "write_file", registry.capture("write_file").identity(), owner)).isFalse();
        assertThat(store.revokeAlwaysAllow("session", "write_file", owner)).isTrue();
        assertThat(store.isStandingAllowed("session", "write_file", identity, owner)).isFalse();
    }

    @Test void revokeFencesAnOlderPendingStandingDecisionAndAutoReleaseIsNotHuman() throws Exception {
        var identity = registry().capture("write_file").identity();
        SessionPermissionStore store = new SessionPermissionStore();
        var pending = store.issueAskGrant("session", "write_file", "{}", 60_000, identity, owner);
        assertThat(store.attachAskResume("session", pending.token(), owner)).isTrue();
        assertThat(store.revokeAlwaysAllow("session", "write_file", owner)).isTrue();
        assertThat(store.grantAskTokenAndAlwaysAllowForResume("session", pending.token(), "write_file", owner)).isEmpty();
        assertThat(store.releasePendingAsks("session", owner)).isEqualTo(1);
        assertThat(store.awaitAskApproval("session", pending.token(), 1000, () -> false, owner).orElseThrow().decisionSource())
                .isEqualTo(SharedAskPersistence.DecisionSource.AUTO_RELEASE);
        assertThat(store.isStandingAllowed("session", "write_file", identity, owner)).isFalse();
    }
}
