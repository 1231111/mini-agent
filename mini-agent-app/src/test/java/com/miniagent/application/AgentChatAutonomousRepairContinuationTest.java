package com.miniagent.application;

import com.miniagent.agent.context.ContextLoader;
import com.miniagent.agent.context.LoadedContext;
import com.miniagent.agent.core.ContextCompressor;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.core.GoalContinuationContext;
import com.miniagent.agent.core.SessionEventCenter;
import com.miniagent.agent.delegate.ClientMultiAgent;
import com.miniagent.agent.memory.ChatMemoryConfig;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.planner.ActionProposal;
import com.miniagent.agent.planner.ActionSpec;
import com.miniagent.agent.planner.DoneWhen;
import com.miniagent.agent.planner.Goal;
import com.miniagent.agent.planner.PlannerStateStore;
import com.miniagent.agent.planner.PlannerStateJson;
import com.miniagent.agent.planner.PlanningLoop;
import com.miniagent.agent.planner.PlanningRoute;
import com.miniagent.agent.planner.RecoveryBudget;
import com.miniagent.agent.planner.StateSnapshot;
import com.miniagent.agent.planner.TaskGraph;
import com.miniagent.agent.planner.TaskNode;
import com.miniagent.agent.planner.TaskNodeStatus;
import com.miniagent.agent.planner.WorkspaceRepairAuthority;
import com.miniagent.agent.scope.TaskBoundary;
import com.miniagent.agent.scope.TaskScopeRegistry;
import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.task.TaskPlanFactory;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.config.entity.User;
import com.miniagent.config.entity.AgentSessionPlanner;
import com.miniagent.config.model.EffectiveModelSettings;
import com.miniagent.config.model.ModelClientFactory;
import com.miniagent.config.repository.ChatTaskRepository;
import com.miniagent.config.repository.UserRepository;
import com.miniagent.config.repository.AgentSessionPlannerRepository;
import com.miniagent.config.service.DbPlannerStatePersistence;
import com.miniagent.config.service.DatabaseConversationStore;
import com.miniagent.config.service.TaskRunService;
import com.miniagent.memory.MemoryService;
import com.miniagent.memory.MemoryStore;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.flywaydb.core.api.migration.Context;
import com.miniagent.migration.V44__DurableGoalContinuation;
import com.miniagent.migration.V57__GoalDispatchAdmissions;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.time.Clock;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercises the actual background continuation entry and its per-dispatch live verifier. */
class AgentChatAutonomousRepairContinuationTest {
    private static final String SID = "background-repair", EXECUTION = "repair-execution", ROUND = "repair-round";
    private static final String OBJECTIVE = "Repair the workspace and verify the result";
    private static final Long USER = 7L;
    @TempDir Path workspace;
    private AgentChatApplicationService chats;
    private PlannerStateStore states;
    private PlanningLoop planner;
    private ContextLoader loader;
    private SessionPermissionStore permissions;
    private User owner;
    private long taskId;
    private GoalQueue.Goal queued;
    private TaskScopeRegistry scopes;

    @BeforeEach void setUp() throws Exception {
        chats = new AgentChatApplicationService();
        scopes = new TaskScopeRegistry();
        taskId = scopes.resolve(SID, TaskBoundary.NEW, "user-owned task").taskId();
        states = new PlannerStateStore(scopes);
        WorkspaceContext.setRootOverride(workspace);
        StateSnapshot initial;
        try {
            initial = states.init(SID, EXECUTION,
                    new Goal("goal", OBJECTIVE, "", "code", Map.of(), List.of(), List.of()),
                    new TaskGraph(List.of(node("repair"), node("other"))));
        } finally { WorkspaceContext.clearRootOverride(); }
        StateSnapshot authorized = WorkspaceRepairAuthority.grant(
                initial.withExecution(Map.of(RecoveryBudget.ROUND_ID, ROUND)), SID, USER, "3", taskId,
                workspace, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, System.currentTimeMillis());
        states.commit(SID, initial.version(), authorized);
        assertThat(WorkspaceRepairAuthority.read(snapshot())).isNotNull();
        long now = System.currentTimeMillis();
        queued = new GoalQueue.Goal("goal", USER, "3", SID, taskId, EXECUTION, ROUND, OBJECTIVE,
                workspace.toRealPath().toString(), GoalQueue.State.CLAIMED, "OUTER_ROUNDS_EXHAUSTED",
                now, now + 60_000, 1, 0, "", "goal-lease", now + 30_000, 1);

        owner = new User(); owner.setId(USER); owner.setTenantId(3L); owner.setEnabled(true);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(USER)).thenReturn(Optional.of(owner));
        loader = mock(ContextLoader.class);
        when(loader.currentTaskId(SID)).thenReturn(taskId);
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        when(loader.load(eq(SID), eq(OBJECTIVE), eq(false), anyList(), eq(TaskBoundary.SAME)))
                .thenReturn(new LoadedContext("system", List.of(), null, SID + "#" + taskId, taskId, Map.of()));
        planner = mock(PlanningLoop.class);
        permissions = mock(SessionPermissionStore.class);
        when(permissions.get(SID)).thenReturn(permission(PermissionMode.ACCEPT_EDITS));
        when(permissions.get(eq(SID), any(OwnerContext.class))).thenReturn(permission(PermissionMode.ACCEPT_EDITS));
        when(permissions.getMode(SID)).thenReturn(PermissionMode.ACCEPT_EDITS);
        when(permissions.getConfirmPolicy(SID)).thenReturn(ConfirmPolicy.AUTO);
        PermissionContext.bindStore(permissions);
        var runs = mock(TaskRunService.class);
        when(runs.tryStart(USER, SID)).thenReturn(new TaskRunService.StartResult(
                new TaskRunService.RunHandle(9L, USER, SID, "run-fence"), null));
        when(runs.renewSessionLock(SID, "run-fence")).thenReturn(true);
        var workspaces = mock(ConversationWorkspaceService.class);
        when(workspaces.requirePinnedRoot(SID, USER, queued.workspaceRoot())).thenReturn(workspace.toRealPath());
        var factory = mock(ModelClientFactory.class);
        when(factory.resolve(USER)).thenReturn(new ModelClientFactory.ResolvedModels(mock(ChatModel.class), null,
                new EffectiveModelSettings("test", "test", "http://localhost", "test", "test", 32_000)));
        var plans = mock(TaskPlanFactory.class);
        when(plans.build(OBJECTIVE)).thenReturn(TaskPlan.of(OBJECTIVE));
        var multimodal = mock(MultimodalMessageBuilder.class);
        when(multimodal.referenceFilesForConversation(eq(USER), anyList())).thenReturn(List.of());
        var todos = mock(TaskTodoStore.class);
        when(todos.get(SID)).thenReturn(List.of());
        put("plannerStates", states); put("userRepository", users); put("contextLoader", loader);
        put("workspaceRepairPermissions", permissions); put("planningLoop", planner); put("taskRunService", runs);
        put("conversationWorkspaceService", workspaces); put("modelClientFactory", factory);
        put("taskPlanFactory", plans); put("multimodalBuilder", multimodal); put("taskTodoStore", todos);
        put("chatMemoryProvider", (ChatMemoryConfig.ChatMemoryProvider) sid -> memory);
        put("executionControl", mock(ExecutionControl.class)); put("streamingService", mock(ChatStreamingService.class));
        put("clientMultiAgent", mock(ClientMultiAgent.class)); put("memoryStore", mock(MemoryStore.class));
        put("memoryService", mock(MemoryService.class)); put("contextCompressor", mock(ContextCompressor.class));
        put("builtinTools", mock(BuiltinTools.class)); put("eventCenter", mock(SessionEventCenter.class));
        put("conversationProjectService", mock(ConversationProjectService.class));
        put("chatTaskRepository", mock(ChatTaskRepository.class));
        put("conversationStore", mock(DatabaseConversationStore.class));
    }

    @AfterEach void clearScopes() {
        ExecutionTurnContext.clear(); GoalContinuationContext.restore(null);
        PermissionContext.clear(); PermissionContext.bindStore(null);
        WorkspaceContext.clearRootOverride(); WorkspaceContext.clearSessionOverride();
    }

    @Test void authorizedBackgroundRepairSurvivesItsOwnPersistedInFlightMarker() {
        resume(continuation -> {
            assertThat(continuation.repairAuthority()).isNotNull();
            assertThat(GoalContinuationContext.repairLive(continuation)).isTrue();
            ActionProposal proposal = markRunning("repair");
            assertThat(snapshot().sessionId()).isEqualTo(SID + "#" + taskId);
            withDispatch(proposal, () -> states.dispatchFenceValid(SID, proposal), () ->
                    assertThat(GoalContinuationContext.repairLive(continuation)).isTrue());
            assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
        });
    }

    @Test void restartWithoutTheOwningDispatchCannotAdoptAnUnknownOutcome() {
        markRunning("repair");
        var outcome = chats.resumeGoal(queued);
        assertThat(outcome.reason()).isEqualTo("OUTCOME_UNKNOWN");
        verifyNoInteractions(planner);
    }

    @Test void expiredClaimReloadsPersistedUnknownAndStopsWithoutDispatch() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:restart-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V44__DurableGoalContinuation().migrate(context);
            new V57__GoalDispatchAdmissions().migrate(context);
        }
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE tenants(id BIGINT PRIMARY KEY, enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, enabled BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE memory_subject_erasure(tenant_id VARCHAR(64),user_id BIGINT,subject_hash VARCHAR(64),"
                + "status VARCHAR(24),updated_at TIMESTAMP(6),next_attempt_at TIMESTAMP(6),attempts INT,PRIMARY KEY(tenant_id,user_id))");
        jdbc.update("INSERT INTO tenants VALUES(3,TRUE)");
        jdbc.update("INSERT INTO users VALUES(7,3,TRUE)");
        jdbc.execute("CREATE TABLE persisted_planner(session_id VARCHAR(128) PRIMARY KEY, state_json CLOB NOT NULL)");
        GoalQueue queue = new GoalQueue(jdbc);
        long now = System.currentTimeMillis();
        var initial = new GoalQueue.Goal(queued.id(), queued.userId(), queued.tenantId(), queued.sessionId(),
                queued.taskId(), queued.executionId(), queued.roundId(), queued.objective(), queued.workspaceRoot(),
                GoalQueue.State.QUEUED, queued.reason(), now - 10_000, now + 60_000, 0, 0, "",
                null, 0, 0);
        queue.register(initial, now - 10_000);
        assertThat(queue.claim(queue.get(initial.id()).orElseThrow(), now - 9_000, 1_000, 4)).isPresent();
        markRunning("repair");
        StateSnapshot beforeRestart = snapshot();
        jdbc.update("INSERT INTO persisted_planner VALUES(?,?)", beforeRestart.sessionId(),
                PlannerStateJson.snapshotToJson(beforeRestart));

        // Exercise the production snapshot deserializer on a new store instance;
        // the repository double reads the actual committed H2 row each time.
        AgentSessionPlannerRepository repository = mock(AgentSessionPlannerRepository.class);
        when(repository.findById(anyString())).thenAnswer(call -> {
            String key = call.getArgument(0, String.class);
            return jdbc.query("SELECT state_json FROM persisted_planner WHERE session_id=?", rows -> {
                    if (!rows.next()) return Optional.empty();
                    AgentSessionPlanner row = new AgentSessionPlanner();
                    row.setSessionId(key);
                    row.setExecutionId(beforeRestart.executionId());
                    row.setPlannerVersion(beforeRestart.version());
                    row.setStateJson(rows.getString(1)); row.setEventsJson("[]");
                    return Optional.of(row);
                }, key);
        });
        var persistence = new DbPlannerStatePersistence();
        ReflectionTestUtils.setField(persistence, "repo", repository);
        put("plannerStates", new PlannerStateStore(persistence, scopes));

        var restarted = new AutonomousGoalService(queue, chats::resumeGoal, Runnable::run, Clock.systemUTC());
        restarted.tick();
        GoalQueue.Goal recovered = queue.get(initial.id()).orElseThrow();
        assertThat(recovered.state()).isEqualTo(GoalQueue.State.WAITING_HUMAN);
        assertThat(recovered.reason()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(recovered.attempts()).isEqualTo(2);
        verifyNoInteractions(planner);
    }

    @Test void aKnownReadOnlyFailureStillReachesNormalRecovery() {
        StateSnapshot current = snapshot();
        var failed = new TaskNode("repair", "Read sources", "research", List.of(), List.of(), List.of(),
                TaskNodeStatus.FAILED, 1, DoneWhen.note(), "", "", 0, "");
        states.commit(SID, current.version(), current.revisePlan(current.graph().replace(failed), current.goal(),
                "replace repair with a failed read-only recovery node"));
        resume(continuation -> assertThat(continuation.unattended()).isTrue());
    }

    @Test void syntheticInvocationAndAnotherNodeDoNotEstablishPlannerOwnership() {
        resume(continuation -> {
            ActionProposal proposal = markRunning("repair");
            ExecutionTurnContext.open(SID, EXECUTION, snapshot().planVersion(), List.of(), () -> true);
            try {
                ExecutionTurnContext.current().resolve("repair", "edit_file");
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
            } finally { ExecutionTurnContext.clear(); }
            var foreign = new ActionProposal("foreign", proposal.basedOnVersion(), proposal.basedOnPlanVersion(),
                    EXECUTION, List.of(action("other")));
            withDispatch(foreign, () -> true, () ->
                    assertThat(GoalContinuationContext.repairLive(continuation)).isFalse());
        });
    }

    @Test void sessionExecutionAndPlanMustMatchEvenIfTheFenceClaimsValidity() {
        resume(continuation -> {
            ActionProposal proposal = markRunning("repair");
            List<ExecutionTurnContext.ActionBinding> bindings = bindings(proposal);
            for (String[] identity : List.of(new String[]{"other-session", EXECUTION},
                    new String[]{SID, "old-execution"})) {
                ExecutionTurnContext.open(identity[0], identity[1], snapshot().planVersion(), bindings, () -> true);
                try { assertThat(GoalContinuationContext.repairLive(continuation)).isFalse(); }
                finally { ExecutionTurnContext.clear(); }
            }
            ExecutionTurnContext.open(SID, EXECUTION, snapshot().planVersion() + 1, bindings, () -> true);
            try { assertThat(GoalContinuationContext.repairLive(continuation)).isFalse(); }
            finally { ExecutionTurnContext.clear(); }
        });
    }

    @Test void expiredDispatchOrRevisedPlanRevokesTheLiveRepairAuthority() {
        resume(continuation -> {
            ActionProposal proposal = markRunning("repair");
            var valid = new AtomicBoolean(true);
            withDispatch(proposal, valid::get, () -> {
                assertThat(GoalContinuationContext.repairLive(continuation)).isTrue();
                valid.set(false);
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
            });
            withDispatch(proposal, () -> true, () -> {
                StateSnapshot current = snapshot();
                states.commit(SID, current.version(), current.revisePlan(current.graph(), current.goal(), "new plan"));
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
            });
        });
    }

    @Test void anotherUnknownNodeAndExplicitUnknownOutcomeStillStopTheRepair() {
        resume(continuation -> {
            ActionProposal proposal = markRunning("repair");
            withDispatch(proposal, () -> states.dispatchFenceValid(SID, proposal), () -> {
                assertThat(GoalContinuationContext.repairLive(continuation)).isTrue();
                changeNode("other", TaskNodeStatus.RUNNING, ToolStatus.UNKNOWN);
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
                changeNode("other", TaskNodeStatus.READY, ToolStatus.UNKNOWN);
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
                changeNode("other", TaskNodeStatus.READY, ToolStatus.SUCCESS);
                changeNode("repair", TaskNodeStatus.OUTCOME_UNKNOWN, ToolStatus.UNKNOWN);
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
            });
        });
    }

    @Test void allCurrentProposalNodesMayBeInFlightTogether() {
        resume(continuation -> {
            ActionProposal proposal = markRunning("repair", "other");
            withDispatch(proposal, () -> states.dispatchFenceValid(SID, proposal), () ->
                    assertThat(GoalContinuationContext.repairLive(continuation)).isTrue());
        });
    }

    @Test void permissionOwnerOrTaskRevocationStillWinsDuringCurrentDispatch() {
        resume(continuation -> {
            ActionProposal proposal = markRunning("repair");
            withDispatch(proposal, () -> states.dispatchFenceValid(SID, proposal), () -> {
                assertThat(GoalContinuationContext.repairLive(continuation)).isTrue();
                when(permissions.get(SID)).thenReturn(permission(PermissionMode.READ_ONLY));
                when(permissions.get(eq(SID), any(OwnerContext.class))).thenReturn(permission(PermissionMode.READ_ONLY));
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
                when(permissions.get(SID)).thenReturn(permission(PermissionMode.ACCEPT_EDITS));
                when(permissions.get(eq(SID), any(OwnerContext.class))).thenReturn(permission(PermissionMode.ACCEPT_EDITS));
                assertThat(GoalContinuationContext.repairLive(continuation)).isTrue();
                owner.setEnabled(false);
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
                owner.setEnabled(true);
                assertThat(GoalContinuationContext.repairLive(continuation)).isTrue();
                when(loader.currentTaskId(SID)).thenReturn(taskId + 1);
                assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
            });
        });
    }

    private void resume(Consumer<GoalContinuationContext.Continuation> scenario) {
        when(planner.runWithOutcome(any(), anyString(), eq(OBJECTIVE), isNull(), anyList(), any(), eq(SID),
                eq("run-fence"), nullable(String.class), isNull(), any(PlanningRoute.class))).thenAnswer(call -> {
            var continuation = GoalContinuationContext.current();
            assertThat(continuation).isNotNull();
            assertThat(continuation.unattended()).isTrue();
            assertThat(continuation.executionId()).isEqualTo(EXECUTION);
            assertThat(continuation.taskId()).isEqualTo(taskId);
            scenario.accept(continuation);
            return new PlanningLoop.RunOutcome("repair paused for the next observation", PlanningLoop.Outcome.FAILED,
                    "OUTER_ROUNDS_EXHAUSTED");
        });
        assertThat(chats.resumeGoal(queued).snapshot()).isNotNull();
        verify(planner).runWithOutcome(any(), anyString(), eq(OBJECTIVE), isNull(), anyList(), any(), eq(SID),
                eq("run-fence"), nullable(String.class), isNull(), any(PlanningRoute.class));
        assertThat(GoalContinuationContext.current()).isNull();
    }

    private ActionProposal markRunning(String... ids) {
        StateSnapshot current = snapshot();
        var proposal = new ActionProposal("proposal", current.version(), current.planVersion(), EXECUTION,
                java.util.Arrays.stream(ids).map(this::action).toList());
        TaskGraph graph = current.graph();
        for (String id : ids) graph = graph.replace(graph.byId(id)
                .withStatus(TaskNodeStatus.RUNNING).withToolStatus(ToolStatus.UNKNOWN));
        states.commit(SID, current.version(), current.withGraph(graph));
        return proposal;
    }

    private void withDispatch(ActionProposal proposal, ExecutionTurnContext.DispatchFence fence, Runnable check) {
        ExecutionTurnContext.open(SID, proposal.executionId(), proposal.basedOnPlanVersion(), bindings(proposal), fence);
        try { check.run(); } finally { ExecutionTurnContext.clear(); }
    }

    private List<ExecutionTurnContext.ActionBinding> bindings(ActionProposal proposal) {
        return proposal.actions().stream().map(a -> new ExecutionTurnContext.ActionBinding(
                a.actionId(), a.taskId(), a.tool(), a.idempotencyKey())).toList();
    }

    private ActionSpec action(String id) {
        return new ActionSpec("action-" + id, id, "edit_file", Map.of("path", workspace.resolve(id + ".txt").toString()),
                "file:" + workspace.resolve(id + ".txt"), "");
    }

    private void changeNode(String id, TaskNodeStatus status, ToolStatus toolStatus) {
        StateSnapshot current = snapshot();
        states.commit(SID, current.version(), current.withGraph(current.graph().replace(
                current.graph().byId(id).withStatus(status).withToolStatus(toolStatus))));
    }

    private StateSnapshot snapshot() { return states.get(SID).orElseThrow(); }
    private void put(String field, Object value) { ReflectionTestUtils.setField(chats, field, value); }
    private TaskNode node(String id) {
        return new TaskNode(id, "Repair " + id, "file_write", List.of(), List.of(), List.of(),
                TaskNodeStatus.READY, 1, DoneWhen.file(workspace.resolve(id + ".txt").toString()), "edit_file", "", 0, "");
    }
    private static SessionPermissionStore.SessionPerm permission(PermissionMode mode) {
        return new SessionPermissionStore.SessionPerm(mode, true, Set.of(), ConfirmPolicy.AUTO, null);
    }
}
