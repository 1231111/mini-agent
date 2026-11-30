package com.miniagent.agent.execution;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.core.SessionEventCenter;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.ExecPolicyService;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.permission.SharedAskPersistence;
import com.miniagent.agent.permission.ToolRiskPolicy;
import com.miniagent.agent.tool.RegistrationIdentity;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.common.MessageConstants;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** In-memory shared persistence models confirmed decisions, not a database integration test. */
class ToolPipelineReplicaRiskTest {
    private static final String SESSION = "replica-risk";
    private static final String TOOL = "write_file";
    private static final OwnerContext OWNER = new OwnerContext(42L, "tenant");

    @AfterEach void cleanup() {
        PermissionContext.clear();
        AgentLoop.clearCurrentSession();
    }

    @Test void automaticReleaseFromLessRestrictiveReplicaCannotSatisfyStrictHumanGate() throws Exception {
        SharedFixture shared = new SharedFixture();
        SessionPermissionStore strict = store(shared, TOOL);
        SessionPermissionStore permissive = store(shared, "http_post");
        strict.setMode(SESSION, PermissionMode.ASK);
        AtomicInteger calls = new AtomicInteger();
        ToolRegistry registry = registry(calls);
        ExecutionControl controls = controls();
        ToolPipeline pipeline = pipeline(strict, registry, controls);
        CountDownLatch askDisplayed = new CountDownLatch(1);
        SessionEventCenter events = mock(SessionEventCenter.class);
        doAnswer(call -> { if (MessageConstants.SSE_PERMISSION_ASK.equals(call.getArgument(1))) askDisplayed.countDown(); return null; })
                .when(events).publish(anyString(), anyString(), any());
        pipeline.setEventCenter(events);
        RunScope scope = scope();
        FutureTask<ToolInvocation> invocation = new FutureTask<>(() -> pipeline.invoke(
                ToolRequest.of(scope, TOOL, "{}", 1, "run").withApprovalWait()));
        Thread.ofVirtual().start(invocation);

        assertThat(askDisplayed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(permissive.releasePendingAsks(SESSION, OWNER)).isEqualTo(1);
        ToolInvocation result = invocation.get(5, TimeUnit.SECONDS);
        assertThat(result.outcome()).isEqualTo(ToolInvocation.Outcome.POLICY_DENIED);
        assertThat(shared.current.status()).isEqualTo(SharedAskPersistence.Status.CONSUMED);
        assertThat(shared.current.decisionSource()).isEqualTo(SharedAskPersistence.DecisionSource.AUTO_RELEASE);
        assertThat(calls).hasValue(0);
    }

    @Test void standingPermissionFromLessRestrictiveReplicaCannotSatisfyStrictHumanGate() {
        SharedFixture shared = new SharedFixture();
        SessionPermissionStore strict = store(shared, TOOL);
        SessionPermissionStore permissive = store(shared, "http_post");
        strict.setMode(SESSION, PermissionMode.ASK);
        AtomicInteger calls = new AtomicInteger();
        ToolRegistry registry = registry(calls);
        RegistrationIdentity identity = registry.capture(TOOL).identity();
        var grant = permissive.issueAskGrant(SESSION, TOOL, "{}", 60_000, identity, OWNER);
        assertThat(permissive.attachAskResume(SESSION, grant.token(), OWNER)).isTrue();
        assertThat(permissive.grantAskTokenAndAlwaysAllowForResume(SESSION, grant.token(), TOOL, OWNER)).isPresent();
        assertThat(shared.hasStanding(SESSION, TOOL, identity, OWNER)).isTrue();

        ToolInvocation result = pipeline(strict, registry, controls()).invoke(
                ToolRequest.of(scope(), TOOL, "{}", 1, "run"));
        assertThat(result.outcome()).isEqualTo(ToolInvocation.Outcome.PERMISSION_ASK);
        assertThat(calls).hasValue(0);
    }

    private static SessionPermissionStore store(SharedFixture shared, String requiredHuman) {
        var store = new SessionPermissionStore(null, shared);
        ToolRiskPolicy risk = new ToolRiskPolicy(); risk.configure(requiredHuman);
        ReflectionTestUtils.setField(store, "toolRisk", risk);
        return store;
    }

    private static ToolRegistry registry(AtomicInteger calls) {
        ToolRegistry registry = new ToolRegistry();
        registry.registerStructured(TOOL, "fixture", Map.of(), raw -> {
            calls.incrementAndGet(); return ToolResult.success("executed");
        });
        return registry;
    }

    private static ExecutionControl controls() {
        ExecutionControl controls = new ExecutionControl(60_000L, 100, 100_000L);
        controls.start(SESSION);
        return controls;
    }

    private static ToolPipeline pipeline(SessionPermissionStore store, ToolRegistry registry, ExecutionControl controls) {
        ToolPipeline pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), store,
                mock(ActionJournal.class), new ToolExecutionGuards(registry, new AgentToolsProperties()), registry,
                new ExecPolicyService("allow", "", store));
        ToolRiskPolicy strictRisk = new ToolRiskPolicy(); strictRisk.configure(TOOL);
        pipeline.setRiskPolicy(strictRisk);
        return pipeline;
    }

    private static RunScope scope() {
        try (var ignored = OwnerContext.bind(OWNER)) {
            PermissionContext.force(SESSION, PermissionMode.ASK, ConfirmPolicy.DANGEROUS, true);
            return RunScope.capture().withSession(SESSION);
        }
    }

    private static final class SharedFixture implements SharedAskPersistence {
        private State current;
        private RegistrationIdentity standing;
        @Override public boolean insert(String session, State state) { throw new UnsupportedOperationException(); }
        @Override public Optional<State> load(String session, String token) { throw new UnsupportedOperationException(); }
        @Override public boolean compareAndSet(String session, State old, State next) { throw new UnsupportedOperationException(); }
        @Override public List<State> pending(String session) { throw new UnsupportedOperationException(); }
        @Override public void delete(String session) { throw new UnsupportedOperationException(); }
        @Override public synchronized boolean insert(String session, State initial, OwnerContext owner) {
            assertThat(session).isEqualTo(SESSION); assertThat(owner).isEqualTo(OWNER);
            current = initial; return true;
        }
        @Override public synchronized Optional<State> load(String session, String token, OwnerContext owner) {
            assertThat(session).isEqualTo(SESSION); assertThat(owner).isEqualTo(OWNER);
            return current != null && current.grant().token().equals(token) ? Optional.of(current) : Optional.empty();
        }
        @Override public synchronized boolean compareAndSet(String session, State old, State next, OwnerContext owner) {
            assertThat(session).isEqualTo(SESSION); assertThat(owner).isEqualTo(OWNER);
            if (!old.equals(current)) return false;
            current = next; return true;
        }
        @Override public synchronized List<State> pending(String session, OwnerContext owner) {
            assertThat(session).isEqualTo(SESSION); assertThat(owner).isEqualTo(OWNER);
            return current != null && current.status() == Status.PENDING ? List.of(current) : List.of();
        }
        @Override public synchronized Optional<com.miniagent.agent.permission.AskGrant> approveWithStanding(
                String session, String token, String tool, OwnerContext owner) {
            assertThat(session).isEqualTo(SESSION); assertThat(owner).isEqualTo(OWNER);
            if (current == null || current.status() != Status.PENDING || !current.live(System.currentTimeMillis())
                    || !current.grant().token().equals(token) || !current.grant().toolName().equals(tool)) return Optional.empty();
            standing = current.grant().registrationIdentity();
            current = current.next(Status.APPROVED, current.waiterToken(), current.leaseUntilMillis(), DecisionSource.HUMAN);
            return Optional.of(current.grant());
        }
        @Override public synchronized boolean hasStanding(String session, String tool, RegistrationIdentity identity, OwnerContext owner) {
            assertThat(session).isEqualTo(SESSION); assertThat(owner).isEqualTo(OWNER);
            return TOOL.equals(tool) && identity.equals(standing);
        }
    }
}
