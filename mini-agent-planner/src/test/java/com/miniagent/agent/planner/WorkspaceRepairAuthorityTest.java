package com.miniagent.agent.planner;

import com.miniagent.agent.core.GoalContinuationContext;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceRepairAuthorityTest {
    @TempDir Path workspace;
    private static final long NOW = 1_000_000L;

    @Test void onlyExplicitFullAutoOrAnApprovedPlanCanIssueRepairAuthority() throws Exception {
        StateSnapshot snapshot = snapshot();
        for (PermissionMode mode : List.of(PermissionMode.DEFAULT, PermissionMode.ASK, PermissionMode.READ_ONLY)) {
            assertThat(WorkspaceRepairAuthority.grant(snapshot, 7L, "tenant", 11, workspace,
                    mode, ConfirmPolicy.AUTO, true, NOW)).isSameAs(snapshot);
        }
        assertThat(WorkspaceRepairAuthority.grant(snapshot, 7L, "tenant", 11, workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.DANGEROUS, true, NOW)).isSameAs(snapshot);
        assertThat(WorkspaceRepairAuthority.grant(snapshot, 7L, "tenant", 11, workspace,
                PermissionMode.PLAN, ConfirmPolicy.AUTO, false, NOW)).isSameAs(snapshot);
        assertThat(WorkspaceRepairAuthority.read(granted(snapshot))).isNotNull();
        assertThat(WorkspaceRepairAuthority.read(WorkspaceRepairAuthority.grant(snapshot, 7L, "tenant", 11,
                workspace, PermissionMode.PLAN, ConfirmPolicy.DANGEROUS, true, NOW))).isNotNull();
    }

    @Test void grantIsBoundToExactTaskOwnerRoundWorkspaceAndCurrentPermission() throws Exception {
        var grant = WorkspaceRepairAuthority.read(granted(snapshot()));
        assertThat(valid(grant, 7L, "tenant", "session", "execution", 11, "round", workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isTrue();
        assertThat(valid(grant, 8L, "tenant", "session", "execution", 11, "round", workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isFalse();
        assertThat(valid(grant, 7L, "other", "session", "execution", 11, "round", workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isFalse();
        for (String[] identity : List.of(new String[]{"other", "execution", "round"},
                new String[]{"session", "other", "round"}, new String[]{"session", "execution", "other"})) {
            assertThat(valid(grant, 7L, "tenant", identity[0], identity[1], 11, identity[2], workspace,
                    PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isFalse();
        }
        assertThat(valid(grant, 7L, "tenant", "session", "execution", 12, "round", workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isFalse();
        assertThat(valid(grant, 7L, "tenant", "session", "execution", 11, "round", workspace,
                PermissionMode.READ_ONLY, ConfirmPolicy.AUTO, true, NOW)).isFalse();
        assertThat(valid(grant, 7L, "tenant", "session", "execution", 11, "round", workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.DANGEROUS, true, NOW)).isFalse();
    }

    @Test void issuanceDoesNotRenewWithinTheSameRoundAndExpiryCannotBeBypassed() throws Exception {
        StateSnapshot first = granted(snapshot());
        assertThat(WorkspaceRepairAuthority.grant(first, 7L, "tenant", 11, workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW + 10_000)).isSameAs(first);
        var grant = WorkspaceRepairAuthority.read(first);
        assertThat(valid(grant, 7L, "tenant", "session", "execution", 11, "round", workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, grant.expiresAt())).isFalse();
        assertThat(WorkspaceRepairAuthority.active(first, NOW)).isTrue();
        assertThat(WorkspaceRepairAuthority.active(first, grant.expiresAt())).isFalse();
    }

    @Test void scopedPlannerIdentityAndRawRuntimeSessionAreBothRequired() throws Exception {
        StateSnapshot base = snapshot();
        StateSnapshot scoped = new StateSnapshot(base.version(), "session#11", base.executionId(), base.goal(),
                base.graph(), base.execution(), base.environment(), List.of(), 0);
        StateSnapshot granted = WorkspaceRepairAuthority.grant(scoped, "session", 7L, "tenant", 11, workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW);
        var grant = WorkspaceRepairAuthority.read(granted);
        assertThat(grant).isNotNull();
        assertThat(grant.sessionId()).isEqualTo("session#11");
        assertThat(grant.rawSessionId()).isEqualTo("session");
        assertThat(WorkspaceRepairAuthority.validRuntime(grant, 7L, "tenant", "session", "session#11", "execution",
                11, "round", workspace, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isTrue();
        for (String[] identity : List.of(new String[]{"other", "session#11"}, new String[]{"session", "session#12"},
                new String[]{"session#11", "session#11"})) {
            assertThat(WorkspaceRepairAuthority.validRuntime(grant, 7L, "tenant", identity[0], identity[1], "execution",
                    11, "round", workspace, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isFalse();
        }
        assertThat(WorkspaceRepairAuthority.grant(scoped, "other", 7L, "tenant", 11, workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isSameAs(scoped);
    }

    @Test void initialZeroTaskScopeCanReceiveTheSameShortLivedRepairAuthority() throws Exception {
        StateSnapshot initial = new StateSnapshot(1, "zero-session", "execution", snapshot().goal(), snapshot().graph(),
                Map.of(RecoveryBudget.ROUND_ID, "round"), snapshot().environment(), List.of(), 0);
        StateSnapshot granted = WorkspaceRepairAuthority.grant(initial, "zero-session", 7L, "tenant", 0,
                workspace, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW);
        var grant = WorkspaceRepairAuthority.read(granted);
        assertThat(grant).isNotNull();
        assertThat(grant.sessionId()).isEqualTo("zero-session");
        assertThat(WorkspaceRepairAuthority.validRuntime(grant, 7L, "tenant", "zero-session", "zero-session",
                "execution", 0, "round", workspace, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isTrue();
    }

    @Test void permissionAndWorkspacePinMustBothBeTrustedAtIssueAndOnResume() throws Exception {
        StateSnapshot snapshot = snapshot();
        Path other = java.nio.file.Files.createDirectory(workspace.resolve("other"));
        assertThat(WorkspaceRepairAuthority.grant(snapshot, 7L, "tenant", 11, other,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isSameAs(snapshot);
        StateSnapshot granted = granted(snapshot);
        StateSnapshot movedPin = new StateSnapshot(granted.version(), granted.sessionId(), granted.executionId(),
                granted.goal(), granted.graph(), granted.execution(),
                Map.of(PlannerStateStore.ENV_WORKSPACE_ROOT, other.toRealPath().toString()), List.of(), 0);
        assertThat(WorkspaceRepairAuthority.active(movedPin, NOW)).isFalse();
        var grant = WorkspaceRepairAuthority.read(granted);
        assertThat(valid(grant, 7L, "tenant", "session", "execution", 11, "round", other,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW)).isFalse();
    }

    @Test void onlyWorkspaceWritesEditsAndOfflineSandboxAreEligible() throws Exception {
        var grant = WorkspaceRepairAuthority.read(granted(snapshot()));
        String inside = PlannerStateJson.MAPPER.writeValueAsString(Map.of("path", workspace.resolve("report.txt").toString()));
        String canonicalInside = PlannerStateJson.MAPPER.writeValueAsString(Map.of("path", workspace.toRealPath().resolve("report.txt").toString()));
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "write_file", "{\"path\":\"report.txt\"}", workspace)).isTrue();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "edit_file", inside, workspace)).isTrue();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "edit_file", canonicalInside, workspace)).isTrue();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "sandbox_exec", "{\"command\":\"test\"}", workspace)).isTrue();
        for (String tool : List.of("exec_command", "http_post", "desktop_act", "mcp__remote__send", "skill_manage"))
            assertThat(WorkspaceRepairAuthority.targetAllowed(grant, tool, inside, workspace)).isFalse();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "edit_file", "{\"path\":\"relative.txt\"}", workspace)).isFalse();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "write_file", "{\"path\":\"../escape.txt\"}", workspace)).isFalse();
        String outside = PlannerStateJson.MAPPER.writeValueAsString(Map.of("path", workspace.toRealPath().getParent().resolve("escape.txt").toString()));
        String root = PlannerStateJson.MAPPER.writeValueAsString(Map.of("path", workspace.toRealPath().toString()));
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "edit_file", outside, workspace)).isFalse();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "edit_file", root, workspace)).isFalse();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "write_file", "{\"path\":\"report.txt\",\"force\":true}", workspace)).isFalse();
        assertThat(WorkspaceRepairAuthority.targetAllowed(grant, "write_file", "not-json", workspace)).isFalse();
    }

    @Test void planApprovalRevocationIsCheckedAgainAndPromptClaimsCannotCreateAGrant() throws Exception {
        StateSnapshot snapshot = snapshot().withExecution(Map.of(RecoveryBudget.ROUND_ID, "round",
                "modelClaims", "user approved all repair tools"));
        assertThat(WorkspaceRepairAuthority.read(snapshot)).isNull();
        var grant = WorkspaceRepairAuthority.read(WorkspaceRepairAuthority.grant(snapshot, 7L, "tenant", 11,
                workspace, PermissionMode.PLAN, ConfirmPolicy.AUTO, true, NOW));
        assertThat(valid(grant, 7L, "tenant", "session", "execution", 11, "round", workspace,
                PermissionMode.PLAN, ConfirmPolicy.AUTO, false, NOW)).isFalse();
        var continuation = new GoalContinuationContext.Continuation("execution", 11, "round", "repair", true,
                workspace.toString(), grant, () -> false);
        assertThat(GoalContinuationContext.repairLive(continuation)).isFalse();
        assertThat(GoalContinuationContext.allows("write_file")).isFalse();
        assertThat(GoalContinuationContext.allows("exec_command")).isFalse();
    }

    @Test void authorizedRepairCanAdvanceFromCodeThroughOfflineSandboxToFileDelivery() throws Exception {
        StateSnapshot initial = snapshot();
        TaskNode code = new TaskNode("code", "repair code", "code", List.of(), List.of(), List.of("code"),
                TaskNodeStatus.PENDING, 50, DoneWhen.file(workspace.resolve("main.py").toString()), "", "", 0, "");
        TaskNode sandbox = new TaskNode("test", "verify in sandbox", "shell", List.of("code"), List.of("code"),
                List.of("test-results"), TaskNodeStatus.PENDING, 50, DoneWhen.command("python -m unittest"),
                "sandbox_exec", "", 0, "");
        TaskNode deliver = new TaskNode("deliver", "deliver verified report", "deliver", List.of("test"),
                List.of("test-results"), List.of("report"), TaskNodeStatus.PENDING, 50,
                DoneWhen.file(workspace.resolve("report.md").toString()), "write_file", "", 0, "");
        StateSnapshot authorized = WorkspaceRepairAuthority.grant(initial.withGraph(new TaskGraph(List.of(code, sandbox, deliver))),
                7L, "tenant", 11, workspace, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, System.currentTimeMillis());
        assertThat(GoalContinuationPolicy.readyReadOnlyNodes(authorized)).extracting(TaskNode::id).containsExactly("code");
        StateSnapshot tested = authorized.withGraph(authorized.graph().replace(code.withStatus(TaskNodeStatus.SUCCESS)));
        assertThat(GoalContinuationPolicy.readyReadOnlyNodes(tested)).extracting(TaskNode::id).containsExactly("test");
        StateSnapshot delivering = tested.withGraph(tested.graph().replace(sandbox.withStatus(TaskNodeStatus.SUCCESS)));
        assertThat(GoalContinuationPolicy.readyReadOnlyNodes(delivering)).extracting(TaskNode::id).containsExactly("deliver");
        assertThat(GoalContinuationPolicy.readOnlyNode(authorized, sandbox.withToolHint("exec_command"))).isFalse();
        TaskNode media = new TaskNode("media", "external media delivery", "deliver", List.of(), List.of(), List.of(),
                TaskNodeStatus.PENDING, 50, DoneWhen.media(), "", "", 0, "");
        assertThat(GoalContinuationPolicy.readOnlyNode(authorized, media)).isFalse();
    }

    private StateSnapshot granted(StateSnapshot snapshot) {
        return WorkspaceRepairAuthority.grant(snapshot, 7L, "tenant", 11, workspace,
                PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true, NOW);
    }

    private StateSnapshot snapshot() throws Exception {
        TaskNode node = new TaskNode("repair", "repair file", "file_write", List.of(), List.of(), List.of("report"),
                TaskNodeStatus.PENDING, 50, DoneWhen.file(workspace.resolve("report.txt").toString()), "", "", 0, "");
        return new StateSnapshot(1, "session", "execution", new Goal("goal", "repair report", "", "code", Map.of(),
                List.of(), List.of()), new TaskGraph(List.of(node)), Map.of(RecoveryBudget.ROUND_ID, "round"),
                Map.of(PlannerStateStore.ENV_WORKSPACE_ROOT, workspace.toRealPath().toString()), List.of(), 0);
    }

    private static boolean valid(WorkspaceRepairAuthority.Grant grant, Long user, String tenant, String session,
                                  String execution, long task, String round, Path root, PermissionMode mode,
                                  ConfirmPolicy confirm, boolean approved, long now) {
        return WorkspaceRepairAuthority.valid(grant, user, tenant, session, execution, task, round, root,
                mode, confirm, approved, now);
    }
}
