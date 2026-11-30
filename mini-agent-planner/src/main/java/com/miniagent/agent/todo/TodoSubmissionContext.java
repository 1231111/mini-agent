package com.miniagent.agent.todo;

import com.miniagent.agent.execution.ActionJournal;
import com.miniagent.agent.tool.RegistrationIdentity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Internal dispatch-bound nonce; it is never accepted from tool arguments. */
public final class TodoSubmissionContext {
    private static final ThreadLocal<TodoSubmissionContext> CURRENT = new ThreadLocal<>();
    private final ActionJournal.GoalClaim goal;
    private final String admissionId;
    private final RegistrationIdentity registration;
    private final String argumentsDigest;
    private SessionTodoPersistence.SubmissionProof proof;

    public TodoSubmissionContext(ActionJournal.GoalClaim goal, String admissionId,
                                 RegistrationIdentity registration, String arguments) {
        this.goal = Objects.requireNonNull(goal); this.admissionId = Objects.requireNonNull(admissionId);
        this.registration = Objects.requireNonNull(registration); this.argumentsDigest = digest(arguments);
    }
    public static TodoSubmissionContext current() { return CURRENT.get(); }
    public Scope bind() {
        TodoSubmissionContext previous = CURRENT.get(); CURRENT.set(this);
        return () -> { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); };
    }
    public void bindSubmission(String session, long taskId, int itemId, String evidence) {
        if (!goal.sessionId().equals(session) || goal.taskId() != taskId || itemId <= 0
                || evidence == null || evidence.isBlank() || proof != null)
            throw new IllegalStateException("TODO_SUBMISSION_BINDING_MISMATCH");
        proof = new SessionTodoPersistence.SubmissionProof(admissionId, session, goal.userId(), goal.tenantId(),
                taskId, itemId, argumentsDigest, digest(evidence.trim()), registration.instanceId(), registration.registrationId());
    }
    public SessionTodoPersistence.SubmissionProof proof() { return proof; }
    public static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Objects.requireNonNullElse(value, "").getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is required", impossible); }
    }
    @FunctionalInterface public interface Scope extends AutoCloseable { @Override void close(); }
}
