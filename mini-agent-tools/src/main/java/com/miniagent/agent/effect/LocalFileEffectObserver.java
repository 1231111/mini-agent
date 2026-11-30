package com.miniagent.agent.effect;

import com.miniagent.agent.effect.EffectContract.AuthorizedWorkspace;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.common.context.OwnerContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.util.List;
import java.util.Objects;

/**
 * Read-only Linux descriptor observer. Bytes and metadata are obtained from the
 * same fd and every directory/target binding is revalidated before publication.
 * Other platforms have no authoritative backend and fail closed.
 * APPLIED means that the requested postcondition was observed; it does not prove
 * causality, exclusive authorship, or exactly-once execution of an earlier action.
 */
@Component
public final class LocalFileEffectObserver implements EffectObserver {
    public static final String OBSERVER_ID = LinuxFileObservationBackend.ID;

    @FunctionalInterface
    public interface WorkspaceResolver {
        /** Resolve the root from the current authenticated owner/session binding. */
        AuthorizedWorkspace resolve(String authenticatedOwnerId) throws Exception;
    }

    private final WorkspaceResolver workspaceResolver;
    private final LinuxFileObservationBackend backend;
    private final long maxObservedBytes;

    @Autowired
    public LocalFileEffectObserver(
            @Value("${agent.effects.max-observed-file-bytes:8388608}") long maxObservedBytes) {
        this(LocalFileEffectObserver::resolveCurrentWorkspace, JnaLinuxFdApi.system(), maxObservedBytes);
    }

    public LocalFileEffectObserver(WorkspaceResolver resolver, long maxObservedBytes) {
        this(resolver, JnaLinuxFdApi.system(), maxObservedBytes);
    }

    LocalFileEffectObserver(WorkspaceResolver resolver, LinuxFdApi api, long maxObservedBytes) {
        workspaceResolver = Objects.requireNonNull(resolver, "workspaceResolver");
        backend = new LinuxFileObservationBackend(api);
        if (maxObservedBytes < 1) throw new IllegalArgumentException("maxObservedBytes must be positive");
        this.maxObservedBytes = maxObservedBytes;
    }

    public static String currentOwnerIdentity() {
        Long userId = OwnerContext.currentUserId();
        String tenantId = OwnerContext.currentTenantId();
        if (userId == null || userId <= 0 || tenantId == null || tenantId.isBlank())
            throw new IllegalStateException("authenticated user and tenant are required for verified file effects");
        return EffectContract.digest(List.of(tenantId, userId.toString()));
    }

    private static AuthorizedWorkspace resolveCurrentWorkspace(String ownerId) throws Exception {
        String currentOwner = currentOwnerIdentity();
        if (!currentOwner.equals(ownerId)) throw new IllegalStateException("owner scope changed");
        return AuthorizedWorkspace.pin(currentOwner, BuiltinTools.effectiveWorkspaceRoot());
    }

    @Override public String observerId() { return OBSERVER_ID; }
    @Override public Authority authority() {
        return backend.available() ? Authority.AUTHORITATIVE : Authority.NON_AUTHORITATIVE;
    }

    @Override public Snapshot capture(EffectContract contract) {
        Objects.requireNonNull(contract, "contract");
        try {
            if (!contract.workspace().equals(workspaceResolver.resolve(contract.workspace().ownerId())))
                return unavailable(contract, "OWNER_SCOPE_MISMATCH");
            LinuxFileObservationBackend.Captured captured = backend.capture(contract, maxObservedBytes);
            return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(),
                    contract.observationNonce(), contract.workspace().rootIdentity(), targetIdentity(contract),
                    captured.pathIdentity(), true, captured.exists(), captured.fileIdentity(), captured.size(),
                    captured.modifiedMillis(), captured.digest(), "", System.nanoTime());
        } catch (LinuxFdApi.Failure failure) {
            return unavailable(contract, failure.code());
        } catch (Exception | LinkageError failure) {
            return unavailable(contract, "OBSERVATION_IO_FAILURE");
        }
    }

    @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
        Objects.requireNonNull(contract, "contract");
        if (!backend.available() || !validSnapshot(contract, before) || !validSnapshot(contract, after)) {
            return new EffectObservation(Outcome.INDETERMINATE, Authority.NON_AUTHORITATIVE,
                    before, after, failureReason(before, after));
        }
        if (!before.pathIdentity().equals(after.pathIdentity()))
            return indeterminate(before, after, "PATH_IDENTITY_CHANGED");
        if (after.capturedAtMonotonicNanos() <= before.capturedAtMonotonicNanos())
            return indeterminate(before, after, "OBSERVATION_TIME_NOT_MONOTONIC");
        if (matchesExpectedPostcondition(contract, before))
            return indeterminate(before, after, "PRECONDITION_ALREADY_SATISFIED");
        if (sameObservedState(before, after))
            return indeterminate(before, after, "FINAL_STATE_UNCHANGED");
        if (matchesExpectedPostcondition(contract, after))
            return new EffectObservation(Outcome.APPLIED, authority(), before, after,
                    "EXPECTED_POSTCONDITION_OBSERVED");
        return indeterminate(before, after, "POSTCONDITION_NOT_MET");
    }

    private EffectObservation indeterminate(Snapshot before, Snapshot after, String reason) {
        return new EffectObservation(Outcome.INDETERMINATE, authority(), before, after, reason);
    }

    private Snapshot unavailable(EffectContract contract, String code) {
        return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(),
                contract.observationNonce(), contract.workspace().rootIdentity(), targetIdentity(contract),
                "", false, false, "", 0, 0, "", code, System.nanoTime());
    }

    private boolean validSnapshot(EffectContract contract, Snapshot snapshot) {
        return snapshot != null && snapshot.observed() && observerId().equals(snapshot.observerId())
                && contract.workspace().ownerId().equals(snapshot.ownerId())
                && contract.workspace().rootIdentity().equals(snapshot.workspaceIdentity())
                && contract.intentDigest().equals(snapshot.intentDigest())
                && contract.observationNonce().equals(snapshot.observationNonce())
                && targetIdentity(contract).equals(snapshot.targetIdentity()) && !snapshot.pathIdentity().isEmpty()
                && (snapshot.exists() ? !snapshot.fileIdentity().isEmpty()
                    && snapshot.contentSha256().matches("[0-9a-f]{64}")
                    : snapshot.fileIdentity().isEmpty() && snapshot.contentSha256().isEmpty()
                        && snapshot.sizeBytes() == 0 && snapshot.modifiedAtMillis() == 0);
    }

    private static String failureReason(Snapshot before, Snapshot after) {
        if (before == null) return "PRE_OBSERVATION_MISSING";
        if (!before.observed()) return before.failureCode().isEmpty() ? "OBSERVATION_NOT_AUTHORITATIVE" : before.failureCode();
        if (after == null) return "POST_OBSERVATION_MISSING";
        if (!after.observed()) return after.failureCode().isEmpty() ? "OBSERVATION_NOT_AUTHORITATIVE" : after.failureCode();
        return "OBSERVATION_BINDING_MISMATCH";
    }

    private static boolean sameObservedState(Snapshot before, Snapshot after) {
        return before.exists() == after.exists() && before.fileIdentity().equals(after.fileIdentity())
                && before.sizeBytes() == after.sizeBytes() && before.modifiedAtMillis() == after.modifiedAtMillis()
                && before.contentSha256().equals(after.contentSha256());
    }

    private static boolean matchesExpectedPostcondition(EffectContract contract, Snapshot snapshot) {
        return snapshot.exists() == contract.expectedPostExists()
                && (!contract.expectedPostExists() || MessageDigest.isEqual(
                    contract.expectedPostSha256().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    snapshot.contentSha256().getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    private static String targetIdentity(EffectContract contract) {
        return EffectContract.digest(List.of(contract.workspace().ownerId(),
                contract.workspace().rootIdentity(), contract.relativeTarget()));
    }
}
