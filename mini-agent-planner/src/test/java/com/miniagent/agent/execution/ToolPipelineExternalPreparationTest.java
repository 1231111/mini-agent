package com.miniagent.agent.execution;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.ExecPolicyService;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.tool.ExternalPreparationFixtureTools;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** External-preparation protocol fixtures; not browser, platform, or native writer acceptance. */
class ToolPipelineExternalPreparationTest {
    private static final String SESSION = "external-preparation";
    @TempDir Path root;
    private final ExternalPreparationFixtureTools.State fixture = new ExternalPreparationFixtureTools.State();
    private ToolPipeline pipeline;
    private ToolExecutionGuards guards;
    private ExecutionControl controls;
    private RecordingJournal journal;
    private RunScope scope;

    @BeforeEach void setup() {
        OwnerContext.setCurrentUser(5L); OwnerContext.setCurrentTenant("tenant-5");
        WorkspaceContext.setRootOverride(root); WorkspaceContext.setSessionOverride(SESSION);
        AgentLoop.setCurrentSession(SESSION);
        PermissionContext.force(SESSION, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        scope = RunScope.capture().withSession(SESSION);
        ToolRegistry registry = new ToolRegistry();
        ExternalPreparationFixtureTools.register(registry, fixture);
        controls = new ExecutionControl(60_000L, 100, 100_000L); controls.start(SESSION);
        SessionPermissionStore permissions = new SessionPermissionStore();
        permissions.setMode(SESSION, PermissionMode.ACCEPT_EDITS); permissions.setConfirmPolicy(SESSION, ConfirmPolicy.AUTO);
        journal = new RecordingJournal(new AgentDataPaths(root.toString()));
        guards = new ToolExecutionGuards(registry, new AgentToolsProperties());
        pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), permissions, journal, guards,
                registry, new ExecPolicyService("allow", "", permissions));
        pipeline.setLocalFileEffectObserver(new AppliedFileObserver());
    }

    @AfterEach void cleanup() throws Exception {
        fixture.release.countDown();
        awaitExit();
        journal.close(); PermissionContext.clear(); AgentLoop.clearCurrentSession(); WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant();
    }

    @Test void deadlineAfterExternalBoundaryRetainsClaimsAndLateProviderCannotCommitArtifact() throws Exception {
        fixture.blockAfter = true;
        FutureTask<ToolInvocation> call = start(1);
        assertThat(fixture.after.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(call.get(5, TimeUnit.SECONDS).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(journal.unresolved()).hasSize(2).allSatisfy(entry -> {
            assertThat(entry.status()).isEqualTo(ActionExecutionStatus.RUNNING);
            assertThat(entry.errorCode()).isNotEqualTo(ActionJournal.EFFECT_RETRY_NO_DISPATCH);
        });
        fixture.release.countDown(); awaitExit();
        assertThat(root.resolve("artifact.txt")).doesNotExist();
        assertThat(journal.preCount).isZero(); assertThat(journal.postCount).isZero();
        assertThat(fixture.externalCalls).hasValue(1);
    }

    @Test void cancellationAfterExternalBoundaryKeepsControlSignalAndDoesNotGrantNoDispatchRetry() throws Exception {
        fixture.blockAfter = true;
        FutureTask<ToolInvocation> call = start(10);
        assertThat(fixture.after.await(5, TimeUnit.SECONDS)).isTrue();
        controls.cancel(SESSION);
        ToolInvocation result = call.get(5, TimeUnit.SECONDS);
        assertThat(result.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(result.outcome()).isEqualTo(ToolInvocation.Outcome.CONTROL_STOP);
        assertThat(result.controlStopReason()).isEqualTo(ExecutionControl.StopReason.CANCELLED);
        fixture.release.countDown(); awaitExit();
        assertThat(root.resolve("artifact.txt")).doesNotExist();
        assertThat(journal.unresolved()).hasSize(2);
        assertThat(journal.preCount).isZero();
    }

    @Test void deadlineBeforeBoundaryIsNoDispatchAndLatePreparationCannotBeginExternalWork() throws Exception {
        fixture.blockBefore = true;
        FutureTask<ToolInvocation> call = start(1);
        assertThat(fixture.before.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(call.get(5, TimeUnit.SECONDS).result().status()).isEqualTo(ToolStatus.TIMEOUT);
        fixture.release.countDown(); awaitExit();
        assertThat(fixture.externalCalls).hasValue(0);
        assertThat(root.resolve("artifact.txt")).doesNotExist();
        assertThat(journal.preCount).isZero();
        assertThat(journal.terminals).anySatisfy(entry ->
                assertThat(entry.errorCode()).isEqualTo(ActionJournal.EFFECT_RETRY_NO_DISPATCH));
    }

    @Test void fileAppliedObservationCannotCloseCompoundExternalPreparationAsSuccessful() throws Exception {
        ToolInvocation result = invoke(10);
        assertThat(Files.readString(root.resolve("artifact.txt"))).isEqualTo("artifact");
        assertThat(result.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(journal.preCount).isEqualTo(1); assertThat(journal.postCount).isEqualTo(1);
        assertThat(journal.terminals).hasSize(2).allSatisfy(entry ->
                assertThat(entry.status()).isEqualTo(ActionExecutionStatus.UNKNOWN));
        assertThat(journal.postEvidence.outcome()).isEqualTo(EffectObserver.Outcome.APPLIED);
    }

    @Test void failureAfterExternalBoundaryCannotBeReportedAsSafeUnstartedFailure() {
        fixture.failAfter = true;
        assertThat(invoke(10).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(journal.unresolved()).hasSize(2).allSatisfy(entry ->
                assertThat(entry.errorCode()).isNotEqualTo(ActionJournal.EFFECT_RETRY_NO_DISPATCH));
        assertThat(root.resolve("artifact.txt")).doesNotExist();
    }

    private FutureTask<ToolInvocation> start(long seconds) {
        FutureTask<ToolInvocation> call = new FutureTask<>(() -> invoke(seconds)); Thread.ofVirtual().start(call); return call;
    }
    private ToolInvocation invoke(long seconds) {
        return pipeline.invoke(ToolRequest.of(scope, "browser_screenshot",
                "{\"path\":\"artifact.txt\",\"content\":\"fixture\"}", 1, "external-run").withExecutionBudget(seconds));
    }
    private void awaitExit() throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (guards.hasActiveHandlers(SESSION) && System.nanoTime() < until) Thread.sleep(10);
        assertThat(guards.hasActiveHandlers(SESSION)).isFalse();
    }

    private static final class RecordingJournal implements ActionJournal, AutoCloseable {
        final FileActionJournal delegate;
        final List<ActionJournalEntry> terminals = new ArrayList<>();
        int preCount; int postCount; ActionEffectEvidence postEvidence;
        RecordingJournal(AgentDataPaths paths) { delegate = new FileActionJournal(paths); delegate.initialize(); }
        @Override public Claim claim(ActionJournalKey key, String tool, String hash, boolean retry) { return delegate.claim(key, tool, hash, retry); }
        @Override public Claim claimEffect(ActionJournalKey key, String tool, String hash) { return delegate.claimEffect(key, tool, hash); }
        @Override public void append(ActionJournalEntry entry) { terminals.add(entry); delegate.append(entry); }
        @Override public Optional<ActionJournalEntry> latest(ActionJournalKey key) { return delegate.latest(key); }
        @Override public List<ActionJournalEntry> unresolved() { return delegate.unresolved(); }
        @Override public void recordEffectPre(ActionEffectEvidence evidence) { evidence.requirePreObservation(); preCount++; }
        @Override public void appendWithEffectEvidence(ActionJournalEntry operation, ActionJournalEntry effect, ActionEffectEvidence evidence) {
            evidence.requireTerminals(operation, effect); postCount++; postEvidence = evidence;
            append(operation); append(effect);
        }
        @Override public void close() { delegate.close(); }
    }

    private final class AppliedFileObserver implements EffectObserver {
        @Override public String observerId() { return "external-file-fixture"; }
        @Override public Authority authority() { return Authority.AUTHORITATIVE; }
        @Override public Snapshot capture(EffectContract contract) {
            try {
                Path target = root.resolve(contract.relativeTarget()); boolean exists = Files.exists(target);
                byte[] bytes = exists ? Files.readAllBytes(target) : new byte[0];
                return new Snapshot(observerId(), contract.workspace().ownerId(), contract.intentDigest(), contract.observationNonce(),
                        contract.workspace().rootIdentity(), "b".repeat(64), "c".repeat(64), true, exists,
                        exists ? "fixture-file" : "", bytes.length, exists ? Files.getLastModifiedTime(target).toMillis() : 0,
                        exists ? HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) : "", "", System.nanoTime());
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }
        @Override public EffectObservation classify(EffectContract contract, Snapshot before, Snapshot after) {
            return new EffectObservation(after.exists() && contract.expectedPostSha256().equals(after.contentSha256())
                    ? Outcome.APPLIED : Outcome.INDETERMINATE, Authority.AUTHORITATIVE, before, after, "FIXTURE_ONLY");
        }
    }
}
