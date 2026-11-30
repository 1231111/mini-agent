package com.miniagent.agent.execution;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.ExecPolicyService;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.planner.DoneWhen;
import com.miniagent.agent.planner.Goal;
import com.miniagent.agent.planner.PlannerStateStore;
import com.miniagent.agent.planner.StateSnapshot;
import com.miniagent.agent.planner.StepEvaluator;
import com.miniagent.agent.planner.TaskGraph;
import com.miniagent.agent.planner.TaskNode;
import com.miniagent.agent.planner.TaskNodeStatus;
import com.miniagent.agent.planner.TodoStateProjector;
import com.miniagent.agent.planner.UnknownOutcomeReconciler;
import com.miniagent.agent.tool.Tool;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolSideEffect;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** A timed-out worker can still commit after a human observes an absent effect. */
class UnknownEffectLateWorkerIntegrationTest {
    @TempDir Path root;

    @AfterEach void cleanup() {
        PermissionContext.clear();
        AgentLoop.clearCurrentSession();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void uncooperativeWorkerAndUnknownReceiptsCannotBeClearedByHumanReadback() throws Exception {
        String session = "late-worker";
        String tool = "external_write_fixture";
        Path target = root.resolve("late-effect.txt");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant");
        WorkspaceContext.setRootOverride(root);
        WorkspaceContext.setSessionOverride(session);
        AgentLoop.setCurrentSession(session);
        PermissionContext.force(session, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        RunScope scope = RunScope.capture().withSession(session);
        ToolRegistry registry = new ToolRegistry();
        registry.register(Tool.builder().name(tool).description("late external write fixture")
                .sideEffect(ToolSideEffect.EXTERNAL_WRITE).resultHandler(raw -> {
                    calls.incrementAndGet();
                    started.countDown();
                    try {
                        for (;;) {
                            try { release.await(); break; }
                            catch (InterruptedException ignored) { /* deliberately uncooperative */ }
                        }
                        Files.writeString(target, "committed after timeout");
                        return ToolResult.success("committed");
                    } catch (Exception failure) {
                        throw new IllegalStateException(failure);
                    } finally { finished.countDown(); }
                }).build());
        ExecutionControl controls = new ExecutionControl(60_000L, 100, 100_000L);
        controls.start(session);
        SessionPermissionStore permissions = new SessionPermissionStore();
        permissions.setMode(session, PermissionMode.ACCEPT_EDITS);
        permissions.setConfirmPolicy(session, ConfirmPolicy.AUTO);
        try (FileActionJournal journal = new FileActionJournal(new AgentDataPaths(root.resolve("journal").toString()))) {
            journal.initialize();
            ToolPipeline pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), permissions, journal,
                    new ToolExecutionGuards(registry, new AgentToolsProperties()), registry,
                    new ExecPolicyService("allow", "", permissions));
            try {
                ToolInvocation first = pipeline.invoke(ToolRequest.of(scope, tool, "{}", 1, "run-1")
                        .withExecutionBudget(1));
                assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(first.result().status()).isEqualTo(ToolStatus.UNKNOWN);
                assertThat(target).doesNotExist();
                assertThat(journal.unresolved()).isNotEmpty()
                        .allSatisfy(receipt -> assertThat(receipt.status()).isEqualTo(ActionExecutionStatus.UNKNOWN));
                List<ActionJournalEntry> originalReceipts = journal.unresolved();

                Goal goal = new Goal("goal", "verify external effect", "", "research", Map.of(), List.of(), List.of());
                TaskNode unknown = new TaskNode("node", "perform effect", "research", List.of(), List.of(), List.of(),
                        TaskNodeStatus.OUTCOME_UNKNOWN, 90, DoneWhen.note(), "", "", 0, "")
                        .withToolStatus(ToolStatus.UNKNOWN);
                PlannerStateStore states = new PlannerStateStore();
                StateSnapshot snapshot = states.init(session, "execution", goal, new TaskGraph(List.of(unknown)));
                UnknownOutcomeReconciler reconciler = new UnknownOutcomeReconciler(states,
                        mock(StepEvaluator.class), mock(TodoStateProjector.class));
                for (var decision : UnknownOutcomeReconciler.Decision.values()) {
                    var request = new UnknownOutcomeReconciler.Request("execution", snapshot.version(), snapshot.planVersion(),
                            unknown.id(), decision, "Target absent when inspected", true);
                    assertThatThrownBy(() -> reconciler.reconcile(session, 7L, request))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("无法证明原执行已停止");
                }
                assertThat(states.get(session).orElseThrow()).isEqualTo(snapshot);
                assertThat(journal.unresolved()).containsExactlyInAnyOrderElementsOf(originalReceipts);
                assertThat(pipeline.invoke(ToolRequest.of(scope, tool, "{}", 2, "run-2")).result().status())
                        .isEqualTo(ToolStatus.UNKNOWN);
                assertThat(calls).hasValue(1);

                release.countDown();
                assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(target).hasContent("committed after timeout");
                assertThat(pipeline.invoke(ToolRequest.of(scope, tool, "{}", 3, "run-3")).result().status())
                        .isEqualTo(ToolStatus.UNKNOWN);
                assertThat(journal.unresolved()).containsExactlyInAnyOrderElementsOf(originalReceipts);
                assertThat(calls).hasValue(1);
            } finally {
                release.countDown();
                if (started.getCount() == 0) assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }
}
