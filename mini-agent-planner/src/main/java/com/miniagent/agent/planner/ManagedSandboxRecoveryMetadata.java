package com.miniagent.agent.planner;

import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.execution.SandboxOperationCorrelation;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Server-owned selectors captured before dispatch; they never grant execution or acceptance authority. */
public final class ManagedSandboxRecoveryMetadata {
    public static final String OPERATIONS = "managedSandboxOriginalOperations";
    public static final String UNKNOWN_CAUSES = "managedSandboxUnknownCauses";
    private static final int MAX_OPERATIONS = 32;
    private static final int MAX_METADATA_BYTES = 1024 * 1024;

    private ManagedSandboxRecoveryMetadata() { }

    public record Selector(int schemaVersion, String nodeId, long planVersion, String arguments,
                           String command, SandboxOperationCorrelation correlation) {
        public Selector {
            if (schemaVersion != 1 || nodeId == null || nodeId.isBlank() || nodeId.length() > 256
                    || planVersion < 0 || arguments == null || arguments.getBytes(StandardCharsets.UTF_8).length > 256 * 1024
                    || command == null || command.getBytes(StandardCharsets.UTF_8).length > 64 * 1024 || correlation == null
                    || !correlation.commandSha256().equals(SandboxOperationCorrelation.commandDigest(command))
                    || !correlation.operationArgumentsHash().equals(SandboxOperationCorrelation.commandDigest(arguments)))
                throw new IllegalArgumentException("SANDBOX_RECOVERY_SELECTOR_INVALID");
        }
    }

    public static void register(PlannerStateStore store, RunScope run, String nodeId,
                                String arguments, String command, SandboxOperationCorrelation correlation) {
        if (store == null || run == null || run.execution() == null || !run.execution().bindsNode(nodeId)) return;
        mutate(store, run, nodeId, snapshot -> {
            var operations = objectMap(snapshot.execution().get(OPERATIONS));
            var selector = new Selector(1, nodeId, snapshot.planVersion(), arguments, command, correlation);
            Object previous = operations.get(correlation.operationReceiptId());
            if (previous != null && !selector.equals(decode(previous)))
                throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_CONFLICT");
            operations.put(correlation.operationReceiptId(), selector);
            if (operations.size() > MAX_OPERATIONS) throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_LIMIT");
            if (PlannerStateJson.MAPPER.valueToTree(operations).toString().getBytes(StandardCharsets.UTF_8).length > MAX_METADATA_BYTES)
                throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_LIMIT");
            var metadata = new LinkedHashMap<>(snapshot.execution()); metadata.put(OPERATIONS, Map.copyOf(operations));
            return snapshot.withExecution(metadata);
        });
    }

    public static void unknown(PlannerStateStore store, RunScope run, String nodeId, String operationReceiptId) {
        if (store == null || run == null || run.execution() == null || !run.execution().bindsNode(nodeId)) return;
        mutate(store, run, nodeId, snapshot -> {
            var causes = objectMap(snapshot.execution().get(UNKNOWN_CAUSES));
            if (operationReceiptId == null) causes.remove(nodeId);
            else {
                var operations = objectMap(snapshot.execution().get(OPERATIONS));
                Selector selector = decode(operations.get(operationReceiptId));
                if (!nodeId.equals(selector.nodeId()) || snapshot.planVersion() != selector.planVersion())
                    throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_NODE_MISMATCH");
                causes.put(nodeId, operationReceiptId);
            }
            var metadata = new LinkedHashMap<>(snapshot.execution()); metadata.put(UNKNOWN_CAUSES, Map.copyOf(causes));
            return snapshot.withExecution(metadata);
        });
    }

    public static Selector selector(StateSnapshot snapshot, TaskNode node) {
        var causes = objectMap(snapshot.execution().get(UNKNOWN_CAUSES));
        Object identity = causes.get(node.id());
        if (!(identity instanceof String id) || !id.matches("[a-f0-9]{64}")) return null;
        var selector = decode(objectMap(snapshot.execution().get(OPERATIONS)).get(id));
        if (!selector.nodeId().equals(node.id()) || selector.planVersion() != snapshot.planVersion()
                || !selector.correlation().operationReceiptId().equals(id))
            throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_NODE_MISMATCH");
        return selector;
    }

    /** Find one registered dispatch with the same complete JSON argument values. */
    static Selector pairedInvocation(StateSnapshot snapshot, TaskNode node, String arguments) {
        if (snapshot == null || node == null || arguments == null) return null;
        com.fasterxml.jackson.databind.JsonNode observed = parseArguments(arguments);
        if (observed == null) return null;
        Selector match = null;
        for (var entry : objectMap(snapshot.execution().get(OPERATIONS)).entrySet()) {
            Selector selector = decode(entry.getValue());
            if (!entry.getKey().equals(selector.correlation().operationReceiptId()))
                throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_NODE_MISMATCH");
            if (node.id().equals(selector.nodeId()) && snapshot.planVersion() == selector.planVersion()
                    && observed.equals(parseArguments(selector.arguments()))) {
                var identity = selector.correlation().identity();
                Long owner = com.miniagent.common.context.OwnerContext.currentUserId();
                String tenant = com.miniagent.common.context.OwnerContext.currentTenantId();
                String session = com.miniagent.agent.tool.WorkspaceContext.getSessionOverride();
                if (owner == null || owner <= 0 || !owner.toString().equals(identity.ownerId())
                        || !Objects.equals(tenant, identity.tenantId()) || !Objects.equals(session, identity.sessionId())
                        || !identity.executionId().equals(com.miniagent.agent.sandbox.managed.SandboxValidationContext
                            .executionId(tenant, owner, session, snapshot.executionId()))) return null;
                if (match != null) return null;
                match = selector;
            }
        }
        return match;
    }

    /** Evidence serialization may compact JSON; compare values, never partial strings. */
    private static com.fasterxml.jackson.databind.JsonNode parseArguments(String raw) {
        try {
            var reader = PlannerStateJson.MAPPER.reader()
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);
            var node = reader.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (Exception malformed) { return null; }
    }

    public static StateSnapshot clearCause(StateSnapshot snapshot, String nodeId) {
        var causes = objectMap(snapshot.execution().get(UNKNOWN_CAUSES)); causes.remove(nodeId);
        var metadata = new LinkedHashMap<>(snapshot.execution()); metadata.put(UNKNOWN_CAUSES, Map.copyOf(causes));
        return snapshot.withExecution(metadata);
    }

    private static void mutate(PlannerStateStore store, RunScope run, String nodeId,
                                java.util.function.UnaryOperator<StateSnapshot> change) {
        for (int attempt = 0; attempt < 4; attempt++) {
            var snapshot = store.get(run.sessionId()).orElseThrow(() -> new IllegalStateException("SANDBOX_RECOVERY_STATE_MISSING"));
            TaskNode node = snapshot.graph().byId(nodeId);
            if (!Objects.equals(snapshot.executionId(), run.execution().executionId())
                    || snapshot.planVersion() != Long.parseLong(run.execution().planVersion())
                    || node == null || node.status() != TaskNodeStatus.RUNNING)
                throw new IllegalStateException("SANDBOX_RECOVERY_STATE_CHANGED");
            try { store.commit(run.sessionId(), snapshot.version(), change.apply(snapshot)); return; }
            catch (PlannerStateStore.VersionConflictException conflict) { /* recheck current execution and node */ }
        }
        throw new IllegalStateException("SANDBOX_RECOVERY_STATE_CAS_FAILED");
    }

    private static Selector decode(Object value) {
        if (value == null) throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_MISSING");
        try { return value instanceof Selector selector ? selector : PlannerStateJson.MAPPER.convertValue(value, Selector.class); }
        catch (RuntimeException invalid) { throw new IllegalStateException("SANDBOX_RECOVERY_SELECTOR_INVALID"); }
    }

    private static Map<String, Object> objectMap(Object value) {
        var result = new LinkedHashMap<String, Object>();
        if (value == null) return result;
        if (!(value instanceof Map<?, ?> map) || map.size() > MAX_OPERATIONS)
            throw new IllegalStateException("SANDBOX_RECOVERY_METADATA_INVALID");
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.length() > 256 || entry.getValue() == null)
                throw new IllegalStateException("SANDBOX_RECOVERY_METADATA_INVALID");
            result.put(key, entry.getValue());
        }
        return result;
    }
}
