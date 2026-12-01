package com.miniagent.agent.effect;

import com.miniagent.agent.effect.EffectContract.AuthorizedWorkspace;
import com.miniagent.agent.effect.EffectObserver.Outcome;
import com.miniagent.agent.effect.EffectObserver.Snapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LocalFileEffectObserverTest {
    @TempDir Path temp;

    @Test
    void contractRejectsAbsoluteAndTraversalTargetsAndInvalidPostconditions() throws Exception {
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", Files.createDirectory(temp.resolve("workspace")));
        for (String unsafe : new String[]{"../outside", "nested/../../outside", "/absolute", "C:\\outside", "a//b", "a/./b"}) {
            assertThatThrownBy(() -> contract(workspace, unsafe, false, ""))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> contract(workspace, "result.txt", true, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> contract(workspace, "result.txt", false, "a".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void localFileObserverClassifiesObservedPostconditionsWithoutGrantingReplayPermission() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        Path target = root.resolve("result.txt");
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        byte[] desired = "complete artifact".getBytes(StandardCharsets.UTF_8);
        EffectContract contract = contract(workspace, "result.txt", true, sha256(desired));
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "positive local-file observation");

        Snapshot unchanged = observer.capture(contract);
        var unchangedResult = observer.classify(contract, before, unchanged);
        assertThat(unchangedResult.outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(unchangedResult.reasonCode()).isEqualTo("FINAL_STATE_UNCHANGED");

        Files.write(target, desired);
        Snapshot after = observer.capture(contract);
        var applied = observer.classify(contract, before, after);
        assertThat(applied.outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(applied.after().contentSha256()).isEqualTo(sha256(desired));
        assertThat(java.util.Arrays.stream(EffectObserver.EffectObservation.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)).doesNotContain("retryAllowed");
    }

    @Test
    void changedStateThatDoesNotMatchExpectedDigestIsIndeterminate() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        Path target = root.resolve("result.txt");
        Files.writeString(target, "before");
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", true,
                sha256("expected but different".getBytes(StandardCharsets.UTF_8)));
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "postcondition digest observation");
        Files.writeString(target, "different actual result");
        Snapshot after = observer.capture(contract);
        var observation = observer.classify(contract, before, after);
        assertThat(observation.outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(observation.reasonCode()).isEqualTo("POSTCONDITION_NOT_MET");
    }

    @Test
    void platformWithoutNativeDescriptorBackendIsExplicitlyNonAuthoritative() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", false, "");
        LinuxFdApi unavailable = new LinuxFdApi() {
            @Override public boolean available() { return false; }
            @Override public int openAt(int fd, String name, int flags) { throw new AssertionError("must not open"); }
            @Override public Metadata stat(int fd) { throw new AssertionError("must not stat"); }
            @Override public int read(int fd, byte[] buffer) { throw new AssertionError("must not read"); }
            @Override public void rewind(int fd) { throw new AssertionError("must not seek"); }
            @Override public void close(int fd) { throw new AssertionError("must not close"); }
        };
        LocalFileEffectObserver observer = new LocalFileEffectObserver(owner -> workspace, unavailable, 4096);

        Snapshot snapshot = observer.capture(contract);
        assertThat(snapshot.observed()).isFalse();
        assertThat(snapshot.failureCode()).isEqualTo("NATIVE_FILE_OBSERVER_UNAVAILABLE");
        assertThat(observer.authority()).isEqualTo(EffectObserver.Authority.NON_AUTHORITATIVE);
        assertThat(observer.classify(contract, snapshot, snapshot).outcome()).isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void nativeLinuxRejectsAnActualHardlinkAlias() throws Exception {
        assumeTrue(isLinux(), "native Linux descriptor acceptance requires a Linux host");
        Path root = Files.createDirectory(temp.resolve("workspace"));
        Path target = root.resolve("result.txt");
        Files.writeString(target, "original");
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", true,
                sha256("desired".getBytes(StandardCharsets.UTF_8)));
        LocalFileEffectObserver observer = observer(workspace);
        assertThat(observer.capture(contract).observed()).isTrue();
        Files.createLink(temp.resolve("outside-alias.txt"), target);
        Snapshot linked = observer.capture(contract);
        assertThat(linked.observed()).isFalse();
        assertThat(linked.failureCode()).isEqualTo("TARGET_LINK_COUNT_UNSAFE");
    }

    @Test
    void ownerMismatchAndResolverFailureAreIndeterminate() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", false, "");

        AuthorizedWorkspace otherOwnerWorkspace = AuthorizedWorkspace.pin("owner-18", root);
        LocalFileEffectObserver wrongOwner = new LocalFileEffectObserver(owner -> otherOwnerWorkspace, 4096);
        Snapshot rejectedOwner = wrongOwner.capture(contract);
        assertThat(rejectedOwner.observed()).isFalse();
        assertThat(rejectedOwner.failureCode()).isEqualTo("OWNER_SCOPE_MISMATCH");
        assertThat(wrongOwner.classify(contract, rejectedOwner, rejectedOwner).outcome())
                .isEqualTo(Outcome.INDETERMINATE);

        LocalFileEffectObserver failedResolver = new LocalFileEffectObserver(owner -> {
            throw new IOException("resolver detail must not escape");
        }, 4096);
        Snapshot unavailable = failedResolver.capture(contract);
        assertThat(unavailable.observed()).isFalse();
        assertThat(unavailable.failureCode()).isEqualTo("OBSERVATION_IO_FAILURE");
        assertThat(failedResolver.classify(contract, unavailable, unavailable).outcome())
                .isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void parentDirectorySymlinkReplacementFailsClosed() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        Path parent = Files.createDirectory(root.resolve("parent"));
        Files.writeString(parent.resolve("result.txt"), "before");
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Files.writeString(outside.resolve("result.txt"), "expected");
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        byte[] expected = "expected".getBytes(StandardCharsets.UTF_8);
        EffectContract contract = contract(workspace, "parent/result.txt", true, sha256(expected));
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "parent path race observation");

        Path moved = root.resolve("parent-before-replacement");
        Files.move(parent, moved);
        try {
            Files.createSymbolicLink(parent, outside);
        } catch (UnsupportedOperationException | IOException | SecurityException unsupportedLinks) {
            if (isLinux()) throw new AssertionError("Linux CI must support symlink creation for this race test", unsupportedLinks);
            // The platform disallows symlink creation; restore the safe tree and
            // verify that the observer reports a missing/replaced path as unknown.
            Files.move(moved, parent);
            Files.move(parent, moved);
            Snapshot afterMissing = observer.capture(contract);
            assertThat(observer.classify(contract, before, afterMissing).outcome())
                    .isEqualTo(Outcome.INDETERMINATE);
            return;
        }
        Snapshot after = observer.capture(contract);
        assertThat(after.observed()).isFalse();
        assertThat(observer.classify(contract, before, after).outcome()).isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void rootIdentityReplacementBetweenCapturesIsIndeterminate() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        Files.writeString(root.resolve("result.txt"), "before");
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", true,
                sha256("after".getBytes(StandardCharsets.UTF_8)));
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "root identity observation");

        Files.move(root, temp.resolve("workspace-original"));
        Files.createDirectory(root);
        Files.writeString(root.resolve("result.txt"), "after");
        Snapshot after = observer.capture(contract);
        assertThat(after.observed()).isFalse();
        assertThat(after.failureCode()).isEqualTo("WORKSPACE_ROOT_CHANGED");
        assertThat(observer.classify(contract, before, after).outcome()).isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void stateAlreadyMatchingExpectedPostconditionIsNotReportedAsNotApplied() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        byte[] expected = "already-present".getBytes(StandardCharsets.UTF_8);
        Files.write(root.resolve("result.txt"), expected);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", true, sha256(expected));
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "pre-satisfied postcondition observation");
        Snapshot after = observer.capture(contract);

        var observation = observer.classify(contract, before, after);
        assertThat(observation.outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(observation.reasonCode()).isEqualTo("PRECONDITION_ALREADY_SATISFIED");
    }

    @Test
    void changedOwnerOrIntentBindingBetweenCapturesIsIndeterminate() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        Files.writeString(root.resolve("result.txt"), "before");
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", false, "");
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "owner/intent binding observation");
        Snapshot changedBinding = new Snapshot(before.observerId(), "owner-other", before.intentDigest(),
                before.observationNonce(), before.workspaceIdentity(), before.targetIdentity(), before.pathIdentity(), true,
                before.exists(), before.fileIdentity(), before.sizeBytes(), before.modifiedAtMillis(),
                before.contentSha256(), "", before.capturedAtMonotonicNanos());
        assertThat(observer.classify(contract, changedBinding, before).outcome()).isEqualTo(Outcome.INDETERMINATE);

        EffectContract otherIntent = contract(workspace, "result.txt", true,
                sha256("different desired bytes".getBytes(StandardCharsets.UTF_8)));
        assertThat(observer.classify(otherIntent, before, before).outcome()).isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void equalOrReversedObservationTimeCannotClassifyAWorldChange() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        byte[] desired = "expected".getBytes(StandardCharsets.UTF_8);
        EffectContract contract = contract(workspace, "result.txt", true, sha256(desired));
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "monotonic observation time");
        Files.write(root.resolve("result.txt"), desired);
        Snapshot after = observer.capture(contract);

        var sameTime = observer.classify(contract, before,
                copyAt(after, before.capturedAtMonotonicNanos()));
        assertThat(sameTime.outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(sameTime.reasonCode()).isEqualTo("OBSERVATION_TIME_NOT_MONOTONIC");

        var reversed = observer.classify(contract, before,
                copyAt(after, before.capturedAtMonotonicNanos() - 1));
        assertThat(reversed.outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(reversed.reasonCode()).isEqualTo("OBSERVATION_TIME_NOT_MONOTONIC");
    }

    @Test
    void transientWriteRestoredToTheSameFinalSnapshotRemainsIndeterminate() throws Exception {
        Path root = Files.createDirectory(temp.resolve("workspace"));
        Path target = root.resolve("result.txt");
        byte[] initial = "original".getBytes(StandardCharsets.UTF_8);
        byte[] transientBytes = "temporary-write".getBytes(StandardCharsets.UTF_8);
        byte[] expected = "desired-final-state".getBytes(StandardCharsets.UTF_8);
        Files.write(target, initial);
        var originalModifiedTime = Files.getLastModifiedTime(target);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner-17", root);
        EffectContract contract = contract(workspace, "result.txt", true, sha256(expected));
        LocalFileEffectObserver observer = observer(workspace);
        Snapshot before = observer.capture(contract);
        requireSecureObservation(before, "transient write observation");

        Files.write(target, transientBytes);
        Files.write(target, initial);
        Files.setLastModifiedTime(target, originalModifiedTime);
        Snapshot after = observer.capture(contract);
        assertThat(after.contentSha256()).isEqualTo(before.contentSha256());
        // ctime can change even with restored mtime; its granularity is a filesystem
        // property, so neither equal nor different metadata proves non-dispatch.
        assertThat(after.sizeBytes()).isEqualTo(before.sizeBytes());
        assertThat(after.modifiedAtMillis()).isEqualTo(before.modifiedAtMillis());

        var result = observer.classify(contract, before, after);
        assertThat(result.outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(result.reasonCode()).isIn("FINAL_STATE_UNCHANGED", "POSTCONDITION_NOT_MET");
    }

    private static LocalFileEffectObserver observer(AuthorizedWorkspace authorized) {
        AtomicReference<AuthorizedWorkspace> current = new AtomicReference<>(authorized);
        return new LocalFileEffectObserver(owner -> {
            AuthorizedWorkspace resolved = current.get();
            if (!resolved.ownerId().equals(owner)) throw new IOException("owner mismatch");
            return resolved;
        }, 1_048_576);
    }

    private static EffectContract contract(AuthorizedWorkspace workspace, String target,
                                           boolean expectedExists, String expectedDigest) {
        return new EffectContract(workspace, target, expectedExists, expectedDigest,
                EffectContract.newObservationNonce());
    }

    private static Snapshot copyAt(Snapshot source, long monotonicNanos) {
        return new Snapshot(source.observerId(), source.ownerId(), source.intentDigest(),
                source.observationNonce(), source.workspaceIdentity(), source.targetIdentity(),
                source.pathIdentity(), source.authoritative(), source.exists(), source.fileIdentity(),
                source.sizeBytes(), source.modifiedAtMillis(), source.contentSha256(), source.failureCode(),
                monotonicNanos);
    }

    private static void requireSecureObservation(Snapshot snapshot, String operation) {
        if (isLinux()) {
            assertThat(snapshot.observed())
                    .as("Linux CI must support native descriptor statx for %s; failure=%s",
                            operation, snapshot.failureCode())
                    .isTrue();
        } else {
            assumeTrue(snapshot.observed(), "platform lacks Linux native descriptor backend; " + operation + " skipped");
        }
    }

    private static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux");
    }

    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
