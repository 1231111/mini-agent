package com.miniagent.config.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.miniagent.agent.execution.ActionExecutionStatus;
import com.miniagent.agent.execution.ActionJournal;
import com.miniagent.agent.execution.ActionJournalEntry;
import com.miniagent.agent.execution.ActionJournalEvent;
import com.miniagent.agent.execution.ActionJournalKey;
import com.miniagent.agent.execution.ActionEffectEvidence;
import com.miniagent.agent.execution.SandboxOperationCorrelation;
import com.miniagent.agent.execution.SandboxOperationResolution;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.migration.V58__FileTargetClaims;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The database is the sole execution authority, including on the desktop.
 * Every permit and outcome commits independently of any enclosing application
 * transaction. No Redis/local-file fallback and no takeover of RUNNING receipts:
 * another replica, or an uncooperative handler, may still be executing them.
 */
@Component
@DependsOnDatabaseInitialization
@DependsOn("postJpaSchemaMigrationBarrier")
public final class DbActionJournal implements ActionJournal {
    private static final Logger log = LoggerFactory.getLogger(DbActionJournal.class);
    private static final String LEGACY_REVIEW_REQUIRED = "ACTION_JOURNAL_LEGACY_REVIEW_REQUIRED";
    private static final String FILE_TARGET_BUSY = "ACTION_JOURNAL_FILE_TARGET_BUSY";
    private static final String FILE_TARGET_GLOBAL_QUARANTINE = "ACTION_JOURNAL_FILE_TARGET_GLOBAL_QUARANTINE";
    private static final int TERMINAL_RETENTION_BATCH_SIZE = 500;
    private static final int TERMINAL_RETENTION_MAX_CANDIDATES = 100;
    private static final int TERMINAL_RETENTION_MAX_QUERIES = 1_000;
    private static final long TERMINAL_RETENTION_MAX_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final java.util.Set<String> OBSERVATION_CODES = java.util.Set.of(
            "", "PREPARED", "EXPECTED_POSTCONDITION_OBSERVED", "FINAL_STATE_UNCHANGED",
            "OBSERVATION_BINDING_MISMATCH", "OBSERVATION_IO_FAILURE", "OBSERVATION_NOT_AUTHORITATIVE",
            "OBSERVATION_TIME_NOT_MONOTONIC", "OWNER_SCOPE_MISMATCH", "PATH_IDENTITY_CHANGED",
            "POST_OBSERVATION_MISSING", "POSTCONDITION_NOT_MET", "PRE_OBSERVATION_MISSING",
            "PRECONDITION_ALREADY_SATISFIED", "DESCRIPTOR_CLOSE_FAILED", "DESCRIPTOR_OPEN_FAILED",
            "DESCRIPTOR_READ_FAILED", "DESCRIPTOR_READ_SIZE_INVALID", "DESCRIPTOR_REWIND_FAILED",
            "DESCRIPTOR_STAT_FAILED", "DESCRIPTOR_STAT_FIELDS_INVALID", "DESCRIPTOR_STAT_FIELDS_UNAVAILABLE",
            "NATIVE_FILE_OBSERVER_UNAVAILABLE", "NATIVE_STATX_UNAVAILABLE", "UNSAFE_DESCRIPTOR_PATH",
            "DIRECTORY_CHANGED_DURING_OBSERVATION", "DIRECTORY_PATH_REBOUND", "OBSERVATION_DIRECTORY_DEPTH_EXCEEDED",
            "PATH_COMPONENT_NOT_DIRECTORY", "TARGET_CHANGED_DURING_OBSERVATION", "TARGET_EXCEEDS_OBSERVATION_LIMIT",
            "TARGET_NOT_REGULAR_FILE", "TARGET_PATH_REBOUND", "WORKSPACE_ROOT_CHANGED", "WORKSPACE_ROOT_NOT_CANONICAL");
    private static final String EFFECT_EVIDENCE_COLUMNS = "receipt_key_digest,operation_attempt,effect_key_digest,effect_attempt,"
            + "scope_digest,intent_digest,observation_nonce,observer_id,authority,outcome,reason_code,required_flag,"
            + "dispatched_flag,pre_snapshot_json,post_snapshot_json,created_ms,updated_ms";
    private static final String COLUMNS = "key_digest,tool_name,arguments_hash,execution_status,attempt,"
            + "timestamp_ms,error_code,diagnostic_message,result_digest,session_id_hash";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate committed;
    private final Path legacyFile;
    private volatile boolean legacyReviewRequired;
    // Rotation is per process; restart begins a new pass. It is not a distributed lease.
    private String retentionCursor = "";
    @Value("${agent.action-journal.terminal-retention-days:3650}")
    private int terminalRetentionDays = 3650;

    public DbActionJournal(DataSource dataSource, PlatformTransactionManager transactions, AgentDataPaths paths) {
        jdbc = new JdbcTemplate(dataSource);
        committed = new TransactionTemplate(transactions);
        committed.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        committed.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        legacyFile = paths.root().resolve("executor/action-journal.jsonl");
    }

    /** Import old local receipts once by key, without modifying live shared receipts. */
    @PostConstruct
    public synchronized void initialize() {
        // A damaged source must never silently become an empty history, even if
        // the file is removed or changed after this process first detects it.
        if (legacyReviewRequired) return;
        Map<ActionJournalKey, ActionJournalEntry> latest = new LinkedHashMap<>();
        try {
            // exists() also returns false when access cannot be determined.
            // Only a confirmed missing source permits an empty legacy history.
            try {
                if (!Files.readAttributes(legacyFile, BasicFileAttributes.class).isRegularFile()) {
                    blockLegacyReview();
                    return;
                }
            } catch (NoSuchFileException absent) { return; }
            try (var lines = Files.lines(legacyFile, StandardCharsets.UTF_8)) {
                var iterator = lines.iterator();
                while (iterator.hasNext()) {
                    String line = iterator.next();
                    if (line.isBlank()) continue;
                    ActionJournalEntry entry = JSON.readerFor(ActionJournalEntry.class)
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(line);
                    latest.put(entry.key(), entry);
                }
            }
        } catch (Exception failure) {
            // Keep the UI available for diagnosis. Do not expose the parse/read
            // exception: its message/cause can contain raw legacy contents.
            blockLegacyReview();
            return;
        }
        try {
            // Validate the complete source first, then import as one batch. An
            // import failure must not leave only a prefix of old receipts.
            committed.executeWithoutResult(tx -> {
                for (ActionJournalEntry old : latest.values()) {
                    ActionJournalEntry receipt = old.status() == ActionExecutionStatus.RUNNING
                            ? new ActionJournalEntry(old.key(), old.toolName(), old.argumentsHash(),
                            ActionExecutionStatus.UNKNOWN, old.attempt(), old.timestampEpochMillis(),
                            "OUTCOME_UNKNOWN", "旧进程退出前未确认工具结果；需人工核验", "") : old;
                    boolean imported;
                    try {
                        insert(receipt);
                        imported = true;
                    } catch (DuplicateKeyException alreadyImportedOrRunning) {
                        // Existing database ownership always wins, even if another
                        // replica is executing a copy of the legacy action.
                        imported = false;
                    }
                    if (imported) appendEvent(receipt, null, receipt.status(),
                            ActionJournalEvent.Source.LEGACY_IMPORT,
                            receipt.errorCode(), receipt.resultDigest());
                }
            });
        } catch (RuntimeException failure) {
            blockLegacyReview();
        }
    }

    private void blockLegacyReview() {
        legacyReviewRequired = true;
        log.error("ACTION_JOURNAL_LEGACY_REVIEW_REQUIRED：旧版动作记录损坏、无法读取或导入失败；"
                + "已阻止工具执行及回执读写，请人工核验历史记录后再恢复。原文件保持不变。");
    }

    private void requireLegacyReady() {
        if (legacyReviewRequired) throw new IllegalStateException(LEGACY_REVIEW_REQUIRED);
    }

    @Override
    public Claim claim(ActionJournalKey key, String toolName, String argumentsHash, boolean allowRetry) {
        return claim(key, toolName, argumentsHash, allowRetry, false);
    }

    @Override
    public Claim claimEffect(ActionJournalKey key, String toolName, String argumentsHash) {
        return claim(key, toolName, argumentsHash, true, true);
    }

    private Claim claim(ActionJournalKey key, String toolName, String argumentsHash,
                        boolean allowRetry, boolean confirmedEffect) {
        requireLegacyReady();
        try {
            return committed.execute(tx -> claimInTransaction(key, toolName, argumentsHash, allowRetry, confirmedEffect));
        } catch (DuplicateKeyException lostInitialClaim) {
            return new Claim(false, latest(key).orElseThrow());
        }
    }

    private Claim claimInTransaction(ActionJournalKey key, String toolName, String argumentsHash,
                                     boolean allowRetry, boolean confirmedEffect) {
                Optional<ActionJournalEntry> existing = find(key);
                if (existing.isEmpty()) {
                    ActionJournalEntry running = running(key, toolName, argumentsHash, 1);
                    insert(running); // Unique key arbitrates concurrent first dispatches.
                    appendEvent(running, null, ActionExecutionStatus.RUNNING,
                            confirmedEffect ? ActionJournalEvent.Source.EFFECT_CLAIM
                                    : ActionJournalEvent.Source.CLAIM,
                            "", "");
                    return new Claim(true, running);
                }
                ActionJournalEntry previous = existing.get();
                boolean retryable = confirmedEffect
                        ? ActionJournal.permitsEffectRetry(previous)
                        : allowRetry && (previous.status() == ActionExecutionStatus.FAILED
                        || previous.status() == ActionExecutionStatus.TIMEOUT);
                if (!sameAction(previous, toolName, argumentsHash) || !retryable) return new Claim(false, previous);
                ActionJournalEntry running = running(key, toolName, argumentsHash, Math.addExact(previous.attempt(), 1));
                if (replace(previous, running) == 1) {
                    appendEvent(running, previous.status(), ActionExecutionStatus.RUNNING,
                            confirmedEffect ? ActionJournalEvent.Source.EFFECT_RETRY_CLAIM
                                    : ActionJournalEvent.Source.RETRY_CLAIM,
                            previous.errorCode(), previous.resultDigest());
                    return new Claim(true, running);
                }
                return new Claim(false, find(key).orElseThrow());
    }

    @Override
    public GoalAdmission claimForGoal(GoalClaim goal, ActionJournalKey operation, String tool,
                                      String argumentsHash, boolean allowRetry,
                                      ActionJournalKey effect, String effectHash) {
        requireLegacyReady();
        Objects.requireNonNull(goal, "goal"); Objects.requireNonNull(operation, "operation");
        if ((effect == null) != (effectHash == null) || effect != null && keyDigest(operation).equals(keyDigest(effect)))
            throw new IllegalArgumentException("GOAL_ADMISSION_EFFECT_BINDING_INVALID");
        return Objects.requireNonNull(committed.execute(tx -> {
            var rows = jdbc.query("SELECT user_id,tenant_id,session_id,task_id,execution_id,recovery_round_id,"
                            + "goal_state,lease_token,lease_until_ms,deadline_ms FROM agent_pending_goals"
                            + " WHERE goal_id=? FOR UPDATE", (row, n) -> new GoalClaimRow(row.getLong(1),
                            row.getString(2), row.getString(3), row.getLong(4), row.getString(5), row.getString(6),
                            row.getString(7), row.getString(8), row.getLong(9), row.getLong(10)), goal.goalId());
            java.sql.Timestamp databaseTime = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", java.sql.Timestamp.class);
            if (rows.isEmpty()) throw new GoalClaimRevokedException();
            if (rows.size() != 1 || databaseTime == null) throw new IllegalStateException("GOAL_CLAIM_UNAVAILABLE");
            GoalClaimRow row = rows.get(0);
            long now = databaseTime.toInstant().toEpochMilli();
            if (row.userId() != goal.userId() || !Objects.equals(row.tenant(), goal.tenantId())
                    || !Objects.equals(row.session(), goal.sessionId()) || row.task() != goal.taskId()
                    || !Objects.equals(row.execution(), goal.executionId()) || !Objects.equals(row.round(), goal.roundId())
                    || !"CLAIMED".equals(row.state()) || !Objects.equals(row.token(), goal.leaseToken())
                    || row.leaseUntil() <= now || row.deadline() <= now)
                throw new GoalClaimRevokedException();
            List<String> unknown = jdbc.query("SELECT admission_id FROM agent_goal_dispatch_admission"
                            + " WHERE goal_id=? AND admission_state='UNKNOWN' FOR UPDATE",
                    (result, index) -> result.getString(1), goal.goalId());
            if (!unknown.isEmpty()) throw new IllegalStateException("GOAL_PRIOR_OUTCOME_UNKNOWN");
            boolean safeRetry = allowRetry || goalNoDispatchRetry(operation, tool, argumentsHash, effect, effectHash);
            Claim operationClaim = claimInTransaction(operation, tool, argumentsHash, safeRetry, false);
            if (!operationClaim.acquired()) throw new IllegalStateException("GOAL_OPERATION_NOT_ACQUIRED");
            Claim effectClaim = effect == null ? null : claimInTransaction(effect, tool, effectHash, true, true);
            if (effectClaim != null && !effectClaim.acquired()) throw new IllegalStateException("GOAL_EFFECT_NOT_ACQUIRED");
            String id = java.util.UUID.randomUUID().toString();
            jdbc.update("INSERT INTO agent_goal_dispatch_admission (admission_id,goal_id,session_id,user_id,tenant_id,"
                            + "claim_token,operation_digest,operation_attempt,effect_digest,effect_attempt,admission_state,created_ms,updated_ms)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?,'OPEN',?,?)", id, goal.goalId(), goal.sessionId(), goal.userId(),
                    goal.tenantId(), goal.leaseToken(), keyDigest(operation), operationClaim.entry().attempt(),
                    effect == null ? null : keyDigest(effect), effectClaim == null ? null : effectClaim.entry().attempt(), now, now);
            return new GoalAdmission(operationClaim, effectClaim, id);
        }));
    }

    private record GoalClaimRow(long userId, String tenant, String session, long task, String execution,
                                String round, String state, String token, long leaseUntil, long deadline) { }

    /** A non-idempotent operation may retry only when its paired attempt proves no dispatch. */
    private boolean goalNoDispatchRetry(ActionJournalKey operation, String tool, String argumentsHash,
                                        ActionJournalKey effect, String effectHash) {
        if (effect == null) return false;
        ActionJournalEntry previousOperation = find(operation).orElse(null);
        ActionJournalEntry previousEffect = find(effect).orElse(null);
        if (previousOperation == null || previousEffect == null
                || previousOperation.status() != ActionExecutionStatus.FAILED
                || previousEffect.status() != ActionExecutionStatus.FAILED
                || !ActionJournal.EFFECT_RETRY_NO_DISPATCH.equals(previousEffect.errorCode())
                || !sameAction(previousOperation, tool, argumentsHash) || !sameAction(previousEffect, tool, effectHash))
            return false;
        List<String> paired = jdbc.query("SELECT admission_id FROM agent_goal_dispatch_admission"
                        + " WHERE operation_digest=? AND operation_attempt=? AND effect_digest=? AND effect_attempt=?"
                        + " AND admission_state='CLOSED' FOR UPDATE", (row, index) -> row.getString(1),
                keyDigest(operation), previousOperation.attempt(), keyDigest(effect), previousEffect.attempt());
        return paired.size() == 1;
    }

    @Override
    public void append(ActionJournalEntry entry) {
        requireLegacyReady();
        committed.executeWithoutResult(tx -> appendInTransaction(entry));
    }

    private void appendInTransaction(ActionJournalEntry entry) {
            ActionJournalEntry previous = jdbc.query("SELECT " + COLUMNS
                            + " FROM agent_action_receipt WHERE key_digest=? FOR UPDATE",
                    (row, index) -> read(entry.key(), row), keyDigest(entry.key())).stream().findFirst()
                    .orElseThrow(() -> new IllegalStateException("ACTION_JOURNAL_CLAIM_REQUIRED"));
            if (!sameAction(previous, entry.toolName(), entry.argumentsHash())
                    || previous.attempt() != entry.attempt()
                    || previous.status() != ActionExecutionStatus.RUNNING || !entry.status().terminal())
                throw new IllegalStateException("ACTION_JOURNAL_STALE_OUTCOME");
            // The same row lock is taken by recordEffectPre before it can insert
            // a new link. A prepared/inconsistent effect can only close through
            // the paired atomic evidence path, never through an ordinary append.
            List<RetentionEvidence> related = retentionEvidence(keyDigest(entry.key()));
            if (related.size() > TERMINAL_RETENTION_BATCH_SIZE
                    || related.stream().anyMatch(item -> !isClosedEvidence(item))) {
                throw new IllegalStateException("ACTION_JOURNAL_UNCLOSED_EFFECT_REQUIRES_PAIRED_CLOSURE");
            }
            if (replace(previous, entry) != 1) throw new IllegalStateException("ACTION_JOURNAL_STALE_OUTCOME");
            appendEvent(entry, previous.status(), entry.status(),
                    ActionJournalEvent.Source.TERMINAL_APPEND, entry.errorCode(), entry.resultDigest());
    }

    @Override
    public void recordEffectPre(ActionEffectEvidence evidence) {
        requireLegacyReady();
        Objects.requireNonNull(evidence, "evidence");
        evidence.requirePreObservation();
        String operationDigest = keyDigest(evidence.operationKey());
        String effectDigest = keyDigest(evidence.effectKey());
        if (operationDigest.equals(effectDigest)) {
            throw new IllegalArgumentException("ACTION_JOURNAL_EFFECT_DISTINCT_RECEIPTS_REQUIRED");
        }
        try {
        Boolean admitted = committed.execute(tx -> {
            if (targetGuardQuarantined()) return false;
            // Retention locks all linked receipt rows in this same digest order.
            // Pre-observation cannot race retention past a stale unlocked RUNNING read.
            if (operationDigest.compareTo(effectDigest) < 0) {
                requireRunningAttempt(evidence.operationKey(), evidence.operationAttempt());
                requireRunningAttempt(evidence.effectKey(), evidence.effectAttempt());
            } else {
                requireRunningAttempt(evidence.effectKey(), evidence.effectAttempt());
                requireRunningAttempt(evidence.operationKey(), evidence.operationAttempt());
            }
            String target = evidence.before().targetIdentity();
            if (!isSha256(target) || V58__FileTargetClaims.GLOBAL_QUARANTINE_TARGET.equals(target)) {
                installGlobalTargetQuarantine();
                // Commit the quarantine before reporting the rejection. Throwing
                // inside this transaction would silently roll back the barrier.
                return false;
            }
            for (String identity : List.of(operationDigest, effectDigest)) {
                List<RetentionEvidence> existing = retentionEvidence(identity);
                if (existing.size() > TERMINAL_RETENTION_BATCH_SIZE
                        || existing.stream().anyMatch(item -> !isClosedEvidence(item))) {
                    throw new IllegalStateException("ACTION_JOURNAL_UNCLOSED_EFFECT_REQUIRES_PAIRED_CLOSURE");
                }
            }
            acquireFileTarget(evidence, operationDigest, effectDigest);
            long now = System.currentTimeMillis();
            String before = encodeSnapshot(evidence.before());
            jdbc.update("INSERT INTO agent_action_effect_observation (" + EFFECT_EVIDENCE_COLUMNS
                            + ",pre_snapshot_digest) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    keyDigest(evidence.operationKey()), evidence.operationAttempt(), keyDigest(evidence.effectKey()),
                    evidence.effectAttempt(), evidence.scopeDigest(), evidence.intentDigest(), hashText(evidence.observationNonce()),
                    hashText(evidence.observerId()), evidence.authority().name(), evidence.outcome().name(), safeObservationFailure(evidence.reasonCode()),
                    evidence.required(), false, before, null, now, now, hashText(before));
            return true;
        });
        if (!Boolean.TRUE.equals(admitted)) throw new IllegalStateException(FILE_TARGET_GLOBAL_QUARANTINE);
        } catch (DuplicateKeyException concurrentTargetClaim) {
            throw new IllegalStateException(FILE_TARGET_BUSY, concurrentTargetClaim);
        }
    }

    @Override
    public void appendWithEffectEvidence(ActionJournalEntry operationEntry, ActionJournalEntry effectEntry,
                                         ActionEffectEvidence evidence) {
        requireLegacyReady();
        validateEffectTerminal(operationEntry, effectEntry, evidence);
        committed.executeWithoutResult(tx -> pairedTerminalInTransaction(operationEntry, effectEntry, evidence));
    }

    private void validateEffectTerminal(ActionJournalEntry operationEntry, ActionJournalEntry effectEntry,
                                        ActionEffectEvidence evidence) {
        Objects.requireNonNull(operationEntry, "operationEntry");
        Objects.requireNonNull(effectEntry, "effectEntry");
        Objects.requireNonNull(evidence, "evidence");
        evidence.requireTerminals(operationEntry, effectEntry);
        if (keyDigest(operationEntry.key()).equals(keyDigest(effectEntry.key()))
                || evidence.isPreObservation()) {
            throw new IllegalArgumentException("ACTION_JOURNAL_EFFECT_TERMINAL_BINDING_REQUIRED");
        }
        if (evidence.outcome() == EffectObserver.Outcome.APPLIED
                && (operationEntry.status() != ActionExecutionStatus.SUCCEEDED
                    || effectEntry.status() != ActionExecutionStatus.SUCCEEDED)) {
            throw new IllegalArgumentException("ACTION_JOURNAL_APPLIED_EFFECT_REQUIRES_SUCCESS");
        }
        if (evidence.outcome() == EffectObserver.Outcome.APPLIED
                && (ActionJournal.EFFECT_RETRY_NO_DISPATCH.equals(operationEntry.errorCode())
                    || ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX.equals(operationEntry.errorCode())
                    || ActionJournal.EFFECT_RETRY_NO_DISPATCH.equals(effectEntry.errorCode())
                    || ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX.equals(effectEntry.errorCode()))) {
            throw new IllegalArgumentException("ACTION_JOURNAL_APPLIED_EFFECT_CANNOT_GRANT_RETRY");
        }
        if (evidence.required() && evidence.outcome() == EffectObserver.Outcome.INDETERMINATE
                && (operationEntry.status() != ActionExecutionStatus.UNKNOWN
                    || effectEntry.status() != ActionExecutionStatus.UNKNOWN)) {
            throw new IllegalArgumentException("ACTION_JOURNAL_REQUIRED_EFFECT_UNKNOWN_REQUIRES_QUARANTINE");
        }
    }

    private void pairedTerminalInTransaction(ActionJournalEntry operationEntry, ActionJournalEntry effectEntry,
                                             ActionEffectEvidence evidence) {
            // Same guard-first ordering as pre-observation admission. A global
            // quarantine may block new work while still allowing this exact
            // active attempt to report its authoritative terminal observation.
            targetGuardQuarantined();
            // Match pre-observation and retention's digest order to avoid a
            // reverse-order lock cycle across operation/effect identities.
            if (keyDigest(operationEntry.key()).compareTo(keyDigest(effectEntry.key())) < 0) {
                requireRunningAttempt(operationEntry.key(), operationEntry.attempt());
                requireRunningAttempt(effectEntry.key(), effectEntry.attempt());
            } else {
                requireRunningAttempt(effectEntry.key(), effectEntry.attempt());
                requireRunningAttempt(operationEntry.key(), operationEntry.attempt());
            }
            String operationDigest = keyDigest(operationEntry.key()), effectDigest = keyDigest(effectEntry.key());
            for (String identity : List.of(operationDigest, effectDigest)) {
                List<RetentionEvidence> related = retentionEvidence(identity);
                if (related.size() > TERMINAL_RETENTION_BATCH_SIZE) {
                    throw new IllegalStateException("ACTION_JOURNAL_EFFECT_EVIDENCE_EXCEEDS_LIMIT");
                }
                for (RetentionEvidence item : related) {
                    boolean current = operationDigest.equals(item.operation()) && effectDigest.equals(item.effect())
                            && item.operationAttempt() == operationEntry.attempt()
                            && item.effectAttempt() == effectEntry.attempt();
                    if (!current && !isClosedEvidence(item)) {
                        throw new IllegalStateException("ACTION_JOURNAL_UNCLOSED_EFFECT_REQUIRES_PAIRED_CLOSURE");
                    }
                }
            }
            FileTargetClaim targetClaim = lockMatchingFileTarget(evidence, operationDigest, effectDigest);
            transitionTerminal(operationEntry);
            transitionTerminal(effectEntry);
            int updated = jdbc.update("UPDATE agent_action_effect_observation SET authority=?,outcome=?,reason_code=?,"
                            + "dispatched_flag=?,post_snapshot_json=?,updated_ms=? WHERE receipt_key_digest=?"
                            + " AND operation_attempt=? AND effect_key_digest=? AND effect_attempt=?"
                            + " AND scope_digest=? AND intent_digest=? AND observation_nonce=? AND observer_id=?"
                            + " AND required_flag=? AND pre_snapshot_digest=? AND post_snapshot_json IS NULL"
                            + " AND dispatched_flag=FALSE AND outcome='INDETERMINATE' AND reason_code='PREPARED'",
                    evidence.authority().name(), evidence.outcome().name(), safeObservationFailure(evidence.reasonCode()), evidence.dispatched(),
                    encodeSnapshot(evidence.after()), System.currentTimeMillis(), keyDigest(evidence.operationKey()),
                    evidence.operationAttempt(), keyDigest(evidence.effectKey()), evidence.effectAttempt(),
                    evidence.scopeDigest(), evidence.intentDigest(), hashText(evidence.observationNonce()), hashText(evidence.observerId()),
                    evidence.required(), hashText(encodeSnapshot(evidence.before())));
            if (updated != 1) throw new IllegalStateException("ACTION_JOURNAL_EFFECT_PRE_EVIDENCE_MISSING_OR_STALE");
            List<RetentionEvidence> paired = retentionEvidenceForAttempt(operationDigest, operationEntry.attempt(),
                    effectDigest, effectEntry.attempt());
            boolean verifiedSuccess = operationEntry.status() == ActionExecutionStatus.SUCCEEDED
                    && effectEntry.status() == ActionExecutionStatus.SUCCEEDED
                    && paired.size() == 1 && isClosedEvidence(paired.getFirst());
            if (verifiedSuccess) {
                int released = jdbc.update("DELETE FROM agent_file_target_claim WHERE target_digest=?"
                                + " AND claim_state='ACTIVE' AND operation_digest=? AND operation_attempt=?"
                                + " AND effect_digest=? AND effect_attempt=? AND intent_digest=?",
                        targetClaim.targetDigest(), operationDigest, operationEntry.attempt(), effectDigest,
                        effectEntry.attempt(), evidence.intentDigest());
                if (released != 1) throw new IllegalStateException("ACTION_JOURNAL_FILE_TARGET_CLAIM_STALE");
            } else {
                int quarantined = jdbc.update("UPDATE agent_file_target_claim SET claim_state='QUARANTINED',updated_ms=?"
                                + " WHERE target_digest=? AND claim_state='ACTIVE' AND operation_digest=?"
                                + " AND operation_attempt=? AND effect_digest=? AND effect_attempt=? AND intent_digest=?",
                        System.currentTimeMillis(), targetClaim.targetDigest(), operationDigest, operationEntry.attempt(),
                        effectDigest, effectEntry.attempt(), evidence.intentDigest());
                if (quarantined != 1) throw new IllegalStateException("ACTION_JOURNAL_FILE_TARGET_CLAIM_STALE");
            }
    }

    /** The target is a stable workspace-root + relative-path identity, independent of tool and execution. */
    private void acquireFileTarget(ActionEffectEvidence evidence, String operationDigest, String effectDigest) {
        String target = evidence.before().targetIdentity();
        List<FileTargetClaim> existing = jdbc.query("SELECT target_digest,claim_state,operation_digest,operation_attempt,"
                        + "effect_digest,effect_attempt,intent_digest FROM agent_file_target_claim WHERE target_digest=? FOR UPDATE",
                (row, index) -> new FileTargetClaim(row.getString(1), row.getString(2), row.getString(3), row.getInt(4),
                        row.getString(5), row.getInt(6), row.getString(7)), target);
        if (!existing.isEmpty()) throw new IllegalStateException(FILE_TARGET_BUSY);
        long now = System.currentTimeMillis();
        try {
            jdbc.update("INSERT INTO agent_file_target_claim (target_digest,claim_state,operation_digest,operation_attempt,"
                            + "effect_digest,effect_attempt,intent_digest,created_ms,updated_ms) VALUES (?,'ACTIVE',?,?,?,?,?,?,?)",
                    target, operationDigest, evidence.operationAttempt(), effectDigest, evidence.effectAttempt(),
                    evidence.intentDigest(), now, now);
        } catch (DuplicateKeyException conflict) {
            throw new IllegalStateException(FILE_TARGET_BUSY, conflict);
        }
    }

    private boolean targetGuardQuarantined() {
        List<Boolean> rows = jdbc.query("SELECT quarantined FROM agent_file_target_claim_guard WHERE guard_id=1 FOR UPDATE",
                (row, index) -> row.getBoolean(1));
        if (rows.size() != 1) throw new IllegalStateException("ACTION_JOURNAL_FILE_TARGET_GUARD_UNAVAILABLE");
        return rows.getFirst();
    }

    private void installGlobalTargetQuarantine() {
        String sentinel = V58__FileTargetClaims.GLOBAL_QUARANTINE_TARGET;
        try {
            jdbc.update("INSERT INTO agent_file_target_claim (target_digest,claim_state,operation_digest,operation_attempt,"
                            + "effect_digest,effect_attempt,intent_digest,created_ms,updated_ms)"
                            + " VALUES (?,'QUARANTINED',?,0,?,0,?,?,?)",
                    sentinel, sentinel, sentinel, sentinel, System.currentTimeMillis(), System.currentTimeMillis());
        } catch (DuplicateKeyException alreadyQuarantined) {
            // Existing sentinel is already a permanent deny condition.
        }
        if (jdbc.update("UPDATE agent_file_target_claim_guard SET quarantined=TRUE WHERE guard_id=1") != 1)
            throw new IllegalStateException("ACTION_JOURNAL_FILE_TARGET_GUARD_UNAVAILABLE");
    }

    /** Only an exact active claim can be finalized; quarantined claims need operator resolution. */
    private FileTargetClaim lockMatchingFileTarget(ActionEffectEvidence evidence,
                                                    String operationDigest, String effectDigest) {
        String target = evidence.before().targetIdentity();
        List<FileTargetClaim> rows = jdbc.query("SELECT target_digest,claim_state,operation_digest,operation_attempt,"
                        + "effect_digest,effect_attempt,intent_digest FROM agent_file_target_claim WHERE target_digest=? FOR UPDATE",
                (row, index) -> new FileTargetClaim(row.getString(1), row.getString(2), row.getString(3), row.getInt(4),
                        row.getString(5), row.getInt(6), row.getString(7)), target);
        if (rows.size() != 1) throw new IllegalStateException("ACTION_JOURNAL_FILE_TARGET_CLAIM_MISSING_OR_AMBIGUOUS");
        FileTargetClaim claim = rows.getFirst();
        if (!"ACTIVE".equals(claim.state()) || !claim.operationDigest().equals(operationDigest)
                || claim.operationAttempt() != evidence.operationAttempt() || !claim.effectDigest().equals(effectDigest)
                || claim.effectAttempt() != evidence.effectAttempt() || !claim.intentDigest().equals(evidence.intentDigest()))
            throw new IllegalStateException("ACTION_JOURNAL_FILE_TARGET_CLAIM_MISMATCH");
        return claim;
    }

    private List<RetentionEvidence> retentionEvidenceForAttempt(String operation, int operationAttempt,
                                                                 String effect, int effectAttempt) {
        return jdbc.query("SELECT receipt_key_digest,operation_attempt,effect_key_digest,effect_attempt,scope_digest,"
                        + "intent_digest,observation_nonce,observer_id,authority,outcome,reason_code,dispatched_flag,"
                        + "pre_snapshot_json,pre_snapshot_digest,post_snapshot_json,created_ms,updated_ms"
                        + " FROM agent_action_effect_observation WHERE receipt_key_digest=? AND operation_attempt=?"
                        + " AND effect_key_digest=? AND effect_attempt=? FOR UPDATE",
                (row, index) -> new RetentionEvidence(row.getString(1), row.getInt(2), row.getString(3), row.getInt(4),
                        row.getString(5), row.getString(6), row.getString(7), row.getString(8), row.getString(9),
                        row.getString(10), row.getString(11), row.getBoolean(12), row.getString(13), row.getString(14),
                        row.getString(15), row.getLong(16), row.getLong(17)),
                operation, operationAttempt, effect, effectAttempt);
    }

    private record FileTargetClaim(String targetDigest, String state, String operationDigest, int operationAttempt,
                                   String effectDigest, int effectAttempt, String intentDigest) { }

    @Override
    public void finishGoal(GoalAdmission admission, ActionJournalEntry operation, ActionJournalEntry effect,
                           ActionEffectEvidence evidence, boolean handlerExitedOrNeverStarted) {
        requireLegacyReady();
        Objects.requireNonNull(admission, "admission"); Objects.requireNonNull(operation, "operation");
        if (!admission.operation().acquired() || !admission.operation().entry().key().equals(operation.key())
                || admission.operation().entry().attempt() != operation.attempt()
                || (admission.effect() == null) != (effect == null)
                || effect != null && (!admission.effect().acquired()
                    || !admission.effect().entry().key().equals(effect.key())
                    || admission.effect().entry().attempt() != effect.attempt()))
            throw new IllegalArgumentException("GOAL_ADMISSION_RECEIPT_MISMATCH");
        if (evidence != null) validateEffectTerminal(operation, effect, evidence);
        if (!handlerExitedOrNeverStarted && (operation.status() != ActionExecutionStatus.UNKNOWN
                || effect != null && effect.status() != ActionExecutionStatus.UNKNOWN))
            throw new IllegalArgumentException("GOAL_HANDLER_LIVENESS_UNKNOWN");
        committed.executeWithoutResult(tx -> {
            List<String> goals = jdbc.query("SELECT goal_id FROM agent_goal_dispatch_admission WHERE admission_id=?",
                    (row, n) -> row.getString(1), admission.admissionId());
            if (goals.size() != 1) throw new IllegalStateException("GOAL_ADMISSION_NOT_FOUND");
            // All writers lock goal before admission. The UNKNOWN transition and
            // a later admission are therefore ordered by the same database row.
            List<String> lockedGoals = jdbc.query("SELECT goal_id FROM agent_pending_goals WHERE goal_id=? FOR UPDATE",
                    (row, n) -> row.getString(1), goals.get(0));
            if (lockedGoals.size() != 1) throw new IllegalStateException("GOAL_ADMISSION_GOAL_MISSING");
            var rows = jdbc.query("SELECT operation_digest,operation_attempt,effect_digest,effect_attempt,admission_state"
                            + " FROM agent_goal_dispatch_admission WHERE admission_id=? FOR UPDATE",
                    (row, n) -> new AdmissionRow(row.getString(1), row.getInt(2), row.getString(3),
                            row.getObject(4) == null ? null : row.getInt(4), row.getString(5)), admission.admissionId());
            if (rows.size() != 1) throw new IllegalStateException("GOAL_ADMISSION_NOT_FOUND");
            AdmissionRow row = rows.get(0);
            if (!"OPEN".equals(row.state()) || !row.operation().equals(keyDigest(operation.key()))
                    || row.operationAttempt() != operation.attempt()
                    || !Objects.equals(row.effect(), effect == null ? null : keyDigest(effect.key()))
                    || !Objects.equals(row.effectAttempt(), effect == null ? null : effect.attempt()))
                throw new IllegalStateException("GOAL_ADMISSION_STALE");
            if (evidence != null) {
                pairedTerminalInTransaction(operation, effect, evidence);
            } else {
                // All receipt transitions and the admission status commit together.
                // Lock both receipts in digest order, the same order as evidence writes.
                if (effect != null && keyDigest(effect.key()).compareTo(keyDigest(operation.key())) < 0) {
                    appendInTransaction(effect); appendInTransaction(operation);
                } else {
                    appendInTransaction(operation); if (effect != null) appendInTransaction(effect);
                }
            }
            boolean unknown = !handlerExitedOrNeverStarted || operation.status() == ActionExecutionStatus.UNKNOWN
                    || effect != null && effect.status() == ActionExecutionStatus.UNKNOWN;
            if (jdbc.update("UPDATE agent_goal_dispatch_admission SET admission_state=?,updated_ms=?"
                            + " WHERE admission_id=? AND admission_state='OPEN'",
                    unknown ? "UNKNOWN" : "CLOSED", System.currentTimeMillis(), admission.admissionId()) != 1)
                throw new IllegalStateException("GOAL_ADMISSION_STALE");
        });
    }

    private record AdmissionRow(String operation, int operationAttempt, String effect, Integer effectAttempt, String state) { }

    private void transitionTerminal(ActionJournalEntry entry) {
        ActionJournalEntry previous = find(entry.key())
                .orElseThrow(() -> new IllegalStateException("ACTION_JOURNAL_CLAIM_REQUIRED"));
        if (!sameAction(previous, entry.toolName(), entry.argumentsHash())
                || previous.attempt() != entry.attempt()
                || previous.status() != ActionExecutionStatus.RUNNING
                || replace(previous, entry) != 1) {
            throw new IllegalStateException("ACTION_JOURNAL_STALE_OUTCOME");
        }
        appendEvent(entry, previous.status(), entry.status(), ActionJournalEvent.Source.TERMINAL_APPEND,
                entry.errorCode(), entry.resultDigest());
    }

    @Override
    public Optional<ActionJournalEntry> latest(ActionJournalKey key) {
        requireLegacyReady();
        return committed.execute(tx -> find(key));
    }

    @Override
    public void bindSandboxOperation(SandboxOperationCorrelation correlation) {
        requireLegacyReady();
        Objects.requireNonNull(correlation, "correlation");
        correlation.requireDispatchInvocation();
        String identityDigest = SandboxOperationCorrelation.identityDigest(correlation.identity());
        String identityJson;
        try { identityJson = JSON.writeValueAsString(correlation.identity()); }
        catch (Exception invalid) { throw new IllegalStateException("SANDBOX_CORRELATION_IDENTITY_ENCODING_FAILED"); }
        committed.executeWithoutResult(tx -> {
            correlation.requireDispatchInvocation();
            List<ActionJournalEntry> rows = jdbc.query("SELECT " + COLUMNS + " FROM agent_action_receipt"
                            + " WHERE key_digest IN (?,?) ORDER BY key_digest FOR UPDATE",
                    (row, index) -> readDigestRow(row), correlation.operationReceiptId(), correlation.effectReceiptId());
            if (rows.size() != 2) throw new IllegalStateException("SANDBOX_CORRELATION_RECEIPT_MISSING");
            ActionJournalEntry operation = rows.stream().filter(row -> row.receiptId().equals(correlation.operationReceiptId())).findFirst().orElseThrow();
            ActionJournalEntry effect = rows.stream().filter(row -> row.receiptId().equals(correlation.effectReceiptId())).findFirst().orElseThrow();
            if (operation.status() != ActionExecutionStatus.RUNNING || effect.status() != ActionExecutionStatus.RUNNING
                    || !"sandbox_exec".equals(operation.toolName()) || !"sandbox_exec".equals(effect.toolName())
                    || operation.attempt() != correlation.operationAttempt() || effect.attempt() != correlation.effectAttempt()
                    || !hashText(correlation.identity().sessionId()).equals(operation.sessionIdHash())
                    || !hashText(correlation.identity().sessionId()).equals(effect.sessionIdHash())
                    || !operation.argumentsHash().equals(correlation.operationArgumentsHash())
                    || !effect.argumentsHash().equals(correlation.effectArgumentsHash()))
                throw new IllegalStateException("SANDBOX_CORRELATION_ATTEMPT_NOT_RUNNING");
            List<CorrelationRow> existing = jdbc.query("SELECT operation_digest,operation_attempt,operation_arguments_hash,"
                            + "effect_digest,effect_attempt,effect_arguments_hash,identity_digest,identity_json,request_digest,"
                            + "command_sha256,plan_node_digest,resolution_status,resolution_proof_digest,created_ms,updated_ms"
                            + " FROM agent_sandbox_action_correlation WHERE (operation_digest=? AND operation_attempt=?)"
                            + " OR (effect_digest=? AND effect_attempt=?) OR identity_digest=? FOR UPDATE",
                    (row, index) -> readCorrelation(row), correlation.operationReceiptId(), correlation.operationAttempt(),
                    correlation.effectReceiptId(), correlation.effectAttempt(), identityDigest);
            if (!existing.isEmpty()) {
                if (existing.size() != 1 || !existing.get(0).matches(correlation))
                    throw new IllegalStateException("SANDBOX_CORRELATION_CONFLICT");
                return;
            }
            jdbc.update("INSERT INTO agent_sandbox_action_correlation (operation_digest,operation_attempt,operation_arguments_hash,"
                            + "effect_digest,effect_attempt,effect_arguments_hash,identity_digest,identity_json,request_digest,"
                            + "command_sha256,plan_node_digest,resolution_status,resolution_proof_digest,created_ms,updated_ms)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,NULL,NULL,?,?)", correlation.operationReceiptId(), correlation.operationAttempt(),
                    correlation.operationArgumentsHash(), correlation.effectReceiptId(), correlation.effectAttempt(), correlation.effectArgumentsHash(),
                    identityDigest, identityJson, correlation.requestDigest(), correlation.commandSha256(), correlation.planNodeDigest(),
                    System.currentTimeMillis(), System.currentTimeMillis());
        });
    }

    @Override
    public Optional<SandboxOperationCorrelation> sandboxOperation(ActionJournalKey effect, int effectAttempt) {
        return sandboxOperationByReceipt(keyDigest(effect), effectAttempt);
    }

    @Override
    public Optional<SandboxOperationCorrelation> sandboxOperationByReceipt(String effectDigest, int effectAttempt) {
        requireLegacyReady();
        if (!isSha256(effectDigest) || effectAttempt < 1) throw new IllegalArgumentException("SANDBOX_CORRELATION_LOOKUP_INVALID");
        return committed.execute(tx -> jdbc.query("SELECT operation_digest,operation_attempt,operation_arguments_hash,"
                        + "effect_digest,effect_attempt,effect_arguments_hash,identity_digest,identity_json,request_digest,"
                        + "command_sha256,plan_node_digest,resolution_status,resolution_proof_digest,created_ms,updated_ms"
                        + " FROM agent_sandbox_action_correlation WHERE effect_digest=? AND effect_attempt=?",
                (row, index) -> readCorrelation(row), effectDigest, effectAttempt).stream().findFirst().map(row -> {
                    var correlation = row.correlation(); correlation.requireCurrentScope(); return correlation;
                }));
    }

    @Override
    public void resolveManagedSandboxOutcome(SandboxOperationResolution resolution) {
        requireLegacyReady(); Objects.requireNonNull(resolution, "resolution"); resolution.requireCurrentScope();
        SandboxOperationCorrelation correlation = resolution.correlation();
        committed.executeWithoutResult(tx -> {
            correlation.requireCurrentScope();
            List<ActionJournalEntry> rows = jdbc.query("SELECT " + COLUMNS + " FROM agent_action_receipt"
                            + " WHERE key_digest IN (?,?) ORDER BY key_digest FOR UPDATE",
                    (row, index) -> readDigestRow(row), correlation.operationReceiptId(), correlation.effectReceiptId());
            if (rows.size() != 2)
                throw new IllegalStateException("SANDBOX_CORRELATION_OUTCOME_NOT_UNKNOWN");
            ActionJournalEntry operation = rows.stream().filter(row -> row.receiptId().equals(correlation.operationReceiptId())).findFirst().orElseThrow();
            ActionJournalEntry effect = rows.stream().filter(row -> row.receiptId().equals(correlation.effectReceiptId())).findFirst().orElseThrow();
            List<CorrelationRow> correlations = jdbc.query("SELECT operation_digest,operation_attempt,operation_arguments_hash,"
                            + "effect_digest,effect_attempt,effect_arguments_hash,identity_digest,identity_json,request_digest,"
                            + "command_sha256,plan_node_digest,resolution_status,resolution_proof_digest,created_ms,updated_ms"
                            + " FROM agent_sandbox_action_correlation WHERE operation_digest=? AND operation_attempt=? FOR UPDATE",
                    (row, index) -> readCorrelation(row), correlation.operationReceiptId(), correlation.operationAttempt());
            if (correlations.size() != 1 || !correlations.get(0).matches(correlation))
                throw new IllegalStateException("SANDBOX_CORRELATION_NOT_FOUND");
            CorrelationRow linked = correlations.get(0);
            if (operation.attempt() != correlation.operationAttempt() || effect.attempt() != correlation.effectAttempt()
                    || !operation.argumentsHash().equals(correlation.operationArgumentsHash())
                    || !effect.argumentsHash().equals(correlation.effectArgumentsHash()))
                throw new IllegalStateException("SANDBOX_CORRELATION_ATTEMPT_MISMATCH");
            if (linked.resolutionStatus() != null) {
                if (linked.resolutionStatus().equals(resolution.status().name()) && Objects.equals(linked.proofDigest(), resolution.proofDigest())
                        && operation.status() == resolution.status() && effect.status() == resolution.status()
                        && operation.resultDigest().equals(resolution.proofDigest()) && effect.resultDigest().equals(resolution.proofDigest())) return;
                throw new IllegalStateException("SANDBOX_CORRELATION_ALREADY_RESOLVED");
            }
            if (operation.status() != ActionExecutionStatus.UNKNOWN || effect.status() != ActionExecutionStatus.UNKNOWN)
                throw new IllegalStateException("SANDBOX_CORRELATION_OUTCOME_NOT_UNKNOWN");
            if (!retentionEvidence(correlation.operationReceiptId()).isEmpty()
                    || !retentionEvidence(correlation.effectReceiptId()).isEmpty())
                throw new IllegalStateException("SANDBOX_CORRELATION_HAS_HOST_FILE_EFFECTS");
            Integer admissions = jdbc.queryForObject("SELECT COUNT(*) FROM agent_goal_dispatch_admission"
                            + " WHERE (operation_digest=? AND operation_attempt=?) OR (effect_digest=? AND effect_attempt=?)",
                    Integer.class, correlation.operationReceiptId(), correlation.operationAttempt(),
                    correlation.effectReceiptId(), correlation.effectAttempt());
            if (admissions == null || admissions != 0)
                throw new IllegalStateException("SANDBOX_GOAL_ADMISSION_RECOVERY_UNAVAILABLE");
            String error = resolution.status() == ActionExecutionStatus.SUCCEEDED ? "" : ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX;
            String proofDigest = resolution.proofDigest();
            long now = System.currentTimeMillis();
            updateManaged(rowDigest(operation), correlation.operationAttempt(), resolution.status(), error, proofDigest, now);
            updateManaged(rowDigest(effect), correlation.effectAttempt(), resolution.status(), error, proofDigest, now);
            appendEvent(correlation.operationReceiptId(), operation.attempt(), now, ActionExecutionStatus.UNKNOWN,
                    resolution.status(), ActionJournalEvent.Source.MANAGED_SANDBOX_RECONCILE, error, proofDigest);
            appendEvent(correlation.effectReceiptId(), effect.attempt(), now, ActionExecutionStatus.UNKNOWN,
                    resolution.status(), ActionJournalEvent.Source.MANAGED_SANDBOX_RECONCILE, error, proofDigest);
            jdbc.update("UPDATE agent_sandbox_action_correlation SET resolution_status=?,resolution_proof_digest=?,updated_ms=?"
                            + " WHERE operation_digest=? AND operation_attempt=? AND resolution_status IS NULL", resolution.status().name(), proofDigest, now,
                    correlation.operationReceiptId(), correlation.operationAttempt());
        });
    }

    private void updateManaged(String digest, int attempt, ActionExecutionStatus status, String error, String proof, long now) {
        if (jdbc.update("UPDATE agent_action_receipt SET execution_status=?,error_code=?,result_digest=?,timestamp_ms=?"
                        + " WHERE key_digest=? AND attempt=? AND execution_status='UNKNOWN'", status.name(), safeCode(error), safeDigest(proof), now, digest, attempt) != 1)
            throw new IllegalStateException("SANDBOX_CORRELATION_OUTCOME_CAS_FAILED");
    }

    private static String rowDigest(ActionJournalEntry entry) { return entry.receiptId(); }

    private ActionJournalEntry readDigestRow(java.sql.ResultSet row) throws java.sql.SQLException {
        String digest = row.getString("key_digest");
        return read(reviewKeyFromDigest(digest), row);
    }

    private static ActionJournalKey reviewKeyFromDigest(String digest) {
        return new ActionJournalKey("receipt:" + digest, "opaque", "opaque", "opaque");
    }

    private static CorrelationRow readCorrelation(java.sql.ResultSet row) throws java.sql.SQLException {
        try {
            CorrelationRow result = new CorrelationRow(row.getString(1), row.getInt(2), row.getString(3), row.getString(4), row.getInt(5),
                    row.getString(6), row.getString(7), JSON.readerFor(SandboxExecutionIdentity.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readValue(row.getString(8)), row.getString(9),
                    row.getString(10), row.getString(11), row.getString(12), row.getString(13), row.getLong(14), row.getLong(15));
            if (!SandboxOperationCorrelation.identityDigest(result.identity()).equals(result.identityDigest()))
                throw new IllegalStateException("SANDBOX_CORRELATION_IDENTITY_DIGEST_MISMATCH");
            return result;
        } catch (Exception invalid) { throw new java.sql.SQLException("SANDBOX_CORRELATION_ROW_INVALID", invalid); }
    }

    private record CorrelationRow(String operationDigest, int operationAttempt, String operationArgumentsHash,
                                  String effectDigest, int effectAttempt, String effectArgumentsHash, String identityDigest,
                                  SandboxExecutionIdentity identity, String requestDigest, String commandSha256,
                                  String planNodeDigest, String resolutionStatus, String proofDigest, long created, long updated) {
        SandboxOperationCorrelation correlation() {
            return new SandboxOperationCorrelation(1, operationDigest, operationAttempt, operationArgumentsHash,
                    effectDigest, effectAttempt, effectArgumentsHash, identity, requestDigest, commandSha256, planNodeDigest);
        }
        boolean matches(SandboxOperationCorrelation correlation) {
            return operationDigest.equals(correlation.operationReceiptId()) && operationAttempt == correlation.operationAttempt()
                    && operationArgumentsHash.equals(correlation.operationArgumentsHash()) && effectDigest.equals(correlation.effectReceiptId())
                    && effectAttempt == correlation.effectAttempt() && effectArgumentsHash.equals(correlation.effectArgumentsHash())
                    && identity.equals(correlation.identity()) && requestDigest.equals(correlation.requestDigest())
                    && commandSha256.equals(correlation.commandSha256()) && planNodeDigest.equals(correlation.planNodeDigest());
        }
    }

    @Override
    public List<ActionJournalEntry> unresolved() {
        // Keys are deliberately opaque at rest. Human reconciliation uses the
        // planner's execution/node identity, never a blind journal replay.
        return committed.execute(tx -> jdbc.query("SELECT " + COLUMNS + " FROM agent_action_receipt"
                        + " WHERE execution_status IN ('UNKNOWN','RUNNING') ORDER BY timestamp_ms",
                (row, index) -> read(reviewKey(row), row)));
    }

    @Override
    public List<ActionJournalEntry> unresolved(int limit) {
        return unresolved(limit, 0);
    }

    @Override
    public List<ActionJournalEntry> unresolved(int limit, int offset) {
        requireLegacyReady();
        int bounded = Math.max(1, Math.min(500, limit));
        int boundedOffset = Math.max(0, Math.min(1_000_000, offset));
        return committed.execute(tx -> jdbc.query("SELECT " + COLUMNS + " FROM agent_action_receipt"
                        + " WHERE execution_status IN ('UNKNOWN','RUNNING') ORDER BY timestamp_ms,key_digest LIMIT ? OFFSET ?",
                (row, index) -> read(reviewKey(row), row), bounded, boundedOffset));
    }

    @Override
    public List<ActionJournalEvent> history(String receiptId, int limit, int offset) {
        requireLegacyReady();
        String digest = normalizeReceiptId(receiptId);
        int boundedLimit = Math.max(1, Math.min(MAX_HISTORY_PAGE_SIZE, limit));
        int boundedOffset = Math.max(0, Math.min(MAX_HISTORY_OFFSET, offset));
        return committed.execute(tx -> jdbc.query("SELECT event_id,receipt_key_digest,attempt,from_status,to_status,"
                        + "event_source,error_code,result_digest,timestamp_ms FROM agent_action_receipt_event"
                        + " WHERE receipt_key_digest=? ORDER BY event_id LIMIT ? OFFSET ?",
                (row, index) -> readEvent(row), digest, boundedLimit, boundedOffset));
    }

    /** Neither UNKNOWN nor RUNNING proves that a timed-out worker has stopped. */
    @Override
    public Optional<ActionJournalEntry> reconcile(String receiptId,
                                                  ActionExecutionStatus resolution,
                                                  String note) {
        requireLegacyReady();
        normalizeReceiptId(receiptId);
        if (resolution != ActionExecutionStatus.FAILED
                && resolution != ActionExecutionStatus.CANCELLED) {
            throw new IllegalArgumentException("reconciliation must resolve to FAILED or CANCELLED");
        }
        throw new IllegalStateException("ACTION_JOURNAL_WORKER_TERMINATION_PROOF_REQUIRED");
    }

    /**
     * Keep confirmed receipts long enough to protect old task replays, then prune only
     * confirmed outcomes. RUNNING and UNKNOWN are safety barriers and are never aged out.
     */
    @Scheduled(cron = "${agent.action-journal.purge-cron:0 20 3 * * *}")
    public void purgeExpiredTerminalReceipts() {
        if (legacyReviewRequired) return;
        int retentionDays = Math.max(365, Math.min(36_500, terminalRetentionDays));
        long cutoff = java.time.Instant.now().minus(java.time.Duration.ofDays(retentionDays)).toEpochMilli();
        try {
            int removed = purgeTerminalReceiptsBefore(cutoff);
            if (removed > 0) log.info("已清理 {} 条超过 {} 天保留期的终态动作回执", removed, retentionDays);
        } catch (RuntimeException failure) {
            // A failed maintenance pass must never change execution authority.
            log.warn("动作回执保留期清理失败；未改变执行状态", failure);
        }
    }

    synchronized int purgeTerminalReceiptsBefore(long cutoffEpochMillis) {
        requireLegacyReady();
        // Each candidate is a connected component of receipt identities joined by
        // any historical observation, not merely a single operation/effect pair.
        // Scan by keyset so retained/oversized groups cannot block later entries.
        // Separate component transactions bound row locks and make a deadlock or
        // concurrent change roll back the complete component without partial loss.
        int removed = 0;
        String after = retentionCursor;
        long deadline = System.nanoTime() + TERMINAL_RETENTION_MAX_NANOS;
        int[] queryBudget = {TERMINAL_RETENTION_MAX_QUERIES};
        TransactionTemplate retentionTransaction = new TransactionTemplate(
                Objects.requireNonNull(committed.getTransactionManager(), "retention transaction manager"));
        retentionTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        retentionTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        retentionTransaction.setTimeout((int) java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(TERMINAL_RETENTION_MAX_NANOS));
        List<String> page = retentionTransaction.execute(tx -> jdbc.query("SELECT key_digest FROM agent_action_receipt"
                            + " WHERE key_digest > ? AND timestamp_ms < ?"
                            + " AND execution_status IN ('SUCCEEDED','FAILED','TIMEOUT','CANCELLED')"
                            + " ORDER BY key_digest LIMIT " + TERMINAL_RETENTION_MAX_CANDIDATES,
                    (row, index) -> row.getString("key_digest"), after, cutoffEpochMillis));
        if (page.isEmpty()) {
            retentionCursor = "";
            return 0;
        }
        for (String candidate : page) {
                if (queryBudget[0] <= 0 || System.nanoTime() - deadline >= 0) return removed;
                // Advance past a blocked/oversized component so it cannot starve
                // unrelated receipts. The next completed pass wraps to the start.
                retentionCursor = candidate;
                Integer count = retentionTransaction.execute(tx -> {
                    java.util.Set<String> component = new java.util.TreeSet<>();
                    java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
                    boolean[] linked = {false};
                    component.add(candidate);
                    queue.add(candidate);
                    while (!queue.isEmpty()) {
                        if (--queryBudget[0] < 0 || System.nanoTime() - deadline >= 0) return 0;
                        String identity = queue.removeFirst();
                        List<RetentionEvidence> links = retentionEvidence(identity);
                        if (links.size() > TERMINAL_RETENTION_BATCH_SIZE) return 0;
                        if (!links.isEmpty()) linked[0] = true;
                        for (RetentionEvidence link : links) {
                            for (String related : new String[]{link.operation(), link.effect()}) {
                                // Malformed/orphan evidence is never deleted by retention.
                                if (related == null || !related.matches("[0-9a-f]{64}")) return 0;
                                if (component.add(related)) {
                                    if (component.size() > TERMINAL_RETENTION_BATCH_SIZE) return 0;
                                    queue.addLast(related);
                                }
                            }
                        }
                    }

                    // Lock in exactly the same order as recordEffectPre. Missing,
                    // unresolved, or not-yet-expired members preserve the group.
                    java.util.Map<String, Integer> attempts = new java.util.HashMap<>();
                    for (String identity : component) {
                        if (--queryBudget[0] < 0 || System.nanoTime() - deadline >= 0) return 0;
                        List<Object[]> receipts = jdbc.query("SELECT execution_status,timestamp_ms,attempt"
                                        + " FROM agent_action_receipt WHERE key_digest=? FOR UPDATE",
                                (row, index) -> new Object[]{row.getString(1), row.getLong(2), row.getInt(3)}, identity);
                        if (receipts.size() != 1) return 0;
                        Object[] receipt = receipts.get(0);
                        if (!java.util.Set.of("SUCCEEDED", "FAILED", "TIMEOUT", "CANCELLED").contains(receipt[0])
                                || (long) receipt[1] >= cutoffEpochMillis || (int) receipt[2] < 1
                                || linked[0] && !"SUCCEEDED".equals(receipt[0])) return 0;
                        attempts.put(identity, (int) receipt[2]);
                    }

                    // Re-read all links after acquiring the locks. A concurrent
                    // pre-observation must acquire these same locks before insert.
                    // New edges or recent evidence make the entire group ineligible.
                    for (String identity : component) {
                        if (--queryBudget[0] < 0 || System.nanoTime() - deadline >= 0) return 0;
                        List<RetentionEvidence> links = retentionEvidence(identity);
                        if (links.size() > TERMINAL_RETENTION_BATCH_SIZE) return 0;
                        for (RetentionEvidence link : links) {
                            if (!component.contains(link.operation()) || !component.contains(link.effect())
                                    || link.updated() >= cutoffEpochMillis || !isClosedEvidence(link)
                                    || attempts.get(link.operation()) < link.operationAttempt()
                                    || attempts.get(link.effect()) < link.effectAttempt()) return 0;
                            if (queryBudget[0] < 2 || System.nanoTime() - deadline >= 0) return 0;
                            queryBudget[0] -= 2;
                            if (!hasSuccessfulTerminalEvent(link.operation(), link.operationAttempt())
                                    || !hasSuccessfulTerminalEvent(link.effect(), link.effectAttempt())) return 0;
                        }
                    }
                    if (queryBudget[0] < 3 || System.nanoTime() - deadline >= 0) return 0;
                    queryBudget[0] -= 3;
                    String placeholders = String.join(",", java.util.Collections.nCopies(component.size(), "?"));
                    Object[] keys = component.toArray();
                    Object[] evidenceKeys = java.util.Arrays.copyOf(keys, keys.length * 2);
                    System.arraycopy(keys, 0, evidenceKeys, keys.length, keys.length);
                    jdbc.update("DELETE FROM agent_action_effect_observation WHERE receipt_key_digest IN ("
                            + placeholders + ") OR effect_key_digest IN (" + placeholders + ")", evidenceKeys);
                    jdbc.update("DELETE FROM agent_action_receipt_event WHERE receipt_key_digest IN (" + placeholders + ")", keys);
                    Object[] deleteArguments = java.util.Arrays.copyOf(keys, keys.length + 1);
                    deleteArguments[keys.length] = cutoffEpochMillis;
                    int deleted = jdbc.update("DELETE FROM agent_action_receipt WHERE key_digest IN (" + placeholders + ")"
                                    + " AND timestamp_ms < ? AND execution_status IN ('SUCCEEDED','FAILED','TIMEOUT','CANCELLED')",
                            deleteArguments);
                    if (deleted != component.size()) throw new IllegalStateException("ACTION_JOURNAL_RETENTION_CAS_FAILED");
                    return deleted;
                });
                removed = Math.addExact(removed, Objects.requireNonNull(count));
        }
        if (page.size() < TERMINAL_RETENTION_MAX_CANDIDATES) retentionCursor = "";
        return removed;
    }

    private static ActionJournalKey reviewKey(java.sql.ResultSet row) throws java.sql.SQLException {
        // The review DTO receives receipt/session hashes from ActionJournalEntry;
        // this synthetic key exists only to satisfy the journal entry model.
        return new ActionJournalKey("receipt:" + row.getString("key_digest"), "opaque", "opaque", "opaque");
    }

    private Optional<ActionJournalEntry> find(ActionJournalKey key) {
        return jdbc.query("SELECT " + COLUMNS + " FROM agent_action_receipt WHERE key_digest=?",
                (row, index) -> read(key, row), keyDigest(key)).stream().findFirst();
    }

    /** At most one more than the allowed component size, so excess evidence fails closed. */
    private List<RetentionEvidence> retentionEvidence(String identity) {
        return jdbc.query("SELECT receipt_key_digest,operation_attempt,effect_key_digest,effect_attempt,"
                        + "scope_digest,intent_digest,observation_nonce,observer_id,authority,outcome,reason_code,"
                        + "dispatched_flag,pre_snapshot_json,pre_snapshot_digest,post_snapshot_json,created_ms,updated_ms"
                        + " FROM agent_action_effect_observation WHERE receipt_key_digest=? OR effect_key_digest=? LIMIT "
                        + (TERMINAL_RETENTION_BATCH_SIZE + 1),
                (row, index) -> new RetentionEvidence(row.getString(1), row.getInt(2), row.getString(3), row.getInt(4),
                        row.getString(5), row.getString(6), row.getString(7), row.getString(8), row.getString(9),
                        row.getString(10), row.getString(11), row.getBoolean(12), row.getString(13), row.getString(14),
                        row.getString(15), row.getLong(16), row.getLong(17)), identity, identity);
    }

    /** The exact observation attempt must have one unambiguous successful terminal event. */
    private boolean hasSuccessfulTerminalEvent(String identity, int attempt) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT CASE WHEN COUNT(*)=1 AND"
                        + " SUM(CASE WHEN event_source='TERMINAL_APPEND' AND from_status='RUNNING'"
                        + " AND to_status='SUCCEEDED' AND error_code NOT IN (?,?) THEN 1 ELSE 0 END)=1"
                        + " THEN TRUE ELSE FALSE END FROM agent_action_receipt_event"
                        + " WHERE receipt_key_digest=? AND attempt=?"
                        + " AND event_source IN ('TERMINAL_APPEND','HUMAN_RECONCILE')",
                Boolean.class, ActionJournal.EFFECT_RETRY_NO_DISPATCH,
                ActionJournal.EFFECT_RETRY_VERIFIED_SANDBOX, identity, attempt));
    }

    /** Only a complete, bound and authoritative applied observation is safe to age out. */
    private static boolean isClosedEvidence(RetentionEvidence item) {
        if (item == null || !isSha256(item.operation()) || !isSha256(item.effect())
                || item.operation().equals(item.effect()) || item.operationAttempt() < 1 || item.effectAttempt() < 1
                || !isSha256(item.scope()) || !isSha256(item.intent()) || !isSha256(item.nonce())
                || !isSha256(item.observer()) || !"AUTHORITATIVE".equals(item.authority())
                || !"APPLIED".equals(item.outcome()) || !"EXPECTED_POSTCONDITION_OBSERVED".equals(item.reason())
                || !item.dispatched() || item.pre() == null || item.post() == null
                || item.pre().length() > 65_536 || item.post().length() > 65_536
                || !isSha256(item.preDigest()) || !hashText(item.pre()).equals(item.preDigest())
                || item.created() < 0 || item.updated() < item.created()) return false;
        try {
            PersistedEffectSnapshot before = JSON.readerFor(PersistedEffectSnapshot.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(item.pre());
            PersistedEffectSnapshot after = JSON.readerFor(PersistedEffectSnapshot.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(item.post());
            return validRetentionSnapshot(before, item) && validRetentionSnapshot(after, item)
                    && before.ownerDigest().equals(after.ownerDigest())
                    && before.workspaceIdentity().equals(after.workspaceIdentity())
                    && before.targetIdentity().equals(after.targetIdentity())
                    && before.pathIdentity().equals(after.pathIdentity())
                    && after.capturedAtMonotonicNanos() > before.capturedAtMonotonicNanos()
                    && (before.exists() != after.exists()
                        || !before.fileIdentityDigest().equals(after.fileIdentityDigest())
                        || before.sizeBytes() != after.sizeBytes()
                        || before.modifiedAtMillis() != after.modifiedAtMillis()
                        || !before.contentSha256().equals(after.contentSha256()));
        } catch (Exception malformed) { return false; }
    }

    private static boolean validRetentionSnapshot(PersistedEffectSnapshot snapshot, RetentionEvidence item) {
        if (snapshot == null || !snapshot.authoritative() || !"".equals(snapshot.failureCode())
                || !item.observer().equals(snapshot.observerId()) || !item.intent().equals(snapshot.intentDigest())
                || !item.nonce().equals(snapshot.observationNonce()) || !isSha256(snapshot.ownerDigest())
                || !isSha256(snapshot.workspaceIdentity()) || !isSha256(snapshot.targetIdentity())
                || !isSha256(snapshot.pathIdentity()) || snapshot.sizeBytes() < 0) return false;
        return snapshot.exists()
                ? isSha256(snapshot.fileIdentityDigest()) && isSha256(snapshot.contentSha256())
                : "".equals(snapshot.fileIdentityDigest()) && "".equals(snapshot.contentSha256())
                    && snapshot.sizeBytes() == 0 && snapshot.modifiedAtMillis() == 0;
    }

    private static boolean isSha256(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private record RetentionEvidence(String operation, int operationAttempt, String effect, int effectAttempt,
                                     String scope, String intent, String nonce, String observer, String authority,
                                     String outcome, String reason, boolean dispatched, String pre, String preDigest,
                                     String post, long created, long updated) { }

    private void requireRunningAttempt(ActionJournalKey key, int attempt) {
        ActionJournalEntry current = jdbc.query("SELECT " + COLUMNS
                        + " FROM agent_action_receipt WHERE key_digest=? FOR UPDATE",
                (row, index) -> read(key, row), keyDigest(key)).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("ACTION_JOURNAL_CLAIM_REQUIRED"));
        if (current.status() != ActionExecutionStatus.RUNNING || current.attempt() != attempt) {
            throw new IllegalStateException("ACTION_JOURNAL_STALE_OUTCOME");
        }
    }

    private static String encodeSnapshot(EffectObserver.Snapshot snapshot) {
        if (snapshot == null) return null;
        PersistedEffectSnapshot safe = new PersistedEffectSnapshot(hashText(snapshot.observerId()), hashText(snapshot.ownerId()),
                snapshot.intentDigest(), hashText(snapshot.observationNonce()), snapshot.workspaceIdentity(),
                snapshot.targetIdentity(), snapshot.pathIdentity(), snapshot.authoritative(), snapshot.exists(),
                snapshot.fileIdentity().isEmpty() ? "" : hashText(snapshot.fileIdentity()), snapshot.sizeBytes(),
                snapshot.modifiedAtMillis(), snapshot.contentSha256(), safeObservationFailure(snapshot.failureCode()),
                snapshot.capturedAtMonotonicNanos());
        try {
            return JSON.writeValueAsString(safe);
        } catch (Exception failure) {
            throw new IllegalStateException("ACTION_JOURNAL_EFFECT_SNAPSHOT_ENCODING_FAILED");
        }
    }

    private record PersistedEffectSnapshot(String observerId, String ownerDigest, String intentDigest,
                                          String observationNonce, String workspaceIdentity,
                                          String targetIdentity, String pathIdentity, boolean authoritative,
                                          boolean exists, String fileIdentityDigest, long sizeBytes,
                                          long modifiedAtMillis, String contentSha256, String failureCode,
                                          long capturedAtMonotonicNanos) { }

    private static String safeObservationFailure(String value) {
        return OBSERVATION_CODES.contains(value) ? value : "UNCLASSIFIED";
    }

    private static String hashText(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Objects.requireNonNullElse(value, "").getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("ACTION_JOURNAL_HASH_UNAVAILABLE", impossible);
        }
    }

    private void insert(ActionJournalEntry entry) {
        jdbc.update("INSERT INTO agent_action_receipt (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?)",
                keyDigest(entry.key()), entry.toolName(), entry.argumentsHash(), entry.status().name(),
                entry.attempt(), entry.timestampEpochMillis(), safeCode(entry.errorCode()),
                safeDiagnostic(entry), safeDigest(entry.resultDigest()), sessionIdHash(entry.key().sessionId()));
    }

    private void appendEvent(ActionJournalEntry entry, ActionExecutionStatus from,
                             ActionExecutionStatus to, ActionJournalEvent.Source source,
                             String errorCode, String resultDigest) {
        appendEvent(keyDigest(entry.key()), entry.attempt(), entry.timestampEpochMillis(),
                from, to, source, errorCode, resultDigest);
    }

    private void appendEvent(String receiptDigest, int attempt, long timestampEpochMillis,
                             ActionExecutionStatus from, ActionExecutionStatus to,
                             ActionJournalEvent.Source source, String errorCode, String resultDigest) {
        jdbc.update("INSERT INTO agent_action_receipt_event"
                        + " (receipt_key_digest,attempt,from_status,to_status,event_source,error_code,result_digest,timestamp_ms)"
                        + " VALUES (?,?,?,?,?,?,?,?)",
                receiptDigest, attempt, from == null ? null : from.name(), to.name(),
                source.name(), safeCode(Objects.requireNonNullElse(errorCode, "")),
                safeDigest(Objects.requireNonNullElse(resultDigest, "")), timestampEpochMillis);
    }

    private static ActionJournalEvent readEvent(java.sql.ResultSet row) throws java.sql.SQLException {
        String from = row.getString("from_status");
        return new ActionJournalEvent(row.getLong("event_id"), row.getString("receipt_key_digest"),
                row.getInt("attempt"), from == null ? null : ActionExecutionStatus.valueOf(from),
                ActionExecutionStatus.valueOf(row.getString("to_status")),
                ActionJournalEvent.Source.valueOf(row.getString("event_source")),
                row.getString("error_code"), row.getString("result_digest"), row.getLong("timestamp_ms"));
    }

    private static String normalizeReceiptId(String receiptId) {
        if (receiptId == null || !receiptId.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("invalid action receipt id");
        }
        return receiptId.toLowerCase(Locale.ROOT);
    }

    private int replace(ActionJournalEntry previous, ActionJournalEntry next) {
        return jdbc.update("UPDATE agent_action_receipt SET execution_status=?,attempt=?,timestamp_ms=?,"
                        + "error_code=?,diagnostic_message=?,result_digest=? WHERE key_digest=?"
                        + " AND execution_status=? AND attempt=? AND tool_name=? AND arguments_hash=?",
                next.status().name(), next.attempt(), next.timestampEpochMillis(), safeCode(next.errorCode()),
                safeDiagnostic(next), safeDigest(next.resultDigest()), keyDigest(previous.key()),
                previous.status().name(), previous.attempt(), previous.toolName(), previous.argumentsHash());
    }

    private static boolean sameAction(ActionJournalEntry entry, String tool, String hash) {
        return entry.toolName().equals(tool) && entry.argumentsHash().equals(hash);
    }

    private static ActionJournalEntry running(ActionJournalKey key, String tool, String hash, int attempt) {
        return new ActionJournalEntry(key, tool, hash, ActionExecutionStatus.RUNNING, attempt,
                System.currentTimeMillis(), "", "", "");
    }

    private static ActionJournalEntry read(ActionJournalKey key, java.sql.ResultSet row) throws java.sql.SQLException {
        return new ActionJournalEntry(key, row.getString("tool_name"), row.getString("arguments_hash"),
                ActionExecutionStatus.valueOf(row.getString("execution_status")), row.getInt("attempt"),
                row.getLong("timestamp_ms"), row.getString("error_code"),
                row.getString("diagnostic_message"), row.getString("result_digest"),
                row.getString("key_digest"), row.getString("session_id_hash"));
    }

    private static String sessionIdHash(String sessionId) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(sessionId.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("ACTION_JOURNAL_HASH_UNAVAILABLE", impossible);
        }
    }

    private static String safeCode(String code) { return code.matches("[A-Z0-9_]{0,64}") ? code : "UNCLASSIFIED"; }
    private static String safeDigest(String digest) { return digest.matches("[a-f0-9]{64}") ? digest : ""; }
    private static String safeDiagnostic(ActionJournalEntry entry) {
        // Tool messages may include provider bodies, user data or credentials.
        // Store only a fixed recovery hint; request/trace storage owns diagnostics.
        return entry.status() == ActionExecutionStatus.UNKNOWN ? "工具结果待核验，禁止自动重试" : "";
    }

    private static String keyDigest(ActionJournalKey key) {
        try {
            // Length prefixes prevent separator ambiguity without retaining the
            // original session/node/idempotency keys in the database.
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : List.of(key.sessionId(), key.planVersion(), key.nodeId(), key.idempotencyKey())) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("ACTION_JOURNAL_HASH_UNAVAILABLE", impossible);
        }
    }
}
