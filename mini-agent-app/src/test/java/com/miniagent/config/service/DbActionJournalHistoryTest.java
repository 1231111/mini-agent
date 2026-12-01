package com.miniagent.config.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.execution.ActionExecutionStatus;
import com.miniagent.agent.execution.ActionJournal;
import com.miniagent.agent.execution.ActionJournalEntry;
import com.miniagent.agent.execution.ActionJournalEvent;
import com.miniagent.agent.execution.ActionJournalKey;
import com.miniagent.agent.execution.ActionEffectEvidence;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.migration.V28__DurableActionClaims;
import com.miniagent.migration.V31__ActionReceiptSessionScopeHash;
import com.miniagent.migration.V51__ActionReceiptEventHistory;
import com.miniagent.migration.V52__ActionEffectObservationEvidence;
import com.miniagent.migration.V58__FileTargetClaims;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DbActionJournalHistoryTest {
    @TempDir Path dataRoot;
    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private DbActionJournal journal;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = database("action-history-" + UUID.randomUUID());
        migrateThroughV51(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        journal = newJournal(dataRoot);
        journal.initialize();
    }

    @Test
    void recordsClaimAndTerminalTransitionInOrderAndReadsItAfterRestart() {
        ActionJournalKey key = key("claim-terminal");
        String argumentsHash = digest("arguments");
        ActionJournal.Claim claim = journal.claim(key, "http_post", argumentsHash, false);
        assertThat(claim.acquired()).isTrue();
        journal.append(entry(key, "http_post", argumentsHash, ActionExecutionStatus.SUCCEEDED,
                claim.entry().attempt(), "", "private result message", digest("result")));

        DbActionJournal restarted = newJournal(dataRoot);
        restarted.initialize();
        List<ActionJournalEvent> history = restarted.history(receiptId(key), 20, 0);
        assertThat(history).hasSize(2);
        assertThat(history.get(0)).satisfies(event -> {
            assertThat(event.fromStatus()).isNull();
            assertThat(event.toStatus()).isEqualTo(ActionExecutionStatus.RUNNING);
            assertThat(event.source()).isEqualTo(ActionJournalEvent.Source.CLAIM);
            assertThat(event.attempt()).isEqualTo(1);
        });
        assertThat(history.get(1)).satisfies(event -> {
            assertThat(event.fromStatus()).isEqualTo(ActionExecutionStatus.RUNNING);
            assertThat(event.toStatus()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
            assertThat(event.source()).isEqualTo(ActionJournalEvent.Source.TERMINAL_APPEND);
            assertThat(event.resultDigest()).isEqualTo(digest("result"));
        });
    }

    @Test
    void recordsEffectRetryAsASeparateAttemptTransition() {
        ActionJournalKey key = key("effect-retry");
        String argumentsHash = digest("effect-arguments");
        ActionJournal.Claim first = journal.claimEffect(key, "exec_command", argumentsHash);
        assertThat(first.acquired()).isTrue();
        journal.append(entry(key, "exec_command", argumentsHash, ActionExecutionStatus.FAILED,
                first.entry().attempt(), ActionJournal.EFFECT_RETRY_NO_DISPATCH, "", ""));

        ActionJournal.Claim retry = journal.claimEffect(key, "exec_command", argumentsHash);
        assertThat(retry.acquired()).isTrue();
        assertThat(retry.entry().attempt()).isEqualTo(2);
        assertThat(journal.history(receiptId(key), 20, 0))
                .extracting(ActionJournalEvent::source)
                .containsExactly(ActionJournalEvent.Source.EFFECT_CLAIM,
                        ActionJournalEvent.Source.TERMINAL_APPEND,
                        ActionJournalEvent.Source.EFFECT_RETRY_CLAIM);
    }

    @Test
    void concurrentInitialClaimsWriteExactlyOneSnapshotAndClaimEvent() throws Exception {
        ActionJournalKey key = key("concurrent-claim");
        String argumentsHash = digest("arguments");
        DbActionJournal secondJournal = newJournal(dataRoot.resolve("second"));
        secondJournal.initialize();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> claimWhenReleased(journal, key, argumentsHash, ready, start));
            var second = workers.submit(() -> claimWhenReleased(secondJournal, key, argumentsHash, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .extracting(ActionJournal.Claim::acquired)
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(journal.history(receiptId(key), 20, 0)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt WHERE key_digest=?",
                Integer.class, receiptId(key))).isEqualTo(1);
    }

    @Test
    void staleTerminalAppendDoesNotCreateAnEvent() {
        ActionJournalKey key = key("stale-terminal");
        String argumentsHash = digest("arguments");
        ActionJournal.Claim claim = journal.claim(key, "http_post", argumentsHash, false);
        journal.append(entry(key, "http_post", argumentsHash, ActionExecutionStatus.SUCCEEDED,
                claim.entry().attempt(), "", "", digest("result")));

        assertThatThrownBy(() -> journal.append(entry(key, "http_post", argumentsHash,
                ActionExecutionStatus.FAILED, claim.entry().attempt(), "LATE_FAILURE", "", "")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ACTION_JOURNAL_STALE_OUTCOME");
        assertThat(journal.history(receiptId(key), 20, 0)).hasSize(2);
    }

    @Test
    void effectEvidenceAndTerminalTransitionCommitAtomicallyWithoutPersistingRawOwnerOrFileIdentity() throws Exception {
        ActionJournalKey operation = key("effect-operation");
        ActionJournalKey effect = key("effect-stable");
        String operationHash = digest("operation-arguments");
        String effectHash = digest("stable-intent");
        ActionJournal.Claim operationClaim = journal.claim(operation, "write_file", operationHash, false);
        ActionJournal.Claim effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        ActionEffectEvidence pre = evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE,
                "PREPARED", false);
        journal.recordEffectPre(pre);

        String owner = "private-owner-fixture";
        EffectObserver.Snapshot after = snapshot(owner, "private-inode-marker-" + UUID.randomUUID(), 2);
        ActionEffectEvidence post = evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), after, EffectObserver.Outcome.APPLIED,
                "EXPECTED_POSTCONDITION_OBSERVED", true);
        ActionJournalEntry terminal = entry(operation, "write_file", operationHash,
                ActionExecutionStatus.SUCCEEDED, operationClaim.entry().attempt(), "", "", digest("result"));
        ActionJournalEntry effectTerminal = entry(effect, "write_file", effectHash,
                ActionExecutionStatus.SUCCEEDED, effectClaim.entry().attempt(), "", "", digest("result"));
        journal.appendWithEffectEvidence(terminal, effectTerminal, post);

        assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
        assertThat(journal.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
        assertThat(journal.history(receiptId(operation), 20, 0)).hasSize(2);
        String persistedPre = jdbc.queryForObject("SELECT pre_snapshot_json FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", String.class, receiptId(operation));
        String persistedPost = jdbc.queryForObject("SELECT post_snapshot_json FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", String.class, receiptId(operation));
        assertThat(persistedPre).doesNotContain(owner, "private-inode-marker");
        assertThat(persistedPost).doesNotContain(owner, "private-inode-marker");
        assertThat(jdbc.queryForObject("SELECT outcome FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", String.class, receiptId(operation))).isEqualTo("APPLIED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_file_target_claim WHERE target_digest=?",
                Integer.class, targetIdentity(operation))).isZero();
        assertThat(journal.claimEffect(effect, "write_file", effectHash).acquired()).isFalse();
    }

    @Test
    void postEvidenceFailureRollsBackTerminalSnapshotAndEvent() {
        ActionJournalKey operation = key("effect-rollback-operation");
        ActionJournalKey effect = key("effect-rollback-stable");
        String operationHash = digest("operation-arguments");
        String effectHash = digest("stable-intent");
        ActionJournal.Claim operationClaim = journal.claim(operation, "write_file", operationHash, false);
        ActionJournal.Claim effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        journal.recordEffectPre(evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
        jdbc.execute("ALTER TABLE agent_action_effect_observation ADD CONSTRAINT ck_test_effect_outcome"
                + " CHECK (outcome <> 'APPLIED')");

        ActionEffectEvidence post = evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), snapshot("private-owner-fixture", "inode", 2),
                EffectObserver.Outcome.APPLIED, "EXPECTED_POSTCONDITION_OBSERVED", true);
        ActionJournalEntry terminal = entry(operation, "write_file", operationHash,
                ActionExecutionStatus.SUCCEEDED, operationClaim.entry().attempt(), "", "", digest("result"));
        ActionJournalEntry effectTerminal = entry(effect, "write_file", effectHash,
                ActionExecutionStatus.SUCCEEDED, effectClaim.entry().attempt(), "", "", digest("result"));
        assertThatThrownBy(() -> journal.appendWithEffectEvidence(terminal, effectTerminal, post))
                .isInstanceOf(RuntimeException.class);
        assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(journal.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(journal.history(receiptId(operation), 20, 0)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT post_snapshot_json FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", String.class, receiptId(operation))).isNull();
        assertThat(jdbc.queryForObject("SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?",
                String.class, targetIdentity(operation))).isEqualTo("ACTIVE");
    }

    @Test
    void unknownOutcomeQuarantinesTargetAcrossJournalRestartAndRejectsLateWorkerSuccess() {
        ActionJournalKey operation = key("target-unknown-operation"), effect = key("target-unknown-effect");
        String operationHash = digest("target-unknown-operation-hash"), effectHash = digest("target-unknown-effect-hash");
        var operationClaim = journal.claim(operation, "write_file", operationHash, false);
        var effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        journal.recordEffectPre(evidenceForTarget(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false,
                targetIdentity(operation)));
        var after = snapshot("private-owner-fixture", "inode", 2);
        var unknown = evidenceForTarget(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), after, EffectObserver.Outcome.INDETERMINATE,
                "POSTCONDITION_NOT_MET", true, targetIdentity(operation));
        journal.appendWithEffectEvidence(entry(operation, "write_file", operationHash,
                        ActionExecutionStatus.UNKNOWN, operationClaim.entry().attempt(), "OUTCOME_UNKNOWN", "", ""),
                entry(effect, "write_file", effectHash, ActionExecutionStatus.UNKNOWN,
                        effectClaim.entry().attempt(), "OUTCOME_UNKNOWN", "", ""), unknown);

        assertThat(jdbc.queryForObject("SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?",
                String.class, targetIdentity(operation))).isEqualTo("QUARANTINED");
        DbActionJournal restarted = newJournal(dataRoot.resolve("target-unknown-restart"));
        restarted.initialize();
        ActionJournalKey lateOperation = key("target-late-operation"), lateEffect = key("target-late-effect");
        String lateOperationHash = digest("target-late-operation-hash"), lateEffectHash = digest("target-late-effect-hash");
        var lateOperationClaim = restarted.claim(lateOperation, "edit_file", lateOperationHash, false);
        var lateEffectClaim = restarted.claimEffect(lateEffect, "edit_file", lateEffectHash);
        assertThatThrownBy(() -> restarted.recordEffectPre(evidenceForTarget(lateOperation,
                lateOperationClaim.entry().attempt(), lateEffect, lateEffectClaim.entry().attempt(), null,
                EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, targetIdentity(operation))))
                .isInstanceOf(IllegalStateException.class).hasMessage("ACTION_JOURNAL_FILE_TARGET_BUSY");
        var lateSuccess = evidenceForTarget(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), after, EffectObserver.Outcome.APPLIED,
                "EXPECTED_POSTCONDITION_OBSERVED", true, targetIdentity(operation));
        assertThatThrownBy(() -> restarted.appendWithEffectEvidence(
                entry(operation, "write_file", operationHash, ActionExecutionStatus.SUCCEEDED,
                        operationClaim.entry().attempt(), "", "", digest("late")),
                entry(effect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                        effectClaim.entry().attempt(), "", "", digest("late")), lateSuccess))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?",
                String.class, targetIdentity(operation))).isEqualTo("QUARANTINED");
    }

    @Test
    void distinctOperationsAndToolsCannotClaimTheSameTargetAndAmbiguousLegacyBackfillQuarantinesIt() throws Exception {
        ActionJournalKey firstOperation = key("target-race-first-operation"), firstEffect = key("target-race-first-effect");
        ActionJournalKey secondOperation = key("target-race-second-operation"), secondEffect = key("target-race-second-effect");
        String target = digest("shared-target-across-tools-executions");
        String firstOperationHash = digest("first-operation"), firstEffectHash = digest("first-effect");
        String secondOperationHash = digest("second-operation"), secondEffectHash = digest("second-effect");
        var firstOp = journal.claim(firstOperation, "write_file", firstOperationHash, false);
        var firstEff = journal.claimEffect(firstEffect, "write_file", firstEffectHash);
        journal.recordEffectPre(evidenceForTarget(firstOperation, firstOp.entry().attempt(), firstEffect,
                firstEff.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, target));
        var secondOp = journal.claim(secondOperation, "edit_file", secondOperationHash, false);
        var secondEff = journal.claimEffect(secondEffect, "edit_file", secondEffectHash);
        assertThatThrownBy(() -> journal.recordEffectPre(evidenceForTarget(secondOperation, secondOp.entry().attempt(),
                secondEffect, secondEff.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE,
                "PREPARED", false, target))).isInstanceOf(IllegalStateException.class)
                .hasMessage("ACTION_JOURNAL_FILE_TARGET_BUSY");

        // Simulate an upgrade from an old build which had no target-claim table.
        jdbc.execute("DROP TABLE agent_file_target_claim");
        var thirdOperation = key("target-race-third-operation");
        var thirdEffect = key("target-race-third-effect");
        String thirdOperationHash = digest("third-operation"), thirdEffectHash = digest("third-effect");
        var thirdOp = journal.claim(thirdOperation, "write_file", thirdOperationHash, false);
        var thirdEff = journal.claimEffect(thirdEffect, "write_file", thirdEffectHash);
        // With the table removed, this emulates a legacy second unresolved write
        // recorded by an older replica against the same physical path identity.
        jdbc.update("INSERT INTO agent_action_effect_observation (receipt_key_digest,operation_attempt,effect_key_digest,"
                        + "effect_attempt,scope_digest,intent_digest,observation_nonce,observer_id,authority,outcome,reason_code,"
                        + "required_flag,dispatched_flag,pre_snapshot_json,pre_snapshot_digest,post_snapshot_json,created_ms,updated_ms)"
                        + " SELECT ?,?,?,?,scope_digest,intent_digest,observation_nonce,observer_id,authority,outcome,reason_code,"
                        + "required_flag,dispatched_flag,pre_snapshot_json,pre_snapshot_digest,post_snapshot_json,created_ms,updated_ms"
                        + " FROM agent_action_effect_observation WHERE receipt_key_digest=?",
                receiptId(thirdOperation), thirdOp.entry().attempt(), receiptId(thirdEffect), thirdEff.entry().attempt(),
                receiptId(firstOperation));
        try (var connection = dataSource.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V58__FileTargetClaims().migrate(context);
        }
        assertThat(jdbc.queryForObject("SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?",
                String.class, target)).isEqualTo("QUARANTINED");
        var fourthOperation = key("target-race-fourth-operation");
        var fourthEffect = key("target-race-fourth-effect");
        var fourthOp = journal.claim(fourthOperation, "write_file", digest("fourth-operation"), false);
        var fourthEff = journal.claimEffect(fourthEffect, "write_file", digest("fourth-effect"));
        assertThatThrownBy(() -> journal.recordEffectPre(evidenceForTarget(fourthOperation,
                fourthOp.entry().attempt(), fourthEffect, fourthEff.entry().attempt(), null,
                EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, target)))
                .isInstanceOf(IllegalStateException.class).hasMessage("ACTION_JOURNAL_FILE_TARGET_BUSY");
    }

    @Test
    void twoJournalsConcurrentlyAdmitOnlyOneWriteToTheSameTarget() throws Exception {
        DbActionJournal other = newJournal(dataRoot.resolve("competing-journal"));
        other.initialize();
        String target = digest("concurrent-shared-target");
        ActionJournalKey opA = key("concurrent-target-a"), effA = key("concurrent-target-effect-a");
        ActionJournalKey opB = new ActionJournalKey("another-session", "another-execution", "edit", "another-key");
        ActionJournalKey effB = new ActionJournalKey("another-session", "another-execution", "effect", "effect-key");
        var a = journal.claim(opA, "write_file", digest("concurrent-a"), false);
        var ae = journal.claimEffect(effA, "write_file", digest("concurrent-effect-a"));
        var b = other.claim(opB, "edit_file", digest("concurrent-b"), false);
        var be = other.claimEffect(effB, "edit_file", digest("concurrent-effect-b"));
        var firstPre = evidenceForTarget(opA, a.entry().attempt(), effA, ae.entry().attempt(), null,
                EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, target);
        var secondPre = evidenceForTarget(opB, b.entry().attempt(), effB, be.entry().attempt(), null,
                EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, target);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> admitTargetWhenReleased(journal, firstPre, ready, start));
            var second = workers.submit(() -> admitTargetWhenReleased(other, secondPre, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_file_target_claim WHERE target_digest=?",
                Integer.class, target)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation", Integer.class)).isOne();
    }

    private static boolean admitTargetWhenReleased(DbActionJournal instance, ActionEffectEvidence pre,
                                                    CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("target test start timed out");
        try { instance.recordEffectPre(pre); return true; }
        catch (IllegalStateException rejected) {
            assertThat(rejected).hasMessage("ACTION_JOURNAL_FILE_TARGET_BUSY");
            return false;
        }
    }

    @Test
    void rejectedMissingTargetCommitsTheGlobalBarrierBeforeReturning() {
        ActionJournalKey operation = key("missing-target"), effect = key("missing-target-effect");
        var op = journal.claim(operation, "write_file", digest("missing-target-op"), false);
        var eff = journal.claimEffect(effect, "write_file", digest("missing-target-effect"));
        assertThatThrownBy(() -> journal.recordEffectPre(evidenceForTarget(operation, op.entry().attempt(), effect,
                eff.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, "")))
                .hasMessage("ACTION_JOURNAL_FILE_TARGET_GLOBAL_QUARANTINE");
        assertThat(jdbc.queryForObject("SELECT quarantined FROM agent_file_target_claim_guard WHERE guard_id=1",
                Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_file_target_claim WHERE target_digest=?",
                Integer.class, V58__FileTargetClaims.GLOBAL_QUARANTINE_TARGET)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation", Integer.class)).isZero();
        assertThatThrownBy(() -> journal.recordEffectPre(evidenceForTarget(operation, op.entry().attempt(), effect,
                eff.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, digest("valid-target"))))
                .hasMessage("ACTION_JOURNAL_FILE_TARGET_GLOBAL_QUARANTINE");
    }

    @Test
    void malformedLegacyTargetIdentityInstallsGlobalQuarantineSentinel() throws Exception {
        ActionJournalKey operation = key("target-malformed-legacy-operation"), effect = key("target-malformed-legacy-effect");
        var operationClaim = journal.claim(operation, "write_file", digest("malformed-op"), false);
        var effectClaim = journal.claimEffect(effect, "write_file", digest("malformed-effect"));
        journal.recordEffectPre(evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
        jdbc.execute("DROP TABLE agent_file_target_claim");
        jdbc.update("UPDATE agent_action_effect_observation SET pre_snapshot_json='not-json' WHERE receipt_key_digest=?",
                receiptId(operation));
        try (var connection = dataSource.getConnection()) {
            Context context = mock(Context.class); when(context.getConnection()).thenReturn(connection);
            new V58__FileTargetClaims().migrate(context);
        }
        assertThat(jdbc.queryForObject("SELECT claim_state FROM agent_file_target_claim WHERE target_digest=?",
                String.class, V58__FileTargetClaims.GLOBAL_QUARANTINE_TARGET)).isEqualTo("QUARANTINED");
        ActionJournalKey nextOperation = key("target-malformed-next-operation"), nextEffect = key("target-malformed-next-effect");
        var nextOp = journal.claim(nextOperation, "write_file", digest("next-op"), false);
        var nextEff = journal.claimEffect(nextEffect, "write_file", digest("next-effect"));
        assertThatThrownBy(() -> journal.recordEffectPre(evidenceForTarget(nextOperation, nextOp.entry().attempt(),
                nextEffect, nextEff.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE,
                "PREPARED", false, digest("any-target"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ACTION_JOURNAL_FILE_TARGET_GLOBAL_QUARANTINE");
    }

    @Test
    void unrecognizedObservationFailureCannotPersistCallerSuppliedText() {
        ActionJournalKey operation = key("effect-privacy-operation");
        ActionJournalKey effect = key("effect-privacy-stable");
        String operationHash = digest("operation-arguments");
        String effectHash = digest("stable-intent");
        ActionJournal.Claim operationClaim = journal.claim(operation, "write_file", operationHash, false);
        ActionJournal.Claim effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        EffectObserver.Snapshot before = new EffectObserver.Snapshot("test_observer", "owner", digest("effect-intent"),
                "observation_nonce_1234567890", digest("workspace"), digest("target"), "", false, false,
                "", 0, 0, "", "TOKEN_PRIVATE_EXAMPLE", 1);
        ActionEffectEvidence pre = new ActionEffectEvidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), digest("scope"), digest("effect-intent"),
                "observation_nonce_1234567890", "test_observer", EffectObserver.Authority.NON_AUTHORITATIVE,
                before, null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, false);
        journal.recordEffectPre(pre);
        String json = jdbc.queryForObject("SELECT pre_snapshot_json FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", String.class, receiptId(operation));
        assertThat(json).contains("UNCLASSIFIED").doesNotContain("TOKEN_PRIVATE_EXAMPLE", "observation_nonce_1234567890");
    }

    @Test
    void eventInsertFailureRollsBackTheReceiptTransition() throws Exception {
        ActionJournalKey key = key("event-rollback");
        String argumentsHash = digest("arguments");
        ActionJournal.Claim claim = journal.claim(key, "http_post", argumentsHash, false);
        jdbc.execute("ALTER TABLE agent_action_receipt_event ADD CONSTRAINT ck_test_terminal_event"
                + " CHECK (event_source <> 'TERMINAL_APPEND')");

        assertThatThrownBy(() -> journal.append(entry(key, "http_post", argumentsHash,
                ActionExecutionStatus.SUCCEEDED, claim.entry().attempt(), "", "", digest("result"))))
                .isInstanceOf(RuntimeException.class);
        assertThat(journal.latest(key).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(journal.history(receiptId(key), 20, 0)).hasSize(1);
    }

    @Test
    void claimEventFailureDoesNotReturnAnExecutionPermitOrPersistTheSnapshot() {
        ActionJournalKey key = key("claim-event-rollback");
        jdbc.execute("ALTER TABLE agent_action_receipt_event ADD CONSTRAINT ck_test_claim_event"
                + " CHECK (event_source <> 'CLAIM')");

        assertThatThrownBy(() -> journal.claim(key, "http_post", digest("arguments"), false))
                .isInstanceOf(RuntimeException.class);
        assertThat(journal.latest(key)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt_event"
                + " WHERE receipt_key_digest=?", Integer.class, receiptId(key))).isZero();
    }

    @Test
    void humanReconciliationIsRecordedWithoutPersistingTheOperatorNoteInHistory() {
        ActionJournalKey key = key("human-reconcile");
        String argumentsHash = digest("arguments");
        ActionJournal.Claim claim = journal.claimEffect(key, "http_post", argumentsHash);
        String note = "private-operator-note-" + UUID.randomUUID();

        assertThatThrownBy(() -> journal.reconcile(receiptId(key), ActionExecutionStatus.CANCELLED, note))
                .hasMessage("ACTION_JOURNAL_WORKER_TERMINATION_PROOF_REQUIRED");
        journal.append(entry(key, "http_post", argumentsHash, ActionExecutionStatus.UNKNOWN,
                claim.entry().attempt(), "OUTCOME_UNKNOWN", "", ""));
        assertThatThrownBy(() -> journal.reconcile(receiptId(key), ActionExecutionStatus.CANCELLED, note))
                .hasMessage("ACTION_JOURNAL_WORKER_TERMINATION_PROOF_REQUIRED");
        List<ActionJournalEvent> history = journal.history(receiptId(key), 20, 0);
        assertThat(history).hasSize(2);
        assertThat(history.get(1).toStatus()).isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt_event"
                + " WHERE receipt_key_digest=? AND error_code LIKE ?", Integer.class,
                receiptId(key), "%" + note + "%")).isZero();
    }

    @Test
    void malformedSensitiveFieldsAreNeverCopiedToSnapshotOrEventHistory() {
        ActionJournalKey key = key("sensitive-fields");
        String argumentsHash = digest("raw-argument-secret");
        String secret = "raw-private-result-message-" + UUID.randomUUID();
        ActionJournal.Claim claim = journal.claim(key, "http_post", argumentsHash, false);
        journal.append(entry(key, "http_post", argumentsHash, ActionExecutionStatus.SUCCEEDED,
                claim.entry().attempt(), secret, secret, secret));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt_event"
                + " WHERE error_code LIKE ? OR result_digest LIKE ?", Integer.class,
                "%" + secret + "%", "%" + secret + "%")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt"
                + " WHERE diagnostic_message LIKE ? OR arguments_hash=? OR result_digest=? OR error_code=?",
                Integer.class, "%" + secret + "%", secret, secret, secret)).isZero();
        ActionJournalEvent terminal = journal.history(receiptId(key), 20, 0).get(1);
        assertThat(terminal.errorCode()).isEqualTo("UNCLASSIFIED");
        assertThat(terminal.resultDigest()).isEmpty();
    }

    @Test
    void retentionPurgesOnlyEventsForReceiptsWhoseTerminalSnapshotIsEligible() {
        long now = System.currentTimeMillis();
        long cutoff = now - 1_000;

        ActionJournalKey expired = key("expired-terminal");
        String expiredHash = digest("expired arguments");
        ActionJournal.Claim expiredClaim = journal.claim(expired, "http_post", expiredHash, false);
        journal.append(entryAt(expired, "http_post", expiredHash, ActionExecutionStatus.SUCCEEDED,
                expiredClaim.entry().attempt(), now - 2_000, "", "", digest("expired result")));

        ActionJournalKey recent = key("recent-terminal");
        String recentHash = digest("recent arguments");
        ActionJournal.Claim recentClaim = journal.claim(recent, "http_post", recentHash, false);
        journal.append(entryAt(recent, "http_post", recentHash, ActionExecutionStatus.SUCCEEDED,
                recentClaim.entry().attempt(), now, "", "", digest("recent result")));

        ActionJournalKey unresolved = key("old-unknown");
        String unresolvedHash = digest("unknown arguments");
        ActionJournal.Claim unresolvedClaim = journal.claim(unresolved, "http_post", unresolvedHash, false);
        journal.append(entryAt(unresolved, "http_post", unresolvedHash, ActionExecutionStatus.UNKNOWN,
                unresolvedClaim.entry().attempt(), now - 10_000, "OUTCOME_UNKNOWN", "", ""));

        assertThat(journal.purgeTerminalReceiptsBefore(cutoff)).isEqualTo(1);
        assertThat(journal.latest(expired)).isEmpty();
        assertThat(journal.history(receiptId(expired), 20, 0)).isEmpty();
        assertThat(journal.latest(recent)).isPresent();
        assertThat(journal.history(receiptId(recent), 20, 0)).hasSize(2);
        assertThat(journal.latest(unresolved)).isPresent();
        assertThat(journal.history(receiptId(unresolved), 20, 0)).hasSize(2);
    }

    @Test
    void retentionPreservesBothSidesAndEvidenceUntilEveryLinkedReceiptIsOldAndTerminal() {
        long now = System.currentTimeMillis();
        long cutoff = now - 1_000;
        for (ActionExecutionStatus blocked : List.of(ActionExecutionStatus.RUNNING, ActionExecutionStatus.UNKNOWN,
                ActionExecutionStatus.SUCCEEDED)) {
            String suffix = blocked.name().toLowerCase(java.util.Locale.ROOT);
            ActionJournalKey operation = key("retention-operation-" + suffix);
            ActionJournalKey effect = key("retention-effect-" + suffix);
            String operationHash = digest("retention-operation-" + suffix);
            String effectHash = digest("retention-effect-" + suffix);
            ActionJournal.Claim operationClaim = journal.claim(operation, "write_file", operationHash, false);
            ActionJournal.Claim effectClaim = journal.claimEffect(effect, "write_file", effectHash);
            journal.recordEffectPre(evidence(operation, operationClaim.entry().attempt(), effect,
                    effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
            if (blocked == ActionExecutionStatus.SUCCEEDED) {
                journal.appendWithEffectEvidence(
                        entryAt(operation, "write_file", operationHash, ActionExecutionStatus.SUCCEEDED,
                                operationClaim.entry().attempt(), now - 10_000, "", "", digest("result")),
                        entryAt(effect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                                effectClaim.entry().attempt(), now, "", "", digest("result")),
                        evidence(operation, operationClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                                snapshot("private-owner-fixture", "inode", 2), EffectObserver.Outcome.APPLIED,
                                "EXPECTED_POSTCONDITION_OBSERVED", true));
            } else {
                // Simulate a corrupted/legacy independent terminal update. The
                // public append API now refuses this exact transition.
                jdbc.update("UPDATE agent_action_receipt SET execution_status='SUCCEEDED',timestamp_ms=? WHERE key_digest=?",
                        now - 10_000, receiptId(operation));
                if (blocked == ActionExecutionStatus.UNKNOWN) jdbc.update("UPDATE agent_action_receipt"
                                + " SET execution_status='UNKNOWN',timestamp_ms=? WHERE key_digest=?",
                        now - 10_000, receiptId(effect));
            }
            jdbc.update("UPDATE agent_action_effect_observation SET created_ms=?,updated_ms=? WHERE receipt_key_digest=?",
                    now - 10_000, now - 10_000, receiptId(operation));
        }

        assertThat(journal.purgeTerminalReceiptsBefore(cutoff)).isZero();
        for (String suffix : List.of("running", "unknown", "succeeded")) {
            ActionJournalKey operation = key("retention-operation-" + suffix);
            ActionJournalKey effect = key("retention-effect-" + suffix);
            assertThat(journal.latest(operation)).isPresent();
            assertThat(journal.latest(effect)).isPresent();
            assertThat(journal.history(receiptId(operation), 20, 0)).isNotEmpty();
            assertThat(journal.history(receiptId(effect), 20, 0)).isNotEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation"
                    + " WHERE receipt_key_digest=? AND effect_key_digest=?", Integer.class,
                    receiptId(operation), receiptId(effect))).isEqualTo(1);
        }
    }

    @Test
    void retentionPurgesOnlyActuallyClosedExpiredPairAtomicallyIncludingEvidence() {
        long now = System.currentTimeMillis();
        long cutoff = now - 1_000;
        ActionJournalKey first = key("retention-closed-first"), sharedEffect = key("retention-closed-effect");
        String firstHash = digest("first"), effectHash = digest("shared");
        var firstClaim = journal.claim(first, "write_file", firstHash, false);
        var effectClaim = journal.claimEffect(sharedEffect, "write_file", effectHash);
        journal.recordEffectPre(evidence(first, firstClaim.entry().attempt(), sharedEffect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
        journal.appendWithEffectEvidence(entryAt(first, "write_file", firstHash, ActionExecutionStatus.SUCCEEDED,
                        firstClaim.entry().attempt(), now - 10_000, "", "", ""),
                entryAt(sharedEffect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                        effectClaim.entry().attempt(), now - 10_000, "", "", ""),
                evidence(first, firstClaim.entry().attempt(), sharedEffect, effectClaim.entry().attempt(),
                        snapshot("private-owner-fixture", "inode", 2), EffectObserver.Outcome.APPLIED,
                        "EXPECTED_POSTCONDITION_OBSERVED", true));
        jdbc.update("UPDATE agent_action_effect_observation SET created_ms=?,updated_ms=? WHERE effect_key_digest=?",
                now - 10_000, now - 10_000, receiptId(sharedEffect));

        assertThat(journal.purgeTerminalReceiptsBefore(cutoff)).isEqualTo(2);
        for (ActionJournalKey key : List.of(first, sharedEffect)) {
            assertThat(journal.latest(key)).isEmpty();
            assertThat(journal.history(receiptId(key), 20, 0)).isEmpty();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation"
                + " WHERE effect_key_digest=?", Integer.class, receiptId(sharedEffect))).isZero();
    }

    @Test
    void retentionKeepsMissingPeerAndRecentEvidenceAndContinuesToAnUnrelatedReceipt() {
        long now = System.currentTimeMillis(), cutoff = now - 1_000;
        ActionJournalKey operation = key("retention-orphan-operation");
        ActionJournalKey effect = key("retention-orphan-effect");
        ActionJournalKey independent = key("retention-independent");
        String operationHash = digest("orphan-operation"), effectHash = digest("orphan-effect");
        var operationClaim = journal.claim(operation, "write_file", operationHash, false);
        var effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        journal.recordEffectPre(evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
        journal.appendWithEffectEvidence(entryAt(operation, "write_file", operationHash, ActionExecutionStatus.SUCCEEDED,
                        operationClaim.entry().attempt(), now - 10_000, "", "", ""),
                entryAt(effect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                        effectClaim.entry().attempt(), now - 10_000, "", "", ""),
                evidence(operation, operationClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                        snapshot("private-owner-fixture", "inode", 2), EffectObserver.Outcome.APPLIED,
                        "EXPECTED_POSTCONDITION_OBSERVED", true));
        var independentClaim = journal.claim(independent, "http_post", digest("independent"), false);
        journal.append(entryAt(independent, "http_post", digest("independent"), ActionExecutionStatus.SUCCEEDED,
                independentClaim.entry().attempt(), now - 10_000, "", "", ""));

        // Recent evidence independently keeps the otherwise expired pair.
        assertThat(journal.purgeTerminalReceiptsBefore(cutoff)).isEqualTo(1);
        assertThat(journal.latest(independent)).isEmpty();
        assertThat(journal.latest(operation)).isPresent();
        assertThat(journal.latest(effect)).isPresent();

        // Simulate corruption from an older version: a dangling observation must
        // not be mistaken for an unlinked ordinary receipt.
        jdbc.update("UPDATE agent_action_effect_observation SET created_ms=?,updated_ms=? WHERE receipt_key_digest=?",
                now - 10_000, now - 10_000, receiptId(operation));
        jdbc.update("DELETE FROM agent_action_receipt WHERE key_digest=?", receiptId(effect));
        assertThat(journal.purgeTerminalReceiptsBefore(cutoff)).isZero();
        assertThat(journal.latest(operation)).isPresent();
        assertThat(journal.history(receiptId(operation), 20, 0)).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", Integer.class, receiptId(operation))).isEqualTo(1);
    }

    @Test
    void retentionRollsBackEvidenceAndEventsIfAReceiptCannotBeDeleted() {
        long now = System.currentTimeMillis(), cutoff = now - 1_000;
        ActionJournalKey operation = key("retention-rollback-operation");
        ActionJournalKey effect = key("retention-rollback-effect");
        String operationHash = digest("rollback-operation"), effectHash = digest("rollback-effect");
        var operationClaim = journal.claim(operation, "write_file", operationHash, false);
        var effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        journal.recordEffectPre(evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
        journal.appendWithEffectEvidence(entryAt(operation, "write_file", operationHash, ActionExecutionStatus.SUCCEEDED,
                        operationClaim.entry().attempt(), now - 10_000, "", "", ""),
                entryAt(effect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                        effectClaim.entry().attempt(), now - 10_000, "", "", ""),
                evidence(operation, operationClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                        snapshot("private-owner-fixture", "inode", 2), EffectObserver.Outcome.APPLIED,
                        "EXPECTED_POSTCONDITION_OBSERVED", true));
        jdbc.update("UPDATE agent_action_effect_observation SET created_ms=?,updated_ms=? WHERE receipt_key_digest=?",
                now - 10_000, now - 10_000, receiptId(operation));
        jdbc.execute("CREATE TABLE retention_test_block (receipt_digest VARCHAR(64) PRIMARY KEY,"
                + " CONSTRAINT retention_test_fk FOREIGN KEY (receipt_digest) REFERENCES agent_action_receipt(key_digest))");
        jdbc.update("INSERT INTO retention_test_block (receipt_digest) VALUES (?)", receiptId(effect));

        assertThatThrownBy(() -> journal.purgeTerminalReceiptsBefore(cutoff)).isInstanceOf(RuntimeException.class);
        assertThat(journal.latest(operation)).isPresent();
        assertThat(journal.latest(effect)).isPresent();
        assertThat(journal.history(receiptId(operation), 20, 0)).hasSize(2);
        assertThat(journal.history(receiptId(effect), 20, 0)).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", Integer.class, receiptId(operation))).isEqualTo(1);
    }

    @Test
    void ordinaryAppendCannotCloseEitherReceiptWithPreparedEvidence() {
        ActionJournalKey operation = key("append-unclosed-operation"), effect = key("append-unclosed-effect");
        String opHash = digest("append-op"), effectHash = digest("append-effect");
        var opClaim = journal.claim(operation, "write_file", opHash, false);
        var effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        journal.recordEffectPre(evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));

        assertThatThrownBy(() -> journal.append(entry(operation, "write_file", opHash,
                ActionExecutionStatus.SUCCEEDED, opClaim.entry().attempt(), "", "", "")))
                .hasMessage("ACTION_JOURNAL_UNCLOSED_EFFECT_REQUIRES_PAIRED_CLOSURE");
        assertThatThrownBy(() -> journal.append(entry(effect, "write_file", effectHash,
                ActionExecutionStatus.UNKNOWN, effectClaim.entry().attempt(), "OUTCOME_UNKNOWN", "", "")))
                .hasMessage("ACTION_JOURNAL_UNCLOSED_EFFECT_REQUIRES_PAIRED_CLOSURE");
        assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(journal.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(journal.history(receiptId(operation), 20, 0)).hasSize(1);
        assertThat(journal.history(receiptId(effect), 20, 0)).hasSize(1);
        ActionJournalKey secondOperation = key("append-unclosed-second-operation");
        var secondClaim = journal.claim(secondOperation, "write_file", digest("second-operation"), false);
        assertThatThrownBy(() -> journal.recordEffectPre(evidence(secondOperation, secondClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false)))
                .hasMessage("ACTION_JOURNAL_UNCLOSED_EFFECT_REQUIRES_PAIRED_CLOSURE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation", Integer.class)).isEqualTo(1);
    }

    @Test
    void nonAuthoritativeCompatibleSuccessRetainsBothReceiptsAndEvidence() {
        long now = System.currentTimeMillis(), cutoff = now - 1_000;
        ActionJournalKey operation = key("retention-compatible-operation"), effect = key("retention-compatible-effect");
        String opHash = digest("compatible-op"), effectHash = digest("compatible-effect");
        var opClaim = journal.claim(operation, "write_file", opHash, false);
        var effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        String intent = digest("effect-intent"), nonce = "observation_nonce_1234567890", observer = "test_observer";
        EffectObserver.Snapshot before = snapshot("private-owner-fixture", "inode", 1, intent, nonce, observer);
        EffectObserver.Snapshot after = new EffectObserver.Snapshot(observer, "private-owner-fixture", intent, nonce,
                digest("workspace"), digest("target"), "", false, false, "", 0, 0, "",
                "NATIVE_FILE_OBSERVER_UNAVAILABLE", 2);
        var pre = new ActionEffectEvidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                digest("scope"), intent, nonce, observer, EffectObserver.Authority.AUTHORITATIVE, before, null,
                EffectObserver.Outcome.INDETERMINATE, "PREPARED", false, false);
        journal.recordEffectPre(pre);
        var post = new ActionEffectEvidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                digest("scope"), intent, nonce, observer, EffectObserver.Authority.NON_AUTHORITATIVE, before, after,
                EffectObserver.Outcome.INDETERMINATE, "NATIVE_FILE_OBSERVER_UNAVAILABLE", false, true);
        journal.appendWithEffectEvidence(entryAt(operation, "write_file", opHash, ActionExecutionStatus.SUCCEEDED,
                        opClaim.entry().attempt(), now - 10_000, "", "", ""),
                entryAt(effect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                        effectClaim.entry().attempt(), now - 10_000, "", "", ""), post);
        jdbc.update("UPDATE agent_action_effect_observation SET created_ms=?,updated_ms=? WHERE receipt_key_digest=?",
                now - 10_000, now - 10_000, receiptId(operation));

        assertThat(journal.purgeTerminalReceiptsBefore(cutoff)).isZero();
        assertThat(journal.latest(operation)).isPresent();
        assertThat(journal.latest(effect)).isPresent();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation"
                + " WHERE receipt_key_digest=?", Integer.class, receiptId(operation))).isEqualTo(1);
    }

    @Test
    void appliedObservationCannotManufactureRetryAuthority() {
        ActionJournalKey operation = key("applied-no-retry-operation"), effect = key("applied-no-retry-effect");
        String opHash = digest("retry-op"), effectHash = digest("retry-effect");
        var opClaim = journal.claim(operation, "write_file", opHash, false);
        var effectClaim = journal.claimEffect(effect, "write_file", effectHash);
        journal.recordEffectPre(evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
        var post = evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                snapshot("private-owner-fixture", "inode", 2), EffectObserver.Outcome.APPLIED,
                "EXPECTED_POSTCONDITION_OBSERVED", true);
        assertThatThrownBy(() -> journal.appendWithEffectEvidence(
                entry(operation, "write_file", opHash, ActionExecutionStatus.SUCCEEDED,
                        opClaim.entry().attempt(), "", "", ""),
                entry(effect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                        effectClaim.entry().attempt(), ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, "", ""), post))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ACTION_JOURNAL_APPLIED_EFFECT_CANNOT_GRANT_RETRY");
        assertThat(journal.latest(operation).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
        assertThat(journal.latest(effect).orElseThrow().status()).isEqualTo(ActionExecutionStatus.RUNNING);
    }

    @Test
    void preparedOrCorruptObservationCannotBePrunedEvenIfBothSnapshotsSaySuccess() {
        long now = System.currentTimeMillis(), cutoff = now - 1_000;
        List<String> corruptions = List.of("post_snapshot_json=NULL", "dispatched_flag=FALSE", "outcome='INDETERMINATE'",
                "authority='NON_AUTHORITATIVE'", "reason_code='POSTCONDITION_NOT_MET'", "pre_snapshot_digest='"
                        + "a".repeat(64) + "'", "post_snapshot_json='{}'",
                "outcome='INDETERMINATE',reason_code='PREPARED',dispatched_flag=FALSE,post_snapshot_json=NULL");
        for (String corruption : corruptions) {
            String suffix = Integer.toString(corruption.hashCode());
            ActionJournalKey operation = key("retention-corrupt-operation-" + suffix);
            ActionJournalKey effect = key("retention-corrupt-effect-" + suffix);
            String opHash = digest("corrupt-op-" + suffix), effectHash = digest("corrupt-effect-" + suffix);
            var opClaim = journal.claim(operation, "write_file", opHash, false);
            var effectClaim = journal.claimEffect(effect, "write_file", effectHash);
            journal.recordEffectPre(evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                    null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false));
            journal.appendWithEffectEvidence(entryAt(operation, "write_file", opHash, ActionExecutionStatus.SUCCEEDED,
                            opClaim.entry().attempt(), now - 10_000, "", "", ""),
                    entryAt(effect, "write_file", effectHash, ActionExecutionStatus.SUCCEEDED,
                            effectClaim.entry().attempt(), now - 10_000, "", "", ""),
                    evidence(operation, opClaim.entry().attempt(), effect, effectClaim.entry().attempt(),
                            snapshot("private-owner-fixture", "inode", 2), EffectObserver.Outcome.APPLIED,
                            "EXPECTED_POSTCONDITION_OBSERVED", true));
            jdbc.update("UPDATE agent_action_effect_observation SET created_ms=?,updated_ms=?," + corruption
                            + " WHERE receipt_key_digest=?", now - 10_000, now - 10_000, receiptId(operation));
        }
        assertThat(journal.purgeTerminalReceiptsBefore(cutoff)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation", Integer.class))
                .isEqualTo(corruptions.size());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt", Integer.class))
                .isEqualTo(corruptions.size() * 2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt_event", Integer.class))
                .isEqualTo(corruptions.size() * 4);
    }

    @Test
    void boundedRetentionContinuesPastItsCandidateLimitAcrossCalls() {
        long cutoff = System.currentTimeMillis() - 1_000;
        for (int index = 0; index < 101; index++) {
            String identity = digest("retention-page-" + index);
            jdbc.update("INSERT INTO agent_action_receipt (key_digest,tool_name,arguments_hash,execution_status,"
                            + "attempt,timestamp_ms,error_code,diagnostic_message,result_digest,session_id_hash)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?)", identity, "http_post", digest("argument"),
                    "SUCCEEDED", 1, cutoff - 1, "", "", "", digest("session"));
        }
        int total = 0;
        for (int pass = 0; pass < 20 && total < 101; pass++) {
            int removed = journal.purgeTerminalReceiptsBefore(cutoff);
            assertThat(removed).isBetween(0, 100);
            total += removed;
        }
        assertThat(total).isEqualTo(101);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt", Integer.class)).isZero();
    }

    @Test
    void preEvidenceWaitsForReceiptLockAndRejectsAConcurrentTerminalTransition() throws Exception {
        ActionJournalKey operation = key("retention-race-operation");
        ActionJournalKey effect = key("retention-race-effect");
        var operationClaim = journal.claim(operation, "write_file", digest("race-operation"), false);
        var effectClaim = journal.claimEffect(effect, "write_file", digest("race-effect"));
        ActionEffectEvidence pre = evidence(operation, operationClaim.entry().attempt(), effect,
                effectClaim.entry().attempt(), null, EffectObserver.Outcome.INDETERMINATE, "PREPARED", false);
        CountDownLatch started = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("UPDATE agent_action_receipt SET execution_status='SUCCEEDED'"
                    + " WHERE key_digest=? AND execution_status='RUNNING'")) {
                statement.setString(1, receiptId(effect));
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            var future = executor.submit(() -> { started.countDown(); journal.recordEffectPre(pre); });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> future.get(250, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            connection.commit();
            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("ACTION_JOURNAL_STALE_OUTCOME");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_effect_observation"
                    + " WHERE receipt_key_digest=?", Integer.class, receiptId(operation))).isZero();
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void importsLegacySnapshotWithExplicitBaselineHistory() throws Exception {
        Path legacyRoot = dataRoot.resolve("legacy-import");
        Files.createDirectories(legacyRoot.resolve("executor"));
        ActionJournalKey key = key("legacy-import");
        String argumentsHash = digest("legacy arguments");
        ActionJournalEntry legacy = entry(key, "exec_command", argumentsHash,
                ActionExecutionStatus.RUNNING, 3, "", "private legacy message", "");
        Files.writeString(legacyRoot.resolve("executor/action-journal.jsonl"),
                new ObjectMapper().writeValueAsString(legacy) + System.lineSeparator());

        DbActionJournal importer = newJournal(legacyRoot);
        importer.initialize();
        ActionJournalEvent event = importer.history(receiptId(key), 10, 0).get(0);
        assertThat(event.fromStatus()).isNull();
        assertThat(event.toStatus()).isEqualTo(ActionExecutionStatus.UNKNOWN);
        assertThat(event.source()).isEqualTo(ActionJournalEvent.Source.LEGACY_IMPORT);
        assertThat(event.errorCode()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt_event"
                + " WHERE result_digest LIKE '%private legacy message%'", Integer.class)).isZero();
    }

    @Test
    void migrationBackfillsOnlyOneBaselineForPreexistingReceipts() throws Exception {
        DataSource legacySource = database("action-history-backfill-" + UUID.randomUUID());
        try (var connection = legacySource.getConnection()) {
            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V28__DurableActionClaims().migrate(context);
            new V31__ActionReceiptSessionScopeHash().migrate(context);
            try (var statement = connection.prepareStatement("INSERT INTO agent_action_receipt"
                    + " (key_digest,tool_name,arguments_hash,execution_status,attempt,timestamp_ms,error_code,"
                    + "diagnostic_message,result_digest,session_id_hash) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                statement.setString(1, "a".repeat(64));
                statement.setString(2, "http_post");
                statement.setString(3, "b".repeat(64));
                statement.setString(4, ActionExecutionStatus.UNKNOWN.name());
                statement.setInt(5, 2);
                statement.setLong(6, System.currentTimeMillis());
                statement.setString(7, "OUTCOME_UNKNOWN");
                statement.setString(8, "private old diagnostic");
                statement.setString(9, "c".repeat(64));
                statement.setString(10, "d".repeat(64));
                statement.executeUpdate();
            }
            new V51__ActionReceiptEventHistory().migrate(context);
            new V52__ActionEffectObservationEvidence().migrate(context);
            new V58__FileTargetClaims().migrate(context);
            new V51__ActionReceiptEventHistory().migrate(context);
        }
        JdbcTemplate legacyJdbc = new JdbcTemplate(legacySource);
        assertThat(legacyJdbc.queryForObject("SELECT COUNT(*) FROM agent_action_receipt_event",
                Integer.class)).isEqualTo(1);
        assertThat(legacyJdbc.queryForObject("SELECT error_code FROM agent_action_receipt_event",
                String.class)).isEmpty();
        assertThat(legacyJdbc.queryForObject("SELECT result_digest FROM agent_action_receipt_event",
                String.class)).isEmpty();
    }

    private static ActionJournal.Claim claimWhenReleased(DbActionJournal journal, ActionJournalKey key,
                                                           String argumentsHash, CountDownLatch ready,
                                                           CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("claim start timed out");
        return journal.claim(key, "http_post", argumentsHash, false);
    }

    private DbActionJournal newJournal(Path root) {
        return new DbActionJournal(dataSource, new DataSourceTransactionManager(dataSource),
                new AgentDataPaths(root.toString()));
    }

    private static void migrateThroughV51(DataSource source) throws Exception {
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V28__DurableActionClaims().migrate(context);
            new V31__ActionReceiptSessionScopeHash().migrate(context);
            new V51__ActionReceiptEventHistory().migrate(context);
            new V52__ActionEffectObservationEvidence().migrate(context);
            new V58__FileTargetClaims().migrate(context);
        }
    }

    private static DataSource database(String name) {
        return new DriverManagerDataSource("jdbc:h2:mem:" + name + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static ActionJournalKey key(String suffix) {
        return new ActionJournalKey("action-history-session", "execution", "node-" + suffix, "effect-" + suffix);
    }

    private static ActionJournalEntry entry(ActionJournalKey key, String tool, String argumentsHash,
                                            ActionExecutionStatus status, int attempt, String errorCode,
                                            String message, String resultDigest) {
        return new ActionJournalEntry(key, tool, argumentsHash, status, attempt,
                System.currentTimeMillis(), errorCode, message, resultDigest);
    }

    private static ActionEffectEvidence evidence(ActionJournalKey operation, int operationAttempt,
                                                  ActionJournalKey effect, int effectAttempt,
                                                  EffectObserver.Snapshot after, EffectObserver.Outcome outcome,
                                                  String reason, boolean dispatched) {
        return evidenceForTarget(operation, operationAttempt, effect, effectAttempt, after, outcome, reason,
                dispatched, targetIdentity(operation));
    }

    private static ActionEffectEvidence evidenceForTarget(ActionJournalKey operation, int operationAttempt,
                                                           ActionJournalKey effect, int effectAttempt,
                                                           EffectObserver.Snapshot after,
                                                           EffectObserver.Outcome outcome, String reason,
                                                           boolean dispatched, String target) {
        String intent = digest("effect-intent");
        String nonce = "observation_nonce_1234567890";
        String observer = "test_observer";
        String workspace = digest("workspace-" + receiptId(operation));
        String path = digest("path-" + target);
        EffectObserver.Snapshot before = new EffectObserver.Snapshot(observer, "private-owner-fixture", intent,
                nonce, workspace, target, path, true, true, digest("inode-before"), 17, 1,
                digest("content-before"), "", 1);
        EffectObserver.Snapshot pairedAfter = after == null ? null : new EffectObserver.Snapshot(observer,
                after.ownerId(), intent, nonce, workspace, target, path, after.authoritative(), after.exists(),
                after.fileIdentity(), after.sizeBytes(), after.modifiedAtMillis(), after.contentSha256(),
                after.failureCode(), after.capturedAtMonotonicNanos());
        return new ActionEffectEvidence(operation, operationAttempt, effect, effectAttempt,
                digest("scope"), intent, nonce, observer, EffectObserver.Authority.AUTHORITATIVE,
                before, pairedAfter, outcome, reason,
                true, dispatched);
    }

    private static String targetIdentity(ActionJournalKey operation) {
        return digest("target-" + receiptId(operation));
    }

    private static EffectObserver.Snapshot snapshot(String owner, String fileIdentity, long capturedAt) {
        return snapshot(owner, fileIdentity, capturedAt, digest("effect-intent"),
                "observation_nonce_1234567890", "test_observer");
    }

    private static EffectObserver.Snapshot snapshot(String owner, String fileIdentity, long capturedAt,
                                                      String intent, String nonce, String observer) {
        return new EffectObserver.Snapshot(observer, owner, intent, nonce, digest("workspace"),
                digest("target"), digest("path"), true, true, fileIdentity, 17, capturedAt,
                digest("content-" + capturedAt), "", capturedAt);
    }

    private static ActionJournalEntry entryAt(ActionJournalKey key, String tool, String argumentsHash,
                                              ActionExecutionStatus status, int attempt, long timestamp,
                                              String errorCode, String message, String resultDigest) {
        return new ActionJournalEntry(key, tool, argumentsHash, status, attempt,
                timestamp, errorCode, message, resultDigest);
    }

    private static String receiptId(ActionJournalKey key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : List.of(key.sessionId(), key.planVersion(), key.nodeId(), key.idempotencyKey())) {
                byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
