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
import java.util.List;
import java.util.Optional;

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
    private RunScope scope;

    @BeforeEach void setUp() {
        OwnerContext.setCurrentUser(5L);
        OwnerContext.setCurrentTenant("tenant-5");
        WorkspaceContext.setRootOverride(root);
        WorkspaceContext.setSessionOverride(SESSION);
        AgentLoop.setCurrentSession(SESSION);
        PermissionContext.force(SESSION, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        scope = RunScope.capture().withSession(SESSION);
        registry = new ToolRegistry();
        BuiltinTools builtin = new BuiltinTools();
        ReflectionTestUtils.setField(builtin, "registry", registry);
        ReflectionTestUtils.invokeMethod(builtin, "registerFileTools");
        controls = new ExecutionControl(60_000L, 100, 100_000L);
        controls.start(SESSION);
        permissions = new SessionPermissionStore();
        permissions.setMode(SESSION, PermissionMode.ACCEPT_EDITS);
        permissions.setConfirmPolicy(SESSION, ConfirmPolicy.AUTO);
        journal = new RecordingJournal(new AgentDataPaths(root.toString()));
        ToolExecutionGuards guards = new ToolExecutionGuards(registry, new AgentToolsProperties());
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

    private ToolInvocation invoke(String arguments) {
        return pipeline.invoke(ToolRequest.of(scope, "write_file", arguments, 1, "run-1"));
    }

    private static final class RecordingJournal implements ActionJournal, AutoCloseable {
        private final FileActionJournal delegate;
        int preCount;
        int postCount;
        boolean failPre;
        boolean failPost;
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
            if (failPre) throw new IllegalStateException("simulated durable pre-evidence failure");
            preEvidence = evidence;
        }
        @Override public void appendWithEffectEvidence(ActionJournalEntry operation, ActionJournalEntry effect,
                                                        ActionEffectEvidence evidence) {
            postCount++;
            evidence.requireTerminals(operation, effect);
            if (failPost) throw new IllegalStateException("simulated transactional post failure");
            delegate.append(operation);
            delegate.append(effect);
        }
        @Override public void close() { delegate.close(); }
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
