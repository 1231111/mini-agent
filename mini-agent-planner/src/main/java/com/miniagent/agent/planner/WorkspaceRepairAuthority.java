package com.miniagent.agent.planner;

import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionMode;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Server-issued authority, stored only in trusted execution metadata. It is never inferred from a prompt. */
public final class WorkspaceRepairAuthority {
    public static final String STATE_KEY = "workspaceRepairAuthority";
    public static final long MAX_TTL_MILLIS = Duration.ofMinutes(15).toMillis();
    public static final Set<String> REPAIR_TOOLS = Set.of("write_file", "edit_file", "sandbox_exec");
    private WorkspaceRepairAuthority() { }

    public record Grant(int schemaVersion, long userId, String tenantId, String sessionId, String rawSessionId, String executionId,
                        long taskId, String roundId, String workspaceRoot, String mode, String confirmPolicy,
                        long issuedAt, long expiresAt) { }

    public static boolean permitted(PermissionMode mode, ConfirmPolicy confirm, boolean approvedPlan) {
        return mode == PermissionMode.ACCEPT_EDITS && confirm == ConfirmPolicy.AUTO
                || mode == PermissionMode.PLAN && approvedPlan;
    }

    /** Only the trusted user-turn/approved-plan route may invoke this; never call it during unattended resume. */
    public static StateSnapshot grant(StateSnapshot snapshot, Long userId, String tenantId, long taskId,
                                      Path workspace, PermissionMode mode, ConfirmPolicy confirm,
                                      boolean approvedPlan, long now) {
        return grant(snapshot, snapshot == null ? null : snapshot.sessionId(), userId, tenantId, taskId,
                workspace, mode, confirm, approvedPlan, now);
    }

    public static StateSnapshot grant(StateSnapshot snapshot, String rawSessionId, Long userId, String tenantId, long taskId,
                                      Path workspace, PermissionMode mode, ConfirmPolicy confirm,
                                      boolean approvedPlan, long now) {
        if (snapshot == null || userId == null || userId <= 0 || taskId < 0 || tenantId == null || tenantId.isBlank()
                || snapshot.sessionId() == null || snapshot.sessionId().isBlank()
                || snapshot.executionId() == null || snapshot.executionId().isBlank()
                || !scopeMatches(snapshot.sessionId(), rawSessionId, taskId)
                || !permitted(mode, confirm, approvedPlan)) return snapshot;
        String round = Objects.toString(snapshot.execution().get(RecoveryBudget.ROUND_ID), "");
        if (round.isBlank()) return snapshot;
        if (read(snapshot) != null) return snapshot;
        String root = realRoot(workspace);
        if (root.isBlank() || now < 0 || now > Long.MAX_VALUE - MAX_TTL_MILLIS) return snapshot;
        String pin = Objects.toString(snapshot.environment().get(PlannerStateStore.ENV_WORKSPACE_ROOT), "");
        try { if (pin.isBlank() || !root.equals(realRoot(Path.of(pin)))) return snapshot; }
        catch (RuntimeException invalid) { return snapshot; }
        Grant grant = new Grant(1, userId, tenantId, snapshot.sessionId(), rawSessionId, snapshot.executionId(), taskId,
                round, root, mode.name(), confirm == null ? ConfirmPolicy.DANGEROUS.name() : confirm.name(),
                now, now + MAX_TTL_MILLIS);
        Map<String, Object> execution = new LinkedHashMap<>(snapshot.execution());
        execution.put(STATE_KEY, PlannerStateJson.MAPPER.convertValue(grant, Map.class));
        return snapshot.withExecution(execution);
    }

    public static Grant read(StateSnapshot snapshot) {
        if (snapshot == null || !(snapshot.execution().get(STATE_KEY) instanceof Map<?, ?> value)) return null;
        try {
            Grant grant = PlannerStateJson.MAPPER.convertValue(value, Grant.class);
            if (!wellFormed(grant)
                    || !Objects.equals(snapshot.sessionId(), grant.sessionId())
                    || !Objects.equals(snapshot.executionId(), grant.executionId())
                    || !Objects.equals(snapshot.execution().get(RecoveryBudget.ROUND_ID), grant.roundId())) return null;
            PermissionMode mode = PermissionMode.valueOf(grant.mode());
            ConfirmPolicy confirm = ConfirmPolicy.valueOf(grant.confirmPolicy());
            return permitted(mode, confirm, mode == PermissionMode.PLAN) ? grant : null;
        } catch (RuntimeException invalid) { return null; }
    }

    /** A queue-side hint only; tool admission also rechecks live owner, permissions, workspace and expiry. */
    public static boolean active(StateSnapshot snapshot, long now) {
        Grant grant = read(snapshot);
        if (grant == null || now < grant.issuedAt() || now >= grant.expiresAt()) return false;
        String pin = Objects.toString(snapshot.environment().get(PlannerStateStore.ENV_WORKSPACE_ROOT), "");
        try { return !pin.isBlank() && Objects.equals(grant.workspaceRoot(), realRoot(Path.of(pin))); }
        catch (RuntimeException invalid) { return false; }
    }

    public static boolean valid(Grant grant, Long userId, String tenantId, String session, String execution,
                                long taskId, String round, Path workspace, PermissionMode mode,
                                ConfirmPolicy confirm, boolean approvedPlan, long now) {
        return wellFormed(grant) && now >= grant.issuedAt() && now < grant.expiresAt()
                && Objects.equals(userId, grant.userId()) && Objects.equals(tenantId, grant.tenantId())
                && Objects.equals(session, grant.sessionId()) && Objects.equals(execution, grant.executionId())
                && taskId == grant.taskId() && Objects.equals(round, grant.roundId())
                && Objects.equals(grant.workspaceRoot(), realRoot(workspace))
                && mode != null && Objects.equals(mode.name(), grant.mode())
                && confirm != null && Objects.equals(confirm.name(), grant.confirmPolicy())
                && permitted(mode, confirm, approvedPlan);
    }

    /** Runtime sessions are raw ids; persisted planner snapshots carry their task-scoped keys. */
    public static boolean validRuntime(Grant grant, Long userId, String tenantId, String rawSession, String scopedSession,
                                      String execution, long taskId, String round, Path workspace, PermissionMode mode,
                                      ConfirmPolicy confirm, boolean approvedPlan, long now) {
        return grant != null && Objects.equals(rawSession, grant.rawSessionId())
                && scopeMatches(scopedSession, rawSession, taskId)
                && valid(grant, userId, tenantId, scopedSession, execution, taskId, round, workspace,
                    mode, confirm, approvedPlan, now);
    }

    private static boolean scopeMatches(String scoped, String raw, long taskId) {
        if (raw == null || raw.isBlank() || taskId < 0) return false;
        // Plain stores used by isolated tests have no task-scope registry.
        return Objects.equals(scoped, raw)
                || Objects.equals(scoped, new com.miniagent.agent.scope.TaskScope(raw, taskId, 0, "").scopeKey());
    }

    private static boolean wellFormed(Grant grant) {
        return grant != null && grant.schemaVersion() == 1 && grant.userId() > 0 && grant.taskId() >= 0
                && grant.issuedAt() >= 0 && grant.expiresAt() > grant.issuedAt()
                && grant.expiresAt() - grant.issuedAt() <= MAX_TTL_MILLIS
                && grant.tenantId() != null && !grant.tenantId().isBlank()
                && grant.executionId() != null && !grant.executionId().isBlank()
                && grant.roundId() != null && !grant.roundId().isBlank()
                && grant.workspaceRoot() != null && !grant.workspaceRoot().isBlank()
                && scopeMatches(grant.sessionId(), grant.rawSessionId(), grant.taskId());
    }

    /** Restrict rewritten file paths as well as the original invocation; existing PathGuard remains mandatory. */
    public static boolean targetAllowed(Grant grant, String tool, String argumentsJson, Path workspace) {
        if (grant == null || !REPAIR_TOOLS.contains(tool) || !Objects.equals(grant.workspaceRoot(), realRoot(workspace))) return false;
        if ("sandbox_exec".equals(tool)) return true; // the offline executor does not write back to the host
        try {
            var json = PlannerStateJson.MAPPER.readTree(argumentsJson);
            if (json == null || !json.isObject() || !json.path("path").isTextual() || json.path("path").asText().isBlank()) return false;
            if (json.path("force").asBoolean(false)) return false;
            Path root = Path.of(grant.workspaceRoot());
            Path supplied = Path.of(json.path("path").asText());
            // edit_file historically resolves a relative path against the host
            // project before the workspace. Never authorize that ambiguous route.
            if ("edit_file".equals(tool) && !supplied.isAbsolute()) return false;
            Path target = supplied.isAbsolute() ? supplied.normalize() : root.resolve(supplied).normalize();
            Path existing = target;
            while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
            if (existing == null) return false;
            // Windows may name the same parent using an 8.3 alias (ADMINI~1)
            // while the persisted pin uses its real long name. Resolve the
            // existing ancestor before comparing, including all symlinks; append
            // only the still-missing suffix so escapes and root edits stay denied.
            Path resolved = existing.toRealPath().resolve(existing.relativize(target)).normalize();
            return resolved.startsWith(root) && !resolved.equals(root);
        } catch (Exception invalid) { return false; }
    }

    private static String realRoot(Path path) {
        try { return path != null && Files.isDirectory(path) ? path.toRealPath().toString() : ""; }
        catch (Exception invalid) { return ""; }
    }
}
