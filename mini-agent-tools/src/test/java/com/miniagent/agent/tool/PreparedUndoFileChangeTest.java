package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Protocol contracts using a trusted fixture observer, not native-platform writer acceptance. */
class PreparedUndoFileChangeTest {
    @TempDir Path workspace;
    private final FileChangeLedger ledger = new FileChangeLedger();
    private final ToolRegistry registry = new ToolRegistry();
    private final FixtureObserver observer = new FixtureObserver();
    private EffectContract.AuthorizedWorkspace pin;
    private final AtomicInteger commits = new AtomicInteger();

    @BeforeEach void setup() throws Exception {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("3");
        WorkspaceContext.setSessionOverride("undo-session");
        WorkspaceContext.setRootOverride(workspace);
        pin = EffectContract.AuthorizedWorkspace.pin(LocalFileEffectObserver.currentOwnerIdentity(), workspace);
        BuiltinTools tools = new BuiltinTools();
        ReflectionTestUtils.setField(tools, "registry", registry);
        ReflectionTestUtils.setField(tools, "fileChangeLedger", ledger);
        ReflectionTestUtils.invokeMethod(tools, "registerFileTools");
    }

    @AfterEach void cleanup() {
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void restoringExistingFileRequiresPreparedCommitAndPairedObservation() throws Exception {
        Path target = seed("old", "new");
        ToolRegistry.PreparedHandle handle = registry.prepareEffect("undo_last_file_change", "{}", context());
        assertThat(handle.rejected()).isFalse();
        assertThat(handle.contract().relativeTarget()).isEqualTo("page.txt");
        assertThat(handle.contract().expectedPostSha256()).isEqualTo(sha("old".getBytes(StandardCharsets.UTF_8)));
        assertThat(Files.readString(target)).isEqualTo("new");
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        registry.commitPrepared(handle);
        var execution = registry.executePrepared(handle);
        assertThat(execution.result().isSuccess()).isTrue();
        assertThat(execution.observation().outcome()).isEqualTo(EffectObserver.Outcome.APPLIED);
        assertThat(Files.readString(target)).isEqualTo("old");
        assertThat(commits).hasValue(1);
        assertThat(execution.completionHandle()).isNotNull();
        assertThat(ledger.capture(target).accepted()).isFalse();
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(1);
        registry.acknowledgePreparedCompletion(execution.completionHandle());
        FileChangeLedger.Snapshot available = ledger.capture(target);
        assertThat(available.accepted()).isTrue();
        ledger.cancel(available);
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(0);
        assertThat(ledger.prepareUndo(pin).accepted()).isFalse();
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.acknowledgePreparedCompletion(execution.completionHandle()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void undoingCreationBindsAbsencePostconditionAndUsesTheSamePreparedPath() throws Exception {
        Path target = seed(null, "created");
        var handle = registry.prepareEffect("undo_last_file_change", "{}", context());
        assertThat(handle.contract().expectedPostExists()).isFalse();
        assertThat(handle.contract().expectedPostSha256()).isEmpty();
        registry.commitPrepared(handle);
        var execution = registry.executePrepared(handle);
        assertThat(execution.result().isSuccess()).isTrue();
        assertThat(execution.after().exists()).isFalse();
        assertThat(Files.exists(target)).isFalse();
        assertThat(ledger.capture(target).accepted()).isFalse();
        assertThatThrownBy(() -> new ToolRegistry().acknowledgePreparedCompletion(execution.completionHandle()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ledger.capture(target).accepted()).isFalse();
        registry.acknowledgePreparedCompletion(execution.completionHandle());
        FileChangeLedger.Snapshot available = ledger.capture(target);
        assertThat(available.accepted()).isTrue();
        ledger.cancel(available);
    }

    @Test void directSuccessfulExecutionWithoutDurableAcknowledgementRetainsHistoryAndFence() throws Exception {
        Path target = seed("old", "new");
        var handle = registry.prepareEffect("undo_last_file_change", "{}", context());
        registry.commitPrepared(handle);
        var execution = registry.executePrepared(handle);
        assertThat(execution.result().isSuccess()).isTrue();
        assertThat(execution.observation().outcome()).isEqualTo(EffectObserver.Outcome.APPLIED);
        assertThat(Files.readString(target)).isEqualTo("old");
        assertThat(ledger.capture(target).accepted()).isFalse();
        ReflectionTestUtils.invokeMethod(ledger, "pruneExpired", System.currentTimeMillis() + 172_800_000L);
        assertThat(ledger.capture(target).accepted()).isFalse();
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedBytes")).isEqualTo(3L);
    }

    @Test void changedBytesAndChangedSessionRejectBeforeMutation() throws Exception {
        Path target = seed("old", "new");
        var changed = registry.prepareEffect("undo_last_file_change", "{}", context());
        registry.commitPrepared(changed);
        Files.writeString(target, "external");
        assertThat(registry.executePrepared(changed).result().errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.readString(target)).isEqualTo("external");
        Files.writeString(target, "new");
        var differentSession = registry.prepareEffect("undo_last_file_change", "{}", context());
        registry.commitPrepared(differentSession);
        WorkspaceContext.setSessionOverride("other-session");
        assertThat(registry.executePrepared(differentSession).result().errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.readString(target)).isEqualTo("new");
    }

    @Test void aNewHistoryEntryWithTheSameBytesRevokesTheOldUndoPlan() throws Exception {
        Path target = seed("old", "new");
        var handle = registry.prepareEffect("undo_last_file_change", "{}", context());
        var sameBytes = ledger.capture(target);
        ledger.record(sameBytes, "new".getBytes(StandardCharsets.UTF_8));
        registry.commitPrepared(handle);
        assertThat(registry.executePrepared(handle).result().errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.readString(target)).isEqualTo("new");
    }

    @Test void unverifiedPostObservationRetainsHistoryAndFencesFurtherWrites() throws Exception {
        Path target = seed("old", "new");
        var handle = registry.prepareEffect("undo_last_file_change", "{}", context());
        registry.commitPrepared(handle);
        observer.failAfterCapture = true;
        var execution = registry.executePrepared(handle);
        assertThat(execution.observation().outcome()).isEqualTo(EffectObserver.Outcome.INDETERMINATE);
        assertThat(execution.completionHandle()).isNull();
        assertThat(Files.readString(target)).isEqualTo("old");
        assertThat(ledger.capture(target).accepted()).isFalse();
        ReflectionTestUtils.invokeMethod(ledger, "pruneExpired", System.currentTimeMillis() + 172_800_000L);
        assertThat(ledger.capture(target).accepted()).isFalse();
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedBytes")).isEqualTo(3L);
    }

    @Test void mismatchedOwnerAndStrictRequestsNeverPrepareAnUndo() throws Exception {
        Path target = seed("old", "new");
        var strict = registry.prepareEffect("undo_last_file_change", "{}",
                new EffectExecutionContext(true, pin, observer, "a".repeat(64), (contract, before) -> commits.incrementAndGet()));
        assertThat(strict.rejected()).isTrue();
        assertThat(strict.rejectedBeforeDispatch().errorCode()).isEqualTo(ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        registry.discardPrepared(strict);
        OwnerContext.setCurrentUser(8L);
        var foreign = registry.prepareEffect("undo_last_file_change", "{}", context());
        assertThat(foreign.rejected()).isTrue();
        assertThat(foreign.rejectedBeforeDispatch().errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        registry.discardPrepared(foreign);
        assertThat(Files.readString(target)).isEqualTo("new");
        assertThat(commits).hasValue(0);
    }

    @Test void nativeObserverCannotDispatchUndoWhenItsPlatformIsNonAuthoritative() throws Exception {
        Path target = seed("old", "new");
        LocalFileEffectObserver nativeObserver = new LocalFileEffectObserver(owner -> pin, 8L * 1024 * 1024);
        if (nativeObserver.authority() == EffectObserver.Authority.AUTHORITATIVE) return;
        var handle = registry.prepareEffect("undo_last_file_change", "{}",
                new EffectExecutionContext(false, pin, nativeObserver, "a".repeat(64),
                        (contract, before) -> commits.incrementAndGet()));
        assertThat(handle.rejected()).isTrue();
        registry.discardPrepared(handle);
        assertThat(Files.readString(target)).isEqualTo("new");
        assertThat(commits).hasValue(0);
    }

    private Path seed(String original, String current) throws Exception {
        Path target = workspace.resolve("page.txt");
        if (original != null) Files.writeString(target, original);
        FileChangeLedger.Snapshot before = ledger.capture(target);
        assertThat(before.accepted()).isTrue();
        byte[] after = current.getBytes(StandardCharsets.UTF_8);
        Files.write(target, after);
        ledger.record(before, after);
        return target;
    }

    private EffectExecutionContext context() {
        return new EffectExecutionContext(false, pin, observer, "a".repeat(64),
                (contract, before) -> commits.incrementAndGet());
    }

    private static String sha(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private final class FixtureObserver implements EffectObserver {
        private boolean failAfterCapture;
        @Override public String observerId() { return "test-undo-observer"; }
        @Override public Authority authority() { return Authority.AUTHORITATIVE; }
        @Override public Snapshot capture(EffectContract contract) {
            try {
                Path target = workspace.resolve(contract.relativeTarget());
                boolean exists = Files.exists(target);
                byte[] content = exists ? Files.readAllBytes(target) : new byte[0];
                return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(),
                        contract.observationNonce(), contract.workspace().rootIdentity(), "b".repeat(64),
                        "c".repeat(64), !failAfterCapture, exists, exists ? "test-file" : "", content.length,
                        exists ? Files.getLastModifiedTime(target).toMillis() : 0, exists ? sha(content) : "",
                        failAfterCapture ? "FIXTURE_POST_UNAVAILABLE" : "", System.nanoTime());
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }
        @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
            boolean matches = before.observed() && after.observed()
                    && after.exists() == contract.expectedPostExists()
                    && (!after.exists() || after.contentSha256().equals(contract.expectedPostSha256()));
            return new EffectObservation(matches ? Outcome.APPLIED : Outcome.INDETERMINATE,
                    Authority.AUTHORITATIVE, before, after, matches ? "FIXTURE_APPLIED" : "FIXTURE_UNCONFIRMED");
        }
    }
}
