package com.miniagent.agent.planner;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Recovery allowances stored in the same CAS snapshot as their graph changes.
 * A background wake preserves its round; only a trusted new user request may rotate it.
 * Within a round, unrelated obligations have independent stagnation allowances. Only
 * accepted progress on the original frozen contracts refreshes those allowances.
 * Graph generation ({@code StateSnapshot.recoveryCount}) is deliberately not a budget.
 */
public final class RecoveryBudget {
    public static final String ROUND_ID = "recoveryRoundId";
    public static final String EXHAUSTED_REASON = "RECOVERY_BUDGET_EXHAUSTED";
    static final String SCHEMA_VERSION = "recoveryBudgetSchemaVersion";
    static final String CLASS_PREFIX = "recovery.";
    static final String LEGACY_TOTAL = "legacyRecoveryCountTotal";
    static final String SCOPED_RECOVERY = "scopedRecovery";
    private static final int CURRENT_SCHEMA = 2;
    private static final com.fasterxml.jackson.databind.ObjectMapper HASH_MAPPER = PlannerStateJson.MAPPER.copy()
            .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final ThreadLocal<RoundRequest> CURRENT_ROUND = new ThreadLocal<>();

    private record RoundRequest(String roundId, boolean newUserRequest) { }

    private RecoveryBudget() { }

    public static Scope bindRound(String roundId, boolean newUserRequest) {
        if (roundId == null || roundId.isBlank()) throw new IllegalArgumentException("recovery roundId required");
        RoundRequest previous = CURRENT_ROUND.get();
        CURRENT_ROUND.set(new RoundRequest(roundId, newUserRequest));
        return new Scope(previous);
    }

    public static final class Scope implements AutoCloseable {
        private final RoundRequest previous;
        private boolean closed;
        private Scope(RoundRequest previous) { this.previous = previous; }
        @Override public void close() {
            if (closed) return;
            closed = true;
            if (previous == null) CURRENT_ROUND.remove(); else CURRENT_ROUND.set(previous);
        }
    }

    /** Normalize old data without inventing extra audit recoveries or granting a new allowance. */
    public static Map<String, Object> prepare(StateSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        Map<String, Object> execution = new LinkedHashMap<>(snapshot.execution());
        String storedId = Objects.toString(execution.get(ROUND_ID), "");
        RoundRequest requested = CURRENT_ROUND.get();
        if (requested != null && !requested.newUserRequest() && !storedId.isBlank()
                && !storedId.equals(requested.roundId()))
            throw new IllegalStateException("background wake cannot change recovery round");
        if (storedId.isBlank()) {
            // Legacy snapshots retain their already-used allowance. A trusted user round
            // can rotate it below; repeated automatic wakes cannot repeatedly migrate it.
            execution.put(ROUND_ID, "legacy:" + Objects.toString(snapshot.executionId(), snapshot.sessionId()));
            storedId = execution.get(ROUND_ID).toString();
        }
        if (counter(execution.get(SCHEMA_VERSION)) < 1) {
            if (execution.containsKey(PlannerStateStore.EXECUTION_RECOVERY_COUNT_TOTAL))
                execution.putIfAbsent(LEGACY_TOTAL, execution.get(PlannerStateStore.EXECUTION_RECOVERY_COUNT_TOTAL));
            // The old total may contain a known double-add. Preserve it verbatim as legacy
            // audit rather than attempting to guess history. New accounting adds exactly once.
            execution.putIfAbsent(PlannerStateStore.EXECUTION_RECOVERY_COUNT_TOTAL,
                    Math.max(0, snapshot.recoveryCount()));
            // An old snapshot without a round counter must not gain a free automatic
            // allowance merely by loading it. A trusted new user round resets below.
            execution.putIfAbsent(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT,
                    Math.max(0, snapshot.recoveryCount()));
        }
        if (requested != null && requested.newUserRequest() && !storedId.equals(requested.roundId())) {
            execution.put(ROUND_ID, requested.roundId());
            execution.put(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT, 0);
            for (FailureClass failureClass : FailureClass.values()) execution.remove(CLASS_PREFIX + failureClass.name());
            ScopedState scoped = scopedState(snapshot, execution);
            execution.put(SCOPED_RECOVERY, encode(new ScopedState(scoped.frozen(),
                    accepted(snapshot, scoped), Map.of(), Map.of())));
            // Preserve the blocked round receipt until the user wait is consumed, even
            // if round normalization happens before consumeHumanWait on another path.
        }
        execution.putIfAbsent(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT, 0);
        if (!execution.containsKey(SCOPED_RECOVERY)) execution.put(SCOPED_RECOVERY, encode(scopedState(snapshot, execution)));
        if (counter(execution.get(SCHEMA_VERSION)) < CURRENT_SCHEMA) execution.put(SCHEMA_VERSION, CURRENT_SCHEMA);
        return execution;
    }

    static boolean isNewUserRound(StateSnapshot snapshot) {
        RoundRequest requested = CURRENT_ROUND.get();
        if (requested == null || !requested.newUserRequest()) return false;
        Object blocked = snapshot.execution().get("recoveryBudgetBlocked");
        String blockedRound = blocked instanceof Map<?, ?> metadata
                ? Objects.toString(metadata.get("roundId"), "")
                : Objects.toString(snapshot.execution().get(ROUND_ID), "");
        return !requested.roundId().equals(blockedRound);
    }

    static int roundUsed(StateSnapshot snapshot) {
        return counter(prepare(snapshot).get(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT));
    }

    static int classUsed(StateSnapshot snapshot, FailureClass failureClass) {
        return counter(prepare(snapshot).get(CLASS_PREFIX + failureClass.name()));
    }

    /** A node's generated identity, read receipts, and model claims do not grant a new allowance. */
    static int classUsed(StateSnapshot snapshot, TaskNode node, FailureDiagnosis failure) {
        ScopedState state = scopedState(snapshot, prepare(snapshot));
        return scopedUsed(state, scopeKey(state, node, failure), failure.failureClass(), accepted(snapshot, state));
    }

    static boolean available(StateSnapshot snapshot, TaskNode node, FailureDiagnosis failure,
                             int maxRound, int maxClass, boolean reservedExplicitResume) {
        Map<String, Object> execution = prepare(snapshot);
        ScopedState state = scopedState(snapshot, execution);
        int used = scopedUsed(state, scopeKey(state, node, failure), failure.failureClass(), accepted(snapshot, state));
        return reservedExplicitResume || available(counter(execution.get(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT)),
                maxRound, used, maxClass);
    }

    static boolean available(StateSnapshot snapshot, FailureClass failureClass,
                             int maxRound, int maxClass, boolean reservedExplicitResume) {
        Map<String, Object> execution = prepare(snapshot);
        return reservedExplicitResume || available(counter(execution.get(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT)),
                maxRound, counter(execution.get(CLASS_PREFIX + failureClass.name())), maxClass);
    }

    static boolean available(int roundUsed, int maxRound, int classUsed, int maxClass) {
        // A positive request cap remains a hard resource limit; zero opts out of
        // an arbitrary task-length limit while execution deadline/call/cost caps remain.
        return (maxRound <= 0 || roundUsed < maxRound) && classUsed < Math.max(0, maxClass);
    }

    /** Persist the scope, accepted checkpoint, and cumulative audit in one caller-owned CAS. */
    static Map<String, Object> consume(StateSnapshot snapshot, TaskNode node, FailureDiagnosis failure,
                                       int maxRound, int maxClass, boolean reservedExplicitResume) {
        Map<String, Object> execution = prepare(snapshot);
        ScopedState state = scopedState(snapshot, execution);
        String key = scopeKey(state, node, failure);
        Set<String> accepted = accepted(snapshot, state);
        int round = counter(execution.get(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT));
        int used = scopedUsed(state, key, failure.failureClass(), accepted);
        if (!reservedExplicitResume && !available(round, maxRound, used, maxClass))
            throw new Exhausted(round, used);
        Map<String, ScopedCount> counts = new LinkedHashMap<>(state.counts());
        counts.put(key, new ScopedCount(increment(used), accepted));
        execution.put(SCOPED_RECOVERY, encode(new ScopedState(state.frozen(), accepted, counts, state.legacy())));
        incrementAudit(execution, failure.failureClass(), round);
        return execution;
    }

    /** Caller commits the returned map together with the exact graph transition, once. */
    static Map<String, Object> consume(StateSnapshot snapshot, FailureClass failureClass,
                                       int maxRound, int maxClass, boolean reservedExplicitResume) {
        Map<String, Object> execution = prepare(snapshot);
        int round = counter(execution.get(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT));
        int byClass = counter(execution.get(CLASS_PREFIX + failureClass.name()));
        if (!reservedExplicitResume && !available(round, maxRound, byClass, maxClass))
            throw new Exhausted(round, byClass);
        incrementAudit(execution, failureClass, round);
        return execution;
    }

    private static void incrementAudit(Map<String, Object> execution, FailureClass failureClass, int round) {
        execution.put(PlannerStateStore.EXECUTION_ROUND_RECOVERY_COUNT, increment(round));
        execution.put(CLASS_PREFIX + failureClass.name(), increment(counter(execution.get(CLASS_PREFIX + failureClass.name()))));
        execution.put(PlannerStateStore.EXECUTION_RECOVERY_COUNT_TOTAL,
                increment(counter(execution.get(PlannerStateStore.EXECUTION_RECOVERY_COUNT_TOTAL))));
    }

    private record FrozenObligation(String signature, List<String> outputs, DoneWhen doneWhen) { }
    private record ScopedCount(int used, Set<String> checkpoint) { }
    private record ScopedState(List<FrozenObligation> frozen, Set<String> accepted,
                               Map<String, ScopedCount> counts, Map<String, Integer> legacy) { }

    private static ScopedState scopedState(StateSnapshot snapshot, Map<String, Object> execution) {
        Object raw = execution.get(SCOPED_RECOVERY);
        if (raw == null) {
            Map<String, FrozenObligation> frozen = new TreeMap<>();
            for (TaskNode node : snapshot.graph().nodes()) {
                FrozenObligation obligation = obligation(node);
                frozen.putIfAbsent(obligation.signature(), obligation);
            }
            Map<String, Integer> legacy = new LinkedHashMap<>();
            for (FailureClass failureClass : FailureClass.values()) {
                int used = counter(execution.get(CLASS_PREFIX + failureClass.name()));
                if (used > 0) legacy.put(failureClass.name(), used);
            }
            ScopedState initial = new ScopedState(List.copyOf(frozen.values()), Set.of(), Map.of(), Map.copyOf(legacy));
            return new ScopedState(initial.frozen(), accepted(snapshot, initial), initial.counts(), initial.legacy());
        }
        if (!(raw instanceof Map<?, ?> state) || !Integer.valueOf(1).equals(state.get("schemaVersion"))
                || !(state.get("frozen") instanceof List<?> frozenRows)
                || !(state.get("counts") instanceof Map<?, ?> countRows)
                || !(state.get("legacy") instanceof Map<?, ?> legacyRows))
            throw invalidScopedState();
        List<FrozenObligation> frozen = new ArrayList<>();
        Set<String> signatures = new LinkedHashSet<>();
        for (Object row : frozenRows) {
            if (!(row instanceof Map<?, ?> value) || !(value.get("signature") instanceof String signature))
                throw invalidScopedState();
            List<String> outputs = strings(value.get("outputs"));
            DoneWhen doneWhen;
            try { doneWhen = PlannerStateJson.MAPPER.convertValue(value.get("doneWhen"), DoneWhen.class); }
            catch (IllegalArgumentException invalid) { throw invalidScopedState(); }
            if (doneWhen == null || !signature.equals(obligationSignature(outputs, doneWhen)) || !signatures.add(signature))
                throw invalidScopedState();
            frozen.add(new FrozenObligation(signature, outputs, doneWhen));
        }
        Set<String> accepted = Set.copyOf(strings(state.get("accepted")));
        if (!signatures.containsAll(accepted)) throw invalidScopedState();
        Map<String, ScopedCount> counts = new LinkedHashMap<>();
        for (var row : countRows.entrySet()) {
            if (!(row.getKey() instanceof String key) || !key.matches("[a-f0-9]{64}")
                    || !(row.getValue() instanceof Map<?, ?> value)) throw invalidScopedState();
            Set<String> checkpoint = Set.copyOf(strings(value.get("checkpoint")));
            if (!accepted.containsAll(checkpoint)) throw invalidScopedState();
            counts.put(key, new ScopedCount(strictCounter(value.get("used")), checkpoint));
        }
        Map<String, Integer> legacy = new LinkedHashMap<>();
        for (var row : legacyRows.entrySet()) {
            if (!(row.getKey() instanceof String key)) throw invalidScopedState();
            try { FailureClass.valueOf(key); } catch (IllegalArgumentException invalid) { throw invalidScopedState(); }
            legacy.put(key, strictCounter(row.getValue()));
        }
        return new ScopedState(List.copyOf(frozen), accepted, Map.copyOf(counts), Map.copyOf(legacy));
    }

    private static Map<String, Object> encode(ScopedState state) {
        Map<String, Object> counts = new TreeMap<>();
        state.counts().forEach((key, count) -> counts.put(key,
                Map.of("used", count.used(), "checkpoint", count.checkpoint().stream().sorted().toList())));
        return Map.of("schemaVersion", 1,
                "frozen", state.frozen().stream().map(frozen -> Map.of("signature", frozen.signature(),
                        "outputs", frozen.outputs(), "doneWhen", Map.of("type", frozen.doneWhen().type(),
                                "criteria", frozen.doneWhen().criteria(), "path", frozen.doneWhen().path(),
                                "checks", frozen.doneWhen().checks()))).toList(),
                "accepted", state.accepted().stream().sorted().toList(), "counts", counts, "legacy", state.legacy());
    }

    private static String scopeKey(ScopedState state, TaskNode node, FailureDiagnosis failure) {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(failure, "failure");
        Objects.requireNonNull(failure.failureClass(), "failureClass");
        String exact = obligation(node).signature();
        List<String> matching = state.frozen().stream().filter(frozen -> preserves(frozen, node))
                .map(FrozenObligation::signature).toList();
        // Recovery may strengthen a verifier with more outputs/checks. It still
        // spends the original obligation's allowance. Auxiliary or ambiguous
        // nodes share a fallback instead of inventing unlimited new scopes.
        String stable = matching.contains(exact) ? exact : matching.size() == 1 ? matching.getFirst() : "unfrozen";
        return digest(Map.of("obligation", stable, "class", failure.failureClass().name(), "kind", failure.kind().name()));
    }

    private static int scopedUsed(ScopedState state, String key, FailureClass failureClass, Set<String> accepted) {
        ScopedCount count = state.counts().get(key);
        int legacy = state.legacy().getOrDefault(failureClass.name(), 0);
        if (count == null) return legacy;
        return count.checkpoint().containsAll(accepted) ? count.used() : legacy;
    }

    private static Set<String> accepted(StateSnapshot snapshot, ScopedState state) {
        Set<String> accepted = new LinkedHashSet<>(state.accepted());
        for (FrozenObligation frozen : state.frozen()) {
            // Without an output identity, a new helper with the same verifier
            // cannot be distinguished from the original business obligation.
            if (frozen.outputs().isEmpty()) continue;
            // A note-only helper can pass merely by producing prose. It cannot
            // refresh a failed business verifier's stagnation allowance.
            if (frozen.doneWhen().isNote() && frozen.doneWhen().semanticChecks().isEmpty()) continue;
            if (snapshot.graph().nodes().stream().anyMatch(node -> node.status() == TaskNodeStatus.SUCCESS
                    && node.toolStatus() != com.miniagent.agent.tool.ToolStatus.UNKNOWN && preserves(frozen, node)))
                accepted.add(frozen.signature());
        }
        return Set.copyOf(accepted);
    }

    private static boolean preserves(FrozenObligation frozen, TaskNode node) {
        DoneWhen actual = node.doneWhen();
        DoneWhen expected = frozen.doneWhen();
        return node.outputs().containsAll(frozen.outputs()) && expected.type().equals(actual.type())
                && expected.criteria().equals(actual.criteria()) && expected.path().equals(actual.path())
                && actual.checks().containsAll(expected.checks());
    }

    private static FrozenObligation obligation(TaskNode node) {
        List<String> outputs = node.outputs().stream().distinct().sorted().toList();
        DoneWhen doneWhen = node.doneWhen();
        DoneWhen canonical = new DoneWhen(doneWhen.type(), doneWhen.criteria(), doneWhen.path(),
                doneWhen.checks().stream().distinct().sorted().toList());
        return new FrozenObligation(obligationSignature(outputs, canonical), outputs, canonical);
    }

    private static String obligationSignature(List<String> outputs, DoneWhen doneWhen) {
        return digest(Map.of("outputs", outputs.stream().distinct().sorted().toList(),
                "type", doneWhen.type(), "criteria", doneWhen.criteria(), "path", doneWhen.path(),
                "checks", doneWhen.checks().stream().distinct().sorted().toList()));
    }

    private static String digest(Object value) {
        try {
            byte[] canonical = HASH_MAPPER.writeValueAsString(value).getBytes(StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (Exception impossible) { throw new IllegalStateException("Cannot fingerprint recovery scope", impossible); }
    }

    private static List<String> strings(Object raw) {
        if (!(raw instanceof List<?> values) || values.stream().anyMatch(value -> !(value instanceof String)))
            throw invalidScopedState();
        return values.stream().map(String.class::cast).toList();
    }

    private static int strictCounter(Object raw) {
        if (!(raw instanceof Number number) || number.longValue() < 0
                || number.longValue() > Integer.MAX_VALUE || number.doubleValue() != number.longValue())
            throw invalidScopedState();
        return number.intValue();
    }

    private static IllegalStateException invalidScopedState() {
        return new IllegalStateException("Invalid persisted scoped recovery budget");
    }

    static int counter(Object value) {
        if (value == null) return 0;
        try {
            long count = value instanceof Number number ? number.longValue() : Long.parseLong(value.toString());
            return (int) Math.max(0, Math.min(Integer.MAX_VALUE, count));
        } catch (NumberFormatException malformed) { return 0; }
    }

    private static int increment(int count) { return count == Integer.MAX_VALUE ? count : count + 1; }

    static final class Exhausted extends IllegalStateException {
        Exhausted(int roundUsed, int classUsed) {
            super("recovery allowance exhausted: round=" + roundUsed + ", class=" + classUsed);
        }
    }
}
