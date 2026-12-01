package com.miniagent.agent.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.common.io.AgentDataPaths;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Legacy single-process JSONL journal, also used by isolated tool probes.
 * Production uses the shared database journal. Hold an OS lock for the complete
 * process lifetime so a second reader cannot reset an active RUNNING action.
 */
@Slf4j
public class FileActionJournal implements ActionJournal, AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path journalFile;
    private final Map<ActionJournalKey, ActionJournalEntry> latest = new ConcurrentHashMap<>();
    private final Map<String, SandboxOperationCorrelation> sandboxCorrelations = new ConcurrentHashMap<>();
    private final Path correlationFile;
    private FileChannel lockChannel;
    private FileLock processLock;

    public FileActionJournal(AgentDataPaths dataPaths) {
        this.journalFile = dataPaths.root().resolve("executor").resolve("action-journal.jsonl");
        this.correlationFile = dataPaths.root().resolve("executor").resolve("sandbox-correlations.jsonl");
    }

    @PostConstruct
    synchronized void initialize() {
        try {
            if (processLock != null && processLock.isValid()) return;
            Files.createDirectories(journalFile.getParent());
            lockChannel = FileChannel.open(journalFile.resolveSibling("action-journal.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            processLock = lockChannel.tryLock();
            if (processLock == null) throw new IllegalStateException("ACTION_JOURNAL_ALREADY_OPEN");
            if (Files.exists(correlationFile)) {
                for (String line : Files.readAllLines(correlationFile, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) {
                        SandboxOperationCorrelation correlation = JSON.readValue(line, SandboxOperationCorrelation.class);
                        String key = correlation.effectReceiptId() + ":" + correlation.effectAttempt();
                        SandboxOperationCorrelation previous = sandboxCorrelations.putIfAbsent(key, correlation);
                        if (previous != null && !previous.equals(correlation))
                            throw new IllegalStateException("SANDBOX_CORRELATION_CONFLICT");
                    }
                }
            }
            if (Files.exists(journalFile)) {
                for (String line : Files.readAllLines(journalFile, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) {
                        continue;
                    }
                    var tree = JSON.readTree(line);
                    if (tree.has("sandboxSettlementVersion")) {
                        SandboxSettlement settlement = JSON.treeToValue(tree, SandboxSettlement.class);
                        var operation = latest.get(settlement.operation().key());
                        var effect = latest.get(settlement.effect().key());
                        var correlation = settlement.correlation();
                        if (settlement.sandboxSettlementVersion() != 1 || correlation == null
                                || !correlation.equals(sandboxCorrelations.get(correlation.effectReceiptId() + ":" + correlation.effectAttempt()))
                                || operation == null || effect == null
                                || operation.status() != ActionExecutionStatus.UNKNOWN || effect.status() != ActionExecutionStatus.UNKNOWN
                                || operation.attempt() != correlation.operationAttempt() || effect.attempt() != correlation.effectAttempt()
                                || !SandboxOperationCorrelation.receiptId(operation.key()).equals(correlation.operationReceiptId())
                                || !SandboxOperationCorrelation.receiptId(effect.key()).equals(correlation.effectReceiptId())
                                || !sameSettlementAttempt(operation, settlement.operation(), correlation.operationArgumentsHash())
                                || !sameSettlementAttempt(effect, settlement.effect(), correlation.effectArgumentsHash())
                                || settlement.operation().status() != settlement.effect().status()
                                || !(settlement.operation().status() == ActionExecutionStatus.SUCCEEDED
                                    || settlement.operation().status() == ActionExecutionStatus.FAILED)
                                || !settlement.operation().resultDigest().matches("[a-f0-9]{64}")
                                || !settlement.operation().resultDigest().equals(settlement.effect().resultDigest()))
                            throw new IllegalStateException("SANDBOX_SETTLEMENT_VERSION_INVALID");
                        latest.put(settlement.operation().key(), settlement.operation());
                        latest.put(settlement.effect().key(), settlement.effect());
                    } else {
                        ActionJournalEntry entry = JSON.treeToValue(tree, ActionJournalEntry.class);
                        latest.put(entry.key(), entry);
                    }
                }
            }
            for (ActionJournalEntry entry : latest.values().stream()
                    .filter(e -> e.status() == ActionExecutionStatus.RUNNING).toList()) {
                append(new ActionJournalEntry(entry.key(), entry.toolName(), entry.argumentsHash(),
                        ActionExecutionStatus.UNKNOWN, entry.attempt(), System.currentTimeMillis(),
                        "OUTCOME_UNKNOWN", "进程在工具终态前退出；需人工核验", ""));
            }
        } catch (Exception e) {
            close();
            throw new IllegalStateException("无法初始化 Action Journal: " + journalFile, e);
        }
    }

    @Override
    public synchronized Claim claim(ActionJournalKey key, String toolName, String argumentsHash, boolean allowRetry) {
        return claim(key, toolName, argumentsHash, allowRetry, false);
    }

    @Override
    public synchronized Claim claimEffect(ActionJournalKey key, String toolName, String argumentsHash) {
        return claim(key, toolName, argumentsHash, true, true);
    }

    private Claim claim(ActionJournalKey key, String toolName, String argumentsHash,
                        boolean allowRetry, boolean confirmedEffect) {
        requireOpen();
        ActionJournalEntry previous = latest.get(key);
        boolean retryable = previous != null && (confirmedEffect
                ? ActionJournal.permitsEffectRetry(previous)
                : allowRetry && (previous.status() == ActionExecutionStatus.FAILED
                || previous.status() == ActionExecutionStatus.TIMEOUT));
        if (previous != null && (!previous.toolName().equals(toolName)
                || !previous.argumentsHash().equals(argumentsHash) || !retryable))
            return new Claim(false, previous);
        int attempt = previous == null ? 1 : Math.addExact(previous.attempt(), 1);
        if (previous == null) append(new ActionJournalEntry(key, toolName, argumentsHash,
                ActionExecutionStatus.PLANNED, 0, System.currentTimeMillis(), "", "", ""));
        append(new ActionJournalEntry(key, toolName, argumentsHash,
                ActionExecutionStatus.READY, attempt, System.currentTimeMillis(), "", "", ""), confirmedEffect);
        ActionJournalEntry running = new ActionJournalEntry(key, toolName, argumentsHash,
                ActionExecutionStatus.RUNNING, attempt, System.currentTimeMillis(), "", "", "");
        append(running);
        return new Claim(true, running);
    }

    @Override
    public synchronized void append(ActionJournalEntry entry) {
        append(entry, false);
    }

    private void append(ActionJournalEntry entry, boolean confirmedEffect) {
        requireOpen();
        ActionJournalEntry previous = latest.get(entry.key());
        if (previous == null && entry.status() != ActionExecutionStatus.PLANNED) {
            throw new IllegalStateException("Action Journal 首状态必须是 PLANNED: " + entry.key());
        }
        boolean repeatConfirmed = confirmedEffect && previous != null && previous.status().terminal()
                && previous.status() != ActionExecutionStatus.UNKNOWN && entry.status() == ActionExecutionStatus.READY;
        if (previous != null && !repeatConfirmed && !previous.status().canTransitionTo(entry.status())) {
            throw new IllegalStateException("非法执行状态迁移: " + previous.status() + " -> " + entry.status());
        }
        if (previous != null && (!previous.toolName().equals(entry.toolName())
                || !previous.argumentsHash().equals(entry.argumentsHash())
                || entry.attempt() != (entry.status() == ActionExecutionStatus.READY
                ? Math.addExact(previous.attempt(), 1) : previous.attempt())))
            throw new IllegalStateException("ACTION_JOURNAL_STALE_OUTCOME");
        try {
            byte[] serialized = (JSON.writeValueAsString(entry) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
            try (FileChannel output = FileChannel.open(journalFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND)) {
                ByteBuffer buffer = ByteBuffer.wrap(serialized);
                while (buffer.hasRemaining()) output.write(buffer);
                output.force(true);
            }
            latest.put(entry.key(), entry);
        } catch (Exception e) {
            throw new IllegalStateException("写入 Action Journal 失败: " + journalFile, e);
        }
    }

    @Override public Optional<ActionJournalEntry> latest(ActionJournalKey key) { return Optional.ofNullable(latest.get(key)); }

    @Override public synchronized void bindSandboxOperation(SandboxOperationCorrelation correlation) {
        requireOpen(); correlation.requireDispatchInvocation();
        ActionJournalEntry operation = latest.values().stream().filter(entry ->
                SandboxOperationCorrelation.receiptId(entry.key()).equals(correlation.operationReceiptId())
                        && entry.attempt() == correlation.operationAttempt()).findFirst().orElseThrow(
                        () -> new IllegalStateException("SANDBOX_CORRELATION_OPERATION_MISSING"));
        ActionJournalEntry effect = latest.values().stream().filter(entry ->
                SandboxOperationCorrelation.receiptId(entry.key()).equals(correlation.effectReceiptId())
                        && entry.attempt() == correlation.effectAttempt()).findFirst().orElseThrow(
                        () -> new IllegalStateException("SANDBOX_CORRELATION_EFFECT_MISSING"));
        if (operation.status() != ActionExecutionStatus.RUNNING || effect.status() != ActionExecutionStatus.RUNNING
                || !"sandbox_exec".equals(operation.toolName()) || !"sandbox_exec".equals(effect.toolName())
                || !operation.argumentsHash().equals(correlation.operationArgumentsHash())
                || !effect.argumentsHash().equals(correlation.effectArgumentsHash())
                || !com.miniagent.agent.sandbox.managed.SandboxValidationContext.actionId(operation.key().sessionId(),
                operation.key().planVersion(), operation.key().nodeId(), operation.key().idempotencyKey(),
                operation.attempt()).equals(correlation.identity().idempotencyKey()))
            throw new IllegalStateException("SANDBOX_CORRELATION_ATTEMPT_NOT_RUNNING");
        String key = correlation.effectReceiptId() + ":" + correlation.effectAttempt();
        SandboxOperationCorrelation previous = sandboxCorrelations.get(key);
        if (previous != null && !previous.equals(correlation)) throw new IllegalStateException("SANDBOX_CORRELATION_CONFLICT");
        if (sandboxCorrelations.values().stream().anyMatch(old -> !old.equals(correlation)
                && (old.operationReceiptId().equals(correlation.operationReceiptId())
                    && old.operationAttempt() == correlation.operationAttempt()
                    || old.identity().equals(correlation.identity()))))
            throw new IllegalStateException("SANDBOX_CORRELATION_CONFLICT");
        if (previous == null) {
            try {
                Files.createDirectories(correlationFile.getParent());
                durableLine(correlationFile, correlation);
                sandboxCorrelations.put(key, correlation);
            } catch (Exception failure) { throw new IllegalStateException("SANDBOX_CORRELATION_PERSISTENCE_FAILED"); }
        }
    }

    @Override public Optional<SandboxOperationCorrelation> sandboxOperation(ActionJournalKey effect, int effectAttempt) {
        return sandboxOperationByReceipt(SandboxOperationCorrelation.receiptId(effect), effectAttempt);
    }

    @Override public Optional<SandboxOperationCorrelation> sandboxOperationByReceipt(String effectReceiptId, int effectAttempt) {
        requireOpen();
        if (effectReceiptId == null || !effectReceiptId.matches("[a-f0-9]{64}") || effectAttempt < 1)
            throw new IllegalArgumentException("SANDBOX_CORRELATION_LOOKUP_INVALID");
        var correlation = sandboxCorrelations.get(effectReceiptId + ":" + effectAttempt);
        if (correlation != null) correlation.requireCurrentScope();
        return Optional.ofNullable(correlation);
    }

    @Override public synchronized void resolveManagedSandboxOutcome(SandboxOperationResolution resolution) {
        requireOpen(); resolution.requireCurrentScope();
        SandboxOperationCorrelation correlation = resolution.correlation();
        SandboxOperationCorrelation persisted = sandboxCorrelations.get(correlation.effectReceiptId() + ":" + correlation.effectAttempt());
        if (persisted == null || !persisted.equals(correlation)) throw new IllegalStateException("SANDBOX_CORRELATION_NOT_FOUND");
        ActionJournalEntry operation = latest.values().stream().filter(entry ->
                SandboxOperationCorrelation.receiptId(entry.key()).equals(correlation.operationReceiptId())
                        && entry.attempt() == correlation.operationAttempt()).findFirst().orElseThrow();
        ActionJournalEntry effect = latest.values().stream().filter(entry ->
                SandboxOperationCorrelation.receiptId(entry.key()).equals(correlation.effectReceiptId())
                        && entry.attempt() == correlation.effectAttempt()).findFirst().orElseThrow();
        String digest = resolution.proofDigest();
        if (operation.status() == resolution.status() && effect.status() == resolution.status()
                && operation.resultDigest().equals(digest) && effect.resultDigest().equals(digest)) return;
        if (operation.status() != ActionExecutionStatus.UNKNOWN || effect.status() != ActionExecutionStatus.UNKNOWN)
            throw new IllegalStateException("SANDBOX_CORRELATION_OUTCOME_NOT_UNKNOWN");
        String error = resolution.status() == ActionExecutionStatus.SUCCEEDED ? "" : EFFECT_RETRY_VERIFIED_SANDBOX;
        var operationTerminal = new ActionJournalEntry(operation.key(), operation.toolName(), operation.argumentsHash(),
                resolution.status(), operation.attempt(), System.currentTimeMillis(), error, "", digest);
        var effectTerminal = new ActionJournalEntry(effect.key(), effect.toolName(), effect.argumentsHash(),
                resolution.status(), effect.attempt(), System.currentTimeMillis(), error, "", digest);
        try {
            durableLine(journalFile, new SandboxSettlement(1, correlation, operationTerminal, effectTerminal));
            latest.put(operation.key(), operationTerminal); latest.put(effect.key(), effectTerminal);
        } catch (Exception failure) { throw new IllegalStateException("SANDBOX_SETTLEMENT_PERSISTENCE_FAILED"); }
    }

    private record SandboxSettlement(int sandboxSettlementVersion, SandboxOperationCorrelation correlation,
                                      ActionJournalEntry operation, ActionJournalEntry effect) { }

    private static boolean sameSettlementAttempt(ActionJournalEntry previous, ActionJournalEntry terminal, String argumentsHash) {
        return previous.key().equals(terminal.key()) && previous.attempt() == terminal.attempt()
                && "sandbox_exec".equals(previous.toolName()) && "sandbox_exec".equals(terminal.toolName())
                && previous.argumentsHash().equals(argumentsHash) && terminal.argumentsHash().equals(argumentsHash);
    }

    private static void durableLine(Path file, Object value) throws Exception {
        byte[] bytes = (JSON.writeValueAsString(value) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
        try (FileChannel output = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                if (output.write(buffer) <= 0) throw new IllegalStateException("ACTION_JOURNAL_WRITE_NO_PROGRESS");
            }
            output.force(true);
        }
    }
    @Override public List<ActionJournalEntry> unresolved() {
        return latest.values().stream().filter(FileActionJournal::isUnresolved)
                .sorted(Comparator.comparingLong(ActionJournalEntry::timestampEpochMillis)).toList();
    }

    @Override public List<ActionJournalEntry> unresolved(int limit) {
        int bounded = Math.max(1, Math.min(500, limit));
        return latest.values().stream().filter(FileActionJournal::isUnresolved)
                .sorted(Comparator.comparingLong(ActionJournalEntry::timestampEpochMillis))
                .limit(bounded).toList();
    }

    @Override public List<ActionJournalEntry> unresolved(int limit, int offset) {
        int boundedLimit = Math.max(1, Math.min(500, limit));
        int boundedOffset = Math.max(0, Math.min(1_000_000, offset));
        return latest.values().stream().filter(FileActionJournal::isUnresolved)
                .sorted(Comparator.comparingLong(ActionJournalEntry::timestampEpochMillis))
                .skip(boundedOffset).limit(boundedLimit).toList();
    }

    private static boolean isUnresolved(ActionJournalEntry entry) {
        return entry.status() == ActionExecutionStatus.RUNNING || entry.status() == ActionExecutionStatus.UNKNOWN;
    }

    private void requireOpen() {
        if (processLock == null || !processLock.isValid()) throw new IllegalStateException("ACTION_JOURNAL_NOT_OPEN");
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        try { if (processLock != null) processLock.release(); } catch (Exception ignored) { }
        try { if (lockChannel != null) lockChannel.close(); } catch (Exception ignored) { }
        processLock = null;
        lockChannel = null;
    }
}
