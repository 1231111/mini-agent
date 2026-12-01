package com.miniagent.agent.execution;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.ExecPolicyService;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.FileChangeLedger;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.common.permission.ExecPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Real BuiltinTools preparation, ToolPipeline dispatch, and a durable journal boundary. */
class ToolPipelineFileEffectIntegrationTest {
    private static final String SESSION = "file-effect-integration";
    @TempDir Path root;
    private ToolRegistry registry;
    private ExecutionControl controls;
    private SessionPermissionStore permissions;
    private RecordingJournal journal;
    private ToolPipeline pipeline;
    private ToolExecutionGuards guards;
    private RunScope scope;
    private FileChangeLedger ledger;

    @BeforeEach void setUp() {
        OwnerContext.setCurrentUser(5L);
        OwnerContext.setCurrentTenant("tenant-5");
        WorkspaceContext.setRootOverride(root);
        WorkspaceContext.setSessionOverride(SESSION);
        AgentLoop.setCurrentSession(SESSION);
        PermissionContext.force(SESSION, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        scope = RunScope.capture().withSession(SESSION);
        registry = new ToolRegistry();
        ledger = new FileChangeLedger();
        BuiltinTools builtin = new BuiltinTools();
        ReflectionTestUtils.setField(builtin, "registry", registry);
        ReflectionTestUtils.setField(builtin, "fileChangeLedger", ledger);
        ReflectionTestUtils.invokeMethod(builtin, "registerFileTools");
        controls = new ExecutionControl(60_000L, 100, 100_000L);
        controls.start(SESSION);
        permissions = new SessionPermissionStore();
        permissions.setMode(SESSION, PermissionMode.ACCEPT_EDITS);
        permissions.setConfirmPolicy(SESSION, ConfirmPolicy.AUTO);
        journal = new RecordingJournal(new AgentDataPaths(root.toString()));
        guards = new ToolExecutionGuards(registry, new AgentToolsProperties());
        pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), permissions, journal, guards,
                registry, new ExecPolicyService("allow", "", permissions));
        pipeline.setLocalFileEffectObserver(new LocalFileEffectObserver(
                owner -> com.miniagent.agent.effect.EffectContract.AuthorizedWorkspace.pin(owner, root), 8 * 1024 * 1024));
    }

    @AfterEach void tearDown() {
        journal.close();
        PermissionContext.clear();
        AgentLoop.clearCurrentSession();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void strictModeFailsClosedBeforePreEvidenceAndAnyWrite() {
        ReflectionTestUtils.setField(pipeline, "fileVerificationRequired", true);
        ToolInvocation result = invoke("{\"path\":\"blocked.txt\",\"content\":\"must not be written\"}");
        assertThat(result.result().isSuccess()).isFalse();
        assertThat(Files.exists(root.resolve("blocked.txt"))).isFalse();
        assertThat(journal.preCount).isZero();
    }

    @Test void durablePreFailureDoesNotDispatchThePreparedWrite() {
        journal.failPre = true;
        ToolInvocation result = invoke("{\"path\":\"pre-failure.txt\",\"content\":\"must not be written\"}");
        assertThat(result.result().isSuccess()).isFalse();
        assertThat(journal.preCount).isEqualTo(1);
        assertThat(Files.exists(root.resolve("pre-failure.txt"))).isFalse();
    }

    @Test void postCommitFailureReturnsUnknownAfterActualWriteWithoutFalseSuccess() throws Exception {
        journal.failPost = true;
        ToolInvocation result = invoke("{\"path\":\"post-failure.txt\",\"content\":\"written once\"}");
        assertThat(Files.readString(root.resolve("post-failure.txt"))).isEqualTo("written once");
        assertThat(journal.preCount).isEqualTo(1);
        assertThat(journal.postCount).isEqualTo(1);
        assertThat(result.result().status()).isEqualTo(ToolStatus.UNKNOWN);
    }

    @Test void observerThrowsAfterWriterCommitsBothReceiptsRemainQuarantinedAndRetryIsBlocked() throws Exception {
        pipeline.setLocalFileEffectObserver(new ThrowAfterPreObserver());
        String arguments = "{\"path\":\"observer-failure.txt\",\"content\":\"written before failure\"}";
        ToolInvocation first = invoke(arguments);
        assertThat(Files.readString(root.resolve("observer-failure.txt"))).isEqualTo("written before failure");
        assertThat(first.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(journal.preEvidence).isNotNull();
        assertThat(journal.latest(journal.preEvidence.operationKey())).isPresent()
                .get().satisfies(entry -> assertThat(entry.status()).isEqualTo(ActionExecutionStatus.RUNNING));
        assertThat(journal.latest(journal.preEvidence.effectKey())).isPresent()
                .get().satisfies(entry -> assertThat(entry.status()).isEqualTo(ActionExecutionStatus.RUNNING));
        assertThat(journal.unresolved()).hasSize(2)
                .allSatisfy(entry -> {
                    assertThat(entry.status()).isEqualTo(ActionExecutionStatus.RUNNING);
                    assertThat(entry.errorCode()).isNotEqualTo(ActionJournal.EFFECT_RETRY_NO_DISPATCH);
                });

        ToolInvocation retry = invoke(arguments);
        assertThat(retry.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(Files.readString(root.resolve("observer-failure.txt"))).isEqualTo("written before failure");
        assertThat(journal.preCount).isEqualTo(1);
    }

    @Test void preparationDeadlineReturnsBeforeUncooperativeObserverAndFencesItsLateCompletion() throws Exception {
        BlockingPreObserver observer = new BlockingPreObserver();
        pipeline.setLocalFileEffectObserver(observer);
        FutureTask<ToolInvocation> call = new FutureTask<>(() -> pipeline.invoke(
                ToolRequest.of(scope, "write_file", "{\"path\":\"late-prepare.txt\",\"content\":\"blocked\"}", 1, "run-1")
                        .withExecutionBudget(1)));
        Thread.ofVirtual().start(call);
        try {
            assertThat(observer.entered.await(5, TimeUnit.SECONDS)).isTrue();
            ToolInvocation result = call.get(5, TimeUnit.SECONDS);
            assertThat(result.result().status()).isEqualTo(ToolStatus.TIMEOUT);
            assertThat(observer.deadlineBound).isTrue();
            assertThat(guards.hasActiveHandlers(SESSION)).isTrue();
            assertThat(journal.preCount).isZero();
            assertThat(root.resolve("late-prepare.txt")).doesNotExist();
        } finally {
            observer.release.countDown();
            awaitWorkerExit();
        }
        assertThat(journal.preCount).isZero();
        assertThat(journal.postCount).isZero();
        assertThat(root.resolve("late-prepare.txt")).doesNotExist();
    }

    @Test void cancellationDuringPreparationFencesItsLateCompletionBeforeDurablePreCommit() throws Exception {
        BlockingPreObserver observer = new BlockingPreObserver();
        pipeline.setLocalFileEffectObserver(observer);
        FutureTask<ToolInvocation> call = new FutureTask<>(() -> invoke(
                "{\"path\":\"cancelled-prepare.txt\",\"content\":\"blocked\"}"));
        Thread.ofVirtual().start(call);
        try {
            assertThat(observer.entered.await(5, TimeUnit.SECONDS)).isTrue();
            controls.cancel(SESSION);
            ToolInvocation result = call.get(5, TimeUnit.SECONDS);
            assertThat(result.result().status()).isEqualTo(ToolStatus.CANCELLED);
            assertThat(guards.hasActiveHandlers(SESSION)).isTrue();
            assertThat(journal.preCount).isZero();
        } finally {
            observer.release.countDown();
            awaitWorkerExit();
        }
        assertThat(journal.preCount).isZero();
        assertThat(journal.postCount).isZero();
        assertThat(root.resolve("cancelled-prepare.txt")).doesNotExist();
    }

    @Test void timeoutDuringDurablePreCommitKeepsBothReceiptsRunningAndCannotDispatchWhenCommitReturns() throws Exception {
        journal.blockPre = true;
        FutureTask<ToolInvocation> call = new FutureTask<>(() -> pipeline.invoke(
                ToolRequest.of(scope, "write_file", "{\"path\":\"late-commit.txt\",\"content\":\"blocked\"}", 1, "run-1")
                        .withExecutionBudget(1)));
        Thread.ofVirtual().start(call);
        try {
            assertThat(journal.preEntered.await(5, TimeUnit.SECONDS)).isTrue();
            ToolInvocation result = call.get(5, TimeUnit.SECONDS);
            assertThat(result.result().status()).isEqualTo(ToolStatus.UNKNOWN);
            assertThat(journal.unresolved()).hasSize(2)
                    .allSatisfy(entry -> assertThat(entry.status()).isEqualTo(ActionExecutionStatus.RUNNING));
            assertThat(root.resolve("late-commit.txt")).doesNotExist();
        } finally {
            journal.preRelease.countDown();
            awaitWorkerExit();
        }
        assertThat(journal.preCount).isEqualTo(1);
        assertThat(journal.postCount).isZero();
        assertThat(journal.unresolved()).hasSize(2)
                .allSatisfy(entry -> assertThat(entry.status()).isEqualTo(ActionExecutionStatus.RUNNING));
        assertThat(root.resolve("late-commit.txt")).doesNotExist();
    }

    @Test void undoRetainsHistoryUntilTheMatchingDurableTerminalsHaveCommitted() throws Exception {
        Path target = seedUndo();
        pipeline.setLocalFileEffectObserver(new AppliedUndoObserver());
        journal.beforePost = () -> {
            assertThat(Files.exists(target)).isTrue();
            assertThat(ledger.capture(target).accepted()).isFalse();
            assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(1);
        };
        ToolInvocation result = invokeUndo(10);
        assertThat(result.result().isSuccess()).isTrue();
        assertThat(journal.postCount).isEqualTo(1);
        assertThat(Files.readString(target)).isEqualTo("old");
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(0);
        assertThat(ledger.capture(target).accepted()).isTrue();
    }

    @Test void failedDurableUndoCompletionRetainsHistoryAndFenceDespiteAppliedReadback() throws Exception {
        Path target = seedUndo();
        pipeline.setLocalFileEffectObserver(new AppliedUndoObserver());
        journal.failPost = true;
        ToolInvocation result = invokeUndo(10);
        assertThat(result.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(Files.readString(target)).isEqualTo("old");
        assertThat(ledger.capture(target).accepted()).isFalse();
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(1);
        assertThat(journal.unresolved()).hasSize(2);
        assertThat(invokeUndo(10).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(journal.preCount).isEqualTo(1);
    }

    @Test void authoritativeUndoReadbackArrivingAfterTimeoutCannotReleaseHistoryOrFence() throws Exception {
        Path target = seedUndo();
        AppliedUndoObserver observer = new AppliedUndoObserver();
        observer.blockPost = true;
        pipeline.setLocalFileEffectObserver(observer);
        FutureTask<ToolInvocation> call = new FutureTask<>(() -> invokeUndo(1));
        Thread.ofVirtual().start(call);
        try {
            assertThat(observer.postEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(call.get(5, TimeUnit.SECONDS).result().status()).isEqualTo(ToolStatus.UNKNOWN);
            assertThat(Files.readString(target)).isEqualTo("old");
            assertThat(ledger.capture(target).accepted()).isFalse();
        } finally {
            observer.postRelease.countDown();
            awaitWorkerExit();
        }
        assertThat(journal.postCount).isZero();
        assertThat(ledger.capture(target).accepted()).isFalse();
        assertThat(ReflectionTestUtils.getField(ledger, "globalRetainedCount")).isEqualTo(1);
        assertThat(journal.unresolved()).hasSize(2)
                .allSatisfy(entry -> assertThat(entry.status()).isEqualTo(ActionExecutionStatus.RUNNING));
    }

    @Test void localUndoCompletionFailureDoesNotRewriteAlreadyCommittedSuccessfulTerminals() throws Exception {
        Path target = seedUndo();
        pipeline.setLocalFileEffectObserver(new AppliedUndoObserver());
        // Simulate local bookkeeping becoming unavailable while persistence commits.
        journal.beforePost = () -> ((java.util.Map<?, ?>) ReflectionTestUtils.getField(ledger, "changes")).clear();
        ToolInvocation result = invokeUndo(10);
        assertThat(result.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(Files.readString(target)).isEqualTo("old");
        assertThat(ledger.capture(target).accepted()).isFalse();
        assertThat(journal.latest(journal.preEvidence.operationKey())).isPresent()
                .get().satisfies(entry -> assertThat(entry.status()).isEqualTo(ActionExecutionStatus.SUCCEEDED));
        assertThat(journal.latest(journal.preEvidence.effectKey())).isPresent()
                .get().satisfies(entry -> assertThat(entry.status()).isEqualTo(ActionExecutionStatus.SUCCEEDED));
        assertThat(journal.postCount).isEqualTo(1);
    }

    private Path seedUndo() throws Exception {
        Path target = root.resolve("undo.txt");
        Files.writeString(target, "old");
        var before = ledger.capture(target);
        assertThat(before.accepted()).isTrue();
        Files.writeString(target, "new");
        ledger.record(before, "new".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return target;
    }

    private ToolInvocation invokeUndo(long seconds) {
        return pipeline.invoke(ToolRequest.of(scope, "undo_last_file_change", "{}", 1, "undo-run")
                .withExecutionBudget(seconds));
    }

    private void awaitWorkerExit() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (guards.hasActiveHandlers(SESSION) && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(guards.hasActiveHandlers(SESSION)).isFalse();
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        for (;;) {
            try { latch.await(); return; }
            catch (InterruptedException ignored) { /* Deliberately emulate an uncooperative preparer/storage call. */ }
        }
    }

    private ToolInvocation invoke(String arguments) {
        return pipeline.invoke(ToolRequest.of(scope, "write_file", arguments, 1, "run-1"));
    }

    private static final class RecordingJournal implements ActionJournal, AutoCloseable {
        private final FileActionJournal delegate;
        int preCount;
        int postCount;
        boolean failPre;
        boolean failPost;
        boolean blockPre;
        Runnable beforePost = () -> { };
        final CountDownLatch preEntered = new CountDownLatch(1);
        final CountDownLatch preRelease = new CountDownLatch(1);
        ActionEffectEvidence preEvidence;

        RecordingJournal(AgentDataPaths paths) {
            delegate = new FileActionJournal(paths);
            delegate.initialize();
        }
        @Override public Claim claim(ActionJournalKey key, String tool, String hash, boolean retry) {
            return delegate.claim(key, tool, hash, retry);
        }
        @Override public Claim claimEffect(ActionJournalKey key, String tool, String hash) {
            return delegate.claimEffect(key, tool, hash);
        }
        @Override public void append(ActionJournalEntry entry) { delegate.append(entry); }
        @Override public Optional<ActionJournalEntry> latest(ActionJournalKey key) { return delegate.latest(key); }
        @Override public List<ActionJournalEntry> unresolved() { return delegate.unresolved(); }
        @Override public void recordEffectPre(ActionEffectEvidence evidence) {
            preCount++;
            evidence.requirePreObservation();
            if (blockPre) {
                preEntered.countDown();
                awaitUninterruptibly(preRelease);
            }
            if (failPre) throw new IllegalStateException("simulated durable pre-evidence failure");
            preEvidence = evidence;
        }
        @Override public void appendWithEffectEvidence(ActionJournalEntry operation, ActionJournalEntry effect,
                                                        ActionEffectEvidence evidence) {
            postCount++;
            evidence.requireTerminals(operation, effect);
            beforePost.run();
            if (failPost) throw new IllegalStateException("simulated transactional post failure");
            delegate.append(operation);
            delegate.append(effect);
        }
        @Override public void close() { delegate.close(); }
    }

    /** Trusted protocol fixture only; does not certify the native writer or observer. */
    private final class AppliedUndoObserver implements EffectObserver {
        boolean blockPost;
        private int captures;
        final CountDownLatch postEntered = new CountDownLatch(1);
        final CountDownLatch postRelease = new CountDownLatch(1);
        @Override public String observerId() { return "applied-undo-fixture"; }
        @Override public Authority authority() { return Authority.AUTHORITATIVE; }
        @Override public Snapshot capture(EffectContract contract) {
            if (++captures > 1 && blockPost) {
                postEntered.countDown();
                awaitUninterruptibly(postRelease);
            }
            try {
                Path target = root.resolve(contract.relativeTarget());
                boolean exists = Files.exists(target);
                byte[] content = exists ? Files.readAllBytes(target) : new byte[0];
                return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(),
                        contract.observationNonce(), contract.workspace().rootIdentity(), "b".repeat(64), "c".repeat(64),
                        true, exists, exists ? "fixture-file" : "", content.length,
                        exists ? Files.getLastModifiedTime(target).toMillis() : 0,
                        exists ? HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)) : "",
                        "", System.nanoTime());
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }
        @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
            boolean applied = after.exists() == contract.expectedPostExists()
                    && (!after.exists() || after.contentSha256().equals(contract.expectedPostSha256()));
            return new EffectObservation(applied ? Outcome.APPLIED : Outcome.INDETERMINATE,
                    Authority.AUTHORITATIVE, before, after, applied ? "FIXTURE_APPLIED" : "FIXTURE_UNCONFIRMED");
        }
    }

    private static final class BlockingPreObserver implements EffectObserver {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean deadlineBound;
        @Override public String observerId() { return "blocking-pre-observer"; }
        @Override public Authority authority() { return Authority.NON_AUTHORITATIVE; }
        @Override public Snapshot capture(EffectContract contract) {
            deadlineBound = com.miniagent.agent.tool.ToolExecutionDeadline.current() != null;
            entered.countDown();
            awaitUninterruptibly(release);
            return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(),
                    contract.observationNonce(), contract.workspace().rootIdentity(), "a".repeat(64),
                    "b".repeat(64), false, false, "", 0, 0, "", "OBSERVER_UNAVAILABLE", System.nanoTime());
        }
        @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
            throw new AssertionError("A stopped preparation cannot reach post observation");
        }
    }

    /** Throws only when the real write has completed and the pipeline requests a post snapshot. */
    private static final class ThrowAfterPreObserver implements EffectObserver {
        private int captures;
        @Override public String observerId() { return "test-throwing-file-observer"; }
        @Override public Snapshot capture(EffectContract contract) {
            if (++captures > 1) throw new IllegalStateException("simulated post observation failure");
            String targetDigest = "a".repeat(64);
            return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(),
                    contract.observationNonce(), contract.workspace().rootIdentity(), targetDigest,
                    "b".repeat(64), false, false, "", 0, 0, "", "OBSERVER_UNAVAILABLE", System.nanoTime());
        }
        @Override public Authority authority() { return Authority.NON_AUTHORITATIVE; }
        @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
            throw new AssertionError("classification cannot occur after a failed capture");
        }
    }
}
