package com.miniagent.agent.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.context.OwnerContext;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/** Executes generated commands only through an explicitly selected native backend or test fake. */
@Component
public class ContainerSandboxExecutor {
    public static final String RECEIPT_KIND = "SANDBOX_EXECUTION";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CONTROL_BYTES = 32 * 1024;
    private final SandboxProperties properties;
    private final AtomicInteger active = new AtomicInteger();
    private final ContainerRuntime testRuntime;
    private final SandboxRunJournal journal;
    private final LinuxBubblewrapBackend linuxBubblewrap;
    private final byte[] ephemeralSigningKey = new byte[32];
    public ContainerSandboxExecutor(SandboxProperties properties) { this(properties, null, new SandboxRunJournal(properties), new LinuxBubblewrapBackend()); }
    @org.springframework.beans.factory.annotation.Autowired
    public ContainerSandboxExecutor(SandboxProperties properties, SandboxRunJournal journal) { this(properties, null, journal, new LinuxBubblewrapBackend()); }
    public ContainerSandboxExecutor(SandboxProperties properties, ContainerRuntime runtime) {
        this(properties, runtime, new SandboxRunJournal(properties, runtime, java.time.Clock.systemUTC()), new LinuxBubblewrapBackend());
    }
    public ContainerSandboxExecutor(SandboxProperties properties, ContainerRuntime runtime, SandboxRunJournal journal) {
        this(properties, runtime, journal, new LinuxBubblewrapBackend());
    }
    ContainerSandboxExecutor(SandboxProperties properties, ContainerRuntime runtime, SandboxRunJournal journal,
                             LinuxBubblewrapBackend linuxBubblewrap) {
        this.properties = properties; this.testRuntime = runtime; this.journal = journal;
        this.linuxBubblewrap = Objects.requireNonNull(linuxBubblewrap);
        new java.security.SecureRandom().nextBytes(ephemeralSigningKey);
    }
    public SandboxProperties properties() { return properties; }

    /** A verdict binds to an actual server receipt and the still-current authenticated source snapshot. */
    public boolean verifyCurrentReceipt(String json, String expectedCommand) {
        ObjectNode receipt = authenticatedCurrentReceipt(json, expectedCommand);
        return receipt != null
                && receipt.path("exitCode").isIntegralNumber() && receipt.path("exit_code").isIntegralNumber()
                && receipt.path("exitCode").asInt() == 0 && receipt.path("exit_code").asInt() == 0
                && requiredBool(receipt, "success", true) && requiredBool(receipt, "dispatched", true)
                && requiredBool(receipt, "cleanupConfirmed", true) && requiredBool(receipt, "sourceUnchanged", true)
                && requiredBool(receipt, "workspaceWriteback", false) && requiredBool(receipt, "sandboxChangesDiscarded", true)
                && requiredBool(receipt, "oomKilled", false) && requiredBool(receipt, "timedOut", false)
                && requiredBool(receipt, "cancelled", false) && requiredBool(receipt, "retriable", false)
                && !receipt.has("errorCode") && !receipt.has("error") && !receipt.has("status");
    }

    /**
     * A signed, cleaned failure can be used as evidence for planner recovery.
     * This never authorizes blind replay: the receipt must explicitly keep
     * {@code retriable=false}, and cancellation is deliberately excluded.
     */
    public boolean verifyRecoverableFailureReceipt(String json, String expectedCommand) {
        ObjectNode receipt = authenticatedCurrentReceipt(json, expectedCommand);
        if (receipt == null || requiredBool(receipt, "success", true)
                || !requiredBool(receipt, "dispatched", true)
                || !requiredBool(receipt, "cleanupConfirmed", true)
                || !requiredBool(receipt, "sourceUnchanged", true)
                || !requiredBool(receipt, "workspaceWriteback", false)
                || !requiredBool(receipt, "sandboxChangesDiscarded", true)
                || !requiredBool(receipt, "oomKilled", false)
                || !requiredBool(receipt, "outputLimitExceeded", false)
                || !requiredBool(receipt, "retriable", false)
                || !requiredBool(receipt, "cancelled", false)) return false;
        String status = receipt.path("status").asText("");
        return ("failed".equals(status) && receipt.path("exitCode").isIntegralNumber()
                    && receipt.path("exit_code").isIntegralNumber()
                    && receipt.path("exitCode").asInt() != 0 && receipt.path("exit_code").asInt() != 0
                    && "EXECUTION_FAILED".equals(receipt.path("errorCode").asText())
                    && requiredBool(receipt, "timedOut", false))
                || ("timeout".equals(status) && requiredBool(receipt, "timedOut", true)
                    && "TIMEOUT".equals(receipt.path("errorCode").asText()))
                ;
    }

    private ObjectNode authenticatedCurrentReceipt(String json, String expectedCommand) {
        try {
            if (!properties.enabled() || (properties.isTestOnlyMode() && testRuntime == null)
                    || json == null || json.length() > 12_000 || expectedCommand == null) return null;
            properties.requireValid();
            JsonNode parsed = JSON.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
            if (!(parsed instanceof ObjectNode receipt)) return null;
            String signature = receipt.path("receiptHmacSha256").asText();
            receipt.remove("receiptHmacSha256");
            if (!signature.matches("[a-f0-9]{64}") || !java.security.MessageDigest.isEqual(signature.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    sign(receipt).getBytes(java.nio.charset.StandardCharsets.US_ASCII))) return null;
            Long owner = OwnerContext.currentUserId(); String session = WorkspaceContext.getSessionOverride();
            if (owner == null || owner <= 0 || session == null || !Objects.equals(receipt.path("sessionId").asText(), session)
                    || !receipt.path("ownerId").isIntegralNumber() || receipt.path("ownerId").asLong() != owner) return null;
            String executionId = receipt.path("executionId").asText();
            if (!RECEIPT_KIND.equals(receipt.path("kind").asText()) || receipt.path("schemaVersion").asInt() != 1
                    || !WorkspaceSandbox.sha256(expectedCommand).equals(receipt.path("commandSha256").asText())
                    || !executionId.matches("[a-f0-9-]{36}")) return null;
            JsonNode isolation = receipt.path("isolation");
            String backend = receipt.path("backend").asText();
            if ("docker".equals(backend)) {
                if (properties.isLinuxBubblewrapMode() || !properties.getImage().equals(receipt.path("image").asText())
                        || !receipt.path("containerId").asText().matches("[a-f0-9]{12,64}")
                        || !"none".equals(isolation.path("network").asText())
                        || !requiredBool(isolation, "readOnlyRoot", true)
                        || !"65532:65532".equals(isolation.path("user").asText())) return null;
            } else if ("linux-bwrap".equals(backend) && properties.isLinuxBubblewrapMode()) {
                String expectedUnit = "miniagent-sandbox-" + executionId + ".service";
                if (!expectedUnit.equals(receipt.path("runnerUnit").asText())
                        || !"none".equals(isolation.path("network").asText())
                        || !"tmpfs".equals(isolation.path("rootFilesystem").asText())
                        || !requiredBool(isolation, "readOnlyRoot", true)
                        || !requiredBool(isolation, "inputReadOnly", true)
                        || !requiredBool(isolation, "userNamespace", true)
                        || !requiredBool(isolation, "pidNamespace", true)
                        || !requiredBool(isolation, "networkNamespace", true)
                        || !requiredBool(isolation, "seccomp", true)
                        || isolation.path("memoryMiB").asInt() != properties.getMemoryMib()
                        || isolation.path("workspaceMiB").asInt() != properties.getWorkspaceMib()
                        || isolation.path("tmpMiB").asInt() != properties.getTmpMib()
                        || isolation.path("pidsLimit").asInt() != properties.getPidsLimit()
                        || Double.compare(isolation.path("cpus").asDouble(), properties.getCpus()) != 0) return null;
            } else return null;
            if (isolation.path("memoryMiB").asInt() != properties.getMemoryMib()
                    || isolation.path("workspaceMiB").asInt() != properties.getWorkspaceMib()
                    || isolation.path("pidsLimit").asInt() != properties.getPidsLimit()
                    || Double.compare(isolation.path("cpus").asDouble(), properties.getCpus()) != 0) return null;
            WorkspaceSandbox.Snapshot current = WorkspaceSandbox.snapshotCurrent(owner, session, BuiltinTools.effectiveWorkspaceRoot(), properties);
            boolean sameSource = current.workspace().equals(receipt.path("workspace").asText())
                    && current.sha256().equals(receipt.path("sourceSnapshotSha256").asText())
                    && current.sha256().equals(receipt.path("stagingSnapshotSha256").asText())
                    && current.sha256().equals(receipt.path("sourceSnapshotAfterSha256").asText())
                    && current.files() == receipt.path("snapshotFileCount").asInt(-1)
                    && current.bytes() == receipt.path("snapshotBytes").asLong(-1);
            return sameSource ? receipt : null;
        } catch (Exception invalid) { return null; }
    }

    private static boolean requiredBool(JsonNode node, String name, boolean value) {
        return node.path(name).isBoolean() && node.path(name).asBoolean() == value;
    }

    public ToolResult execute(SandboxExecParams params, Path workspace) {
        if (!properties.enabled() || (properties.isTestOnlyMode() && testRuntime == null)) return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                "sandbox_exec is disabled because no supported isolation backend is configured; host commands remain blocked", false);
        if (journal.isBlocked()) return ToolResult.unknown("sandbox cleanup is unconfirmed; operator reconciliation is required before execution", null);
        try { properties.requireValid(); }
        catch (RuntimeException invalid) { return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, invalid.getMessage(), false); }
        if (params == null || params.getCommand() == null || params.getCommand().isBlank() || params.getCommand().length() > 16_000
                || params.getCommand().indexOf('\0') >= 0) return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, "sandbox command must contain 1-16000 characters without NUL", false);
        if (active.incrementAndGet() > properties.getMaxConcurrent()) {
            active.decrementAndGet(); return ToolResult.failure(ToolErrorCode.RESOURCE_BUSY, "sandbox worker capacity is busy", false);
        }
        try { return properties.isLinuxBubblewrapMode()
                ? executeNativeBounded(params, workspace)
                : executeBounded(params, workspace); }
        finally { active.decrementAndGet(); }
    }

    private ToolResult executeNativeBounded(SandboxExecParams params, Path workspace) {
        String session = WorkspaceContext.getSessionOverride();
        Long owner = OwnerContext.currentUserId();
        if (owner == null || owner <= 0 || session == null || session.isBlank())
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, "sandbox requires authenticated owner and bound session", false);
        String executionId = UUID.randomUUID().toString();
        String journalIdentity = "miniagent-sandbox-" + executionId;
        WorkspaceSandbox staging = null;
        boolean recorded = false, cleanup = true, sourceUnchanged = false;
        boolean restoreInterrupt = false;
        java.util.concurrent.atomic.AtomicBoolean commandDispatched = new java.util.concurrent.atomic.AtomicBoolean();
        ToolErrorCode error = ToolErrorCode.NONE;
        String reason = "";
        LinuxBubblewrapBackend.ExecutionResult run = null;
        ObjectNode receipt = JSON.createObjectNode();
        receipt.put("schemaVersion", 1);
        receipt.put("kind", RECEIPT_KIND);
        receipt.put("executionId", executionId);
        receipt.put("backend", "linux-bwrap");
        receipt.put("backendVersion", "1");
        receipt.put("runnerUnit", journalIdentity + ".service");
        receipt.put("ownerId", owner);
        receipt.put("sessionId", session);
        receipt.put("commandSha256", WorkspaceSandbox.sha256(params.getCommand()));
        receipt.put("workspaceWriteback", false);
        receipt.put("sandboxChangesDiscarded", true);
        receipt.put("retriable", false);
        receipt.put("oomKilled", false);
        receipt.put("timedOut", false);
        receipt.put("cancelled", false);
        receipt.set("isolation", JSON.valueToTree(Map.ofEntries(
                Map.entry("network", "none"), Map.entry("rootFilesystem", "tmpfs"),
                Map.entry("readOnlyRoot", true), Map.entry("inputReadOnly", true),
                Map.entry("userNamespace", true), Map.entry("pidNamespace", true),
                Map.entry("networkNamespace", true), Map.entry("seccomp", true),
                Map.entry("memoryMiB", properties.getMemoryMib()), Map.entry("cpus", properties.getCpus()),
                Map.entry("pidsLimit", properties.getPidsLimit()), Map.entry("workspaceMiB", properties.getWorkspaceMib()),
                Map.entry("tmpMiB", properties.getTmpMib()))));
        try {
            journal.reserve(executionId, journalIdentity, owner, session, workspace, params.requestedTimeoutSeconds());
            recorded = true;
            staging = WorkspaceSandbox.prepare(owner, session, workspace, properties, executionId);
            WorkspaceSandbox.Snapshot source = staging.source();
            receipt.put("workspace", source.workspace());
            receipt.put("sourceSnapshotSha256", source.sha256());
            receipt.put("stagingSnapshotSha256", staging.stagingHash());
            receipt.put("snapshotFileCount", source.files());
            receipt.put("snapshotBytes", source.bytes());
            receipt.put("omittedPathCount", source.omittedPaths().size());
            receipt.set("omittedPaths", JSON.valueToTree(source.omittedPaths().stream().limit(16)
                    .map(path -> bounded(path, 200)).toList()));
            journal.sourceStaged(executionId, source.sha256());
            run = linuxBubblewrap.execute(staging, params.getCommand(), params.requestedTimeoutSeconds(),
                    properties, executionId, () -> commandDispatched.set(true));
            boolean dispatched = commandDispatched.get();
            if (run.cancelled()) restoreInterrupt = Thread.interrupted();
            receipt.put("outputTruncated", run.outputTruncated());
            receipt.put("outputLimitExceeded", run.outputLimitExceeded());
            receipt.put("output", boundedLog(run.output(), 6000));
            receipt.put("outputBytes", run.output().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            receipt.put("exitCode", run.exitCode());
            receipt.put("exit_code", run.exitCode());
            receipt.put("oomKilled", run.exitCode() == 137 && !run.cancelled()
                    && !run.timedOut() && !run.outputLimitExceeded());
            receipt.put("timedOut", run.timedOut());
            receipt.put("cancelled", run.cancelled());
            receipt.put("outputLimitExceeded", run.outputLimitExceeded());
            cleanup = run.cleanupConfirmed();
            if (run.cancelled()) {
                error = ToolErrorCode.CANCELLED;
                reason = "sandbox execution was cancelled; isolated process cleanup was confirmed";
            } else if (run.timedOut()) {
                error = ToolErrorCode.TIMEOUT;
                reason = "sandbox execution exceeded its time budget; isolated process cleanup was confirmed";
            } else if (run.outputLimitExceeded()) {
                error = ToolErrorCode.EXECUTION_FAILED;
                reason = "sandbox output limit was exceeded; isolated process cleanup was confirmed";
            } else if (run.exitCode() != 0) {
                error = ToolErrorCode.EXECUTION_FAILED;
                reason = run.exitCode() == 137 ? "sandbox process was killed, possibly by its memory limit" : "sandbox command exited with " + run.exitCode();
            }
            WorkspaceSandbox.Snapshot after = WorkspaceSandbox.snapshotCurrent(owner, session, workspace, properties);
            receipt.put("sourceSnapshotAfterSha256", after.sha256());
            sourceUnchanged = source.sha256().equals(after.sha256());
            receipt.put("sourceUnchanged", sourceUnchanged);
            if (!sourceUnchanged) {
                error = ToolErrorCode.CONFLICT;
                reason = "original source changed during sandbox verification; rerun against the current source";
            }
        } catch (SecurityException denied) {
            error = ToolErrorCode.PERMISSION_DENIED;
            reason = denied.getMessage();
            cleanup = !commandDispatched.get();
        } catch (Exception failure) {
            boolean interrupted = Thread.interrupted();
            restoreInterrupt |= interrupted;
            boolean dispatched = commandDispatched.get();
            if (interrupted && !dispatched) {
                error = ToolErrorCode.CANCELLED;
                reason = "sandbox preflight was cancelled before generated code was dispatched";
                receipt.put("cancelled", true);
            } else {
                error = dispatched ? ToolErrorCode.OUTCOME_UNKNOWN : ToolErrorCode.DEPENDENCY_UNAVAILABLE;
                reason = "native sandbox could not confirm execution: " + failure.getMessage();
            }
            cleanup = !dispatched;
        } finally {
            if (Thread.interrupted()) restoreInterrupt = true;
            if (staging != null && cleanup) {
                try { staging.close(); }
                catch (IOException failedCleanup) { cleanup = false; }
            }
            if (recorded) {
                try { journal.complete(executionId, cleanup); }
                catch (IOException failedJournal) { cleanup = false; }
            }
        }
        if (restoreInterrupt) Thread.currentThread().interrupt();
        boolean dispatched = commandDispatched.get();
        receipt.put("dispatched", dispatched);
        receipt.put("cleanupConfirmed", cleanup);
        receipt.put("sourceUnchanged", sourceUnchanged);
        receipt.put("success", error == ToolErrorCode.NONE && cleanup && sourceUnchanged);
        if (!cleanup) {
            error = ToolErrorCode.OUTCOME_UNKNOWN;
            reason = "native sandbox cleanup is unconfirmed; operator reconciliation is required before another execution";
        }
        if (!cleanup || !sourceUnchanged || error == ToolErrorCode.OUTCOME_UNKNOWN) {
            receipt.put("retriable", false);
        }
        if (error != ToolErrorCode.NONE || !cleanup) {
            String status = error == ToolErrorCode.TIMEOUT ? "timeout"
                    : error == ToolErrorCode.CANCELLED ? "cancelled"
                    : error == ToolErrorCode.OUTCOME_UNKNOWN ? "unknown" : "failed";
            receipt.put("status", status);
            receipt.put("errorCode", error.name());
            receipt.put("error", bounded(reason, 1000));
        }
        String capturedOutput = receipt.path("output").asText();
        int outputBudget = capturedOutput.length();
        while (receipt.toString().length() > 11_800 && outputBudget > 0) {
            outputBudget /= 2;
            receipt.put("output", boundedLog(capturedOutput, outputBudget));
            receipt.put("outputTruncated", true);
        }
        if (receipt.toString().length() > 11_800) receipt.remove("omittedPaths");
        receipt.put("receiptHmacSha256", sign(receipt));
        return ToolResult.fromLegacy(receipt.toString());
    }

    private ToolResult executeBounded(SandboxExecParams params, Path workspace) {
        String session = WorkspaceContext.getSessionOverride();
        Long owner = OwnerContext.currentUserId();
        if (owner == null || owner <= 0 || session == null || session.isBlank())
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, "sandbox requires authenticated owner and bound session", false);
        long deadline = System.nanoTime() + Duration.ofSeconds(params.requestedTimeoutSeconds()).toNanos();
        String executionId = UUID.randomUUID().toString();
        String container = "miniagent-sandbox-" + executionId;
        WorkspaceSandbox staging = null;
        ContainerRuntime runtime = testRuntime;
        boolean recorded = false, created = false, dispatched = false, cleanup = true, interrupted = false;
        ObjectNode receipt = JSON.createObjectNode();
        receipt.put("schemaVersion", 1); receipt.put("kind", RECEIPT_KIND); receipt.put("executionId", executionId);
        receipt.put("backend", "docker"); receipt.put("ownerId", owner); receipt.put("sessionId", session);
        receipt.put("image", properties.getImage()); receipt.put("commandSha256", WorkspaceSandbox.sha256(params.getCommand()));
        receipt.put("workspaceWriteback", false); receipt.put("sandboxChangesDiscarded", true); receipt.put("retriable", false);
        receipt.put("oomKilled", false);
        receipt.set("isolation", JSON.valueToTree(Map.of("network", "none", "readOnlyRoot", true, "user", "65532:65532",
                "memoryMiB", properties.getMemoryMib(), "cpus", properties.getCpus(), "pidsLimit", properties.getPidsLimit(), "workspaceMiB", properties.getWorkspaceMib())));
        ToolErrorCode error = ToolErrorCode.NONE;
        boolean unknown = false;
        String reason = "";
        try {
            journal.reserve(executionId, container, owner, session, workspace, params.requestedTimeoutSeconds()); recorded = true;
            staging = WorkspaceSandbox.prepare(owner, session, workspace, properties, executionId);
            WorkspaceSandbox.Snapshot source = staging.source();
            receipt.put("workspace", source.workspace()); receipt.put("sourceSnapshotSha256", source.sha256());
            receipt.put("stagingSnapshotSha256", staging.stagingHash()); receipt.put("snapshotFileCount", source.files()); receipt.put("snapshotBytes", source.bytes());
            receipt.put("omittedPathCount", source.omittedPaths().size());
            receipt.set("omittedPaths", JSON.valueToTree(source.omittedPaths().stream().limit(16).map(path -> bounded(path, 200)).toList()));
            journal.sourceStaged(executionId, source.sha256());
            staging.writeControlScripts(params.getCommand());
            if (runtime == null) throw new IOException("no supported non-Docker sandbox runtime is configured");
            ContainerRuntime.Reply image = control(runtime, List.of("image", "inspect", "--format", "{{json .Config.Volumes}}", properties.getImage()), remaining(deadline, 5));
            if (!image.ok()) throw new IOException("pinned sandbox image must already exist locally; automatic pulling is disabled");
            JsonNode volumes = JSON.readTree(image.output());
            if (volumes != null && !volumes.isNull() && (!volumes.isObject() || !volumes.isEmpty()))
                throw new SecurityException("sandbox image must not declare volumes that bypass the bounded tmpfs workspace");
            // Labelled name is known before create: a lost create response is still cleaned up by that exact name.
            created = true;
            ContainerRuntime.Reply create = control(runtime, createArguments(container, staging.staging(), params.getCommand()), remaining(deadline, 15));
            if (!create.ok() || !create.output().trim().matches("[a-f0-9]{12,64}"))
                throw new IOException("Docker create did not return a confirmed container id: " + bounded(create.output(), 500));
            receipt.put("containerId", create.output().trim());
            dispatched = true;
            ContainerRuntime.Reply run = runtime.call(List.of("start", "--attach", container), remaining(deadline, params.requestedTimeoutSeconds()),
                    properties.getMaxOutputBytes(), properties.getHardOutputBytes());
            receipt.put("timedOut", run.timedOut()); receipt.put("cancelled", run.cancelled()); receipt.put("outputTruncated", run.truncated() || run.output().length() > 6000);
            receipt.put("outputLimitExceeded", run.outputOverflow());
            receipt.put("outputBytes", run.outputBytes()); receipt.put("output", boundedLog(run.output(), 6000));
            if (run.cancelled()) interrupted = Thread.interrupted();
            if (run.timedOut() || run.cancelled() || run.outputOverflow()) {
                error = run.cancelled() ? ToolErrorCode.CANCELLED : run.timedOut() ? ToolErrorCode.TIMEOUT : ToolErrorCode.EXECUTION_FAILED;
                reason = "sandbox budget, cancellation or output limit terminated the worker; original workspace was not modified";
            } else {
                JsonNode state = inspectState(runtime, container);
                if (!state.path("Running").isBoolean() || state.path("Running").asBoolean()
                        || !state.path("ExitCode").isIntegralNumber() || !state.path("OOMKilled").isBoolean())
                    throw new IOException("Docker did not return a confirmed terminal state");
                int exitCode = state.path("ExitCode").asInt();
                boolean oom = state.path("OOMKilled").asBoolean();
                receipt.put("exitCode", exitCode); receipt.put("exit_code", exitCode); receipt.put("oomKilled", oom);
                if (exitCode != 0 || oom) { error = ToolErrorCode.EXECUTION_FAILED; reason = oom ? "sandbox memory limit exceeded" : "sandbox command exited with " + exitCode; }
            }
            WorkspaceSandbox.Snapshot after = WorkspaceSandbox.snapshotCurrent(owner, session, workspace, properties);
            receipt.put("sourceSnapshotAfterSha256", after.sha256()); receipt.put("sourceUnchanged", source.sha256().equals(after.sha256()));
            if (!source.sha256().equals(after.sha256())) { error = ToolErrorCode.CONFLICT; reason = "original source changed during sandbox verification; rerun against the current source"; }
        } catch (SecurityException denied) { error = ToolErrorCode.PERMISSION_DENIED; reason = denied.getMessage(); unknown = dispatched; }
        catch (Exception failure) {
            interrupted |= Thread.interrupted();
            error = dispatched ? ToolErrorCode.OUTCOME_UNKNOWN : ToolErrorCode.DEPENDENCY_UNAVAILABLE;
            unknown = dispatched; reason = "sandbox could not confirm execution: " + failure.getMessage();
        } finally {
            interrupted |= Thread.interrupted();
            if (created && runtime != null) {
                try {
                    ContainerRuntime.Reply removed = control(runtime, List.of("rm", "--force", "--volumes", container), Duration.ofSeconds(8));
                    // The list query must itself succeed. A failed inspect cannot prove container absence.
                    ContainerRuntime.Reply listed = control(runtime, List.of("container", "ls", "--all", "--filter", "name=^/" + container + "$", "--format", "{{.ID}}"), Duration.ofSeconds(5));
                    cleanup = listed.ok() && listed.output().isBlank();
                } catch (Exception unavailable) { cleanup = false; }
            }
            if (staging != null && cleanup) {
                try { staging.close(); }
                catch (IOException failedCleanup) { cleanup = false; }
            }
            if (recorded) {
                try { journal.complete(executionId, cleanup); }
                catch (IOException failedJournal) { cleanup = false; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        receipt.put("dispatched", dispatched); receipt.put("cleanupConfirmed", cleanup);
        if (!cleanup) { unknown = true; error = ToolErrorCode.OUTCOME_UNKNOWN; reason = "sandbox cleanup is unconfirmed; operator reconciliation is required before another execution"; }
        boolean sourceUnchanged = receipt.path("sourceUnchanged").isBoolean()
                && receipt.path("sourceUnchanged").asBoolean();
        receipt.put("success", error == ToolErrorCode.NONE && !unknown);
        if (error != ToolErrorCode.NONE || unknown) {
            receipt.put("status", unknown ? "unknown" : error == ToolErrorCode.TIMEOUT ? "timeout" : error == ToolErrorCode.CANCELLED ? "cancelled" : "failed");
            receipt.put("errorCode", unknown ? ToolErrorCode.OUTCOME_UNKNOWN.name() : error.name()); receipt.put("error", reason);
        }
        String capturedOutput = receipt.path("output").asText();
        int outputBudget = capturedOutput.length();
        while (receipt.toString().length() > 11_800 && outputBudget > 0) {
            outputBudget /= 2;
            // Always reslice the original head/tail, preserving the final error
            // even when JSON escaping rather than character count costs space.
            receipt.put("output", boundedLog(capturedOutput, outputBudget)); receipt.put("outputTruncated", true);
        }
        if (receipt.toString().length() > 11_800) receipt.remove("omittedPaths");
        receipt.put("receiptHmacSha256", sign(receipt));
        return ToolResult.fromLegacy(receipt.toString());
    }

    private String sign(ObjectNode receipt) {
        try {
            byte[] key = properties.getReceiptSigningKey() == null || properties.getReceiptSigningKey().isBlank()
                    ? ephemeralSigningKey : properties.getReceiptSigningKey().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(JSON.writeValueAsBytes(receipt)));
        } catch (Exception impossible) { throw new IllegalStateException("cannot sign sandbox receipt", impossible); }
    }

    public List<String> createArguments(String name, Path input, String command) {
        String source = input.toAbsolutePath().normalize().toString();
        String control = input.getParent().resolve("control").toString();
        if (source.contains(",") || source.contains("\n") || source.contains("\r")) throw new SecurityException("Docker mount source contains unsupported delimiter");
        List<String> args = new ArrayList<>(List.of("create", "--name", name, "--label", "miniagent.sandbox=true", "--pull=never",
                "--network=none", "--read-only", "--user", "65532:65532", "--cap-drop=ALL", "--security-opt=no-new-privileges:true",
                "--cpus", Double.toString(properties.getCpus()), "--memory", properties.getMemoryMib() + "m", "--memory-swap", properties.getMemoryMib() + "m",
                "--pids-limit", Integer.toString(properties.getPidsLimit()), "--ulimit", "nofile=256:256", "--ulimit", "core=0:0",
                "--ipc=private", "--init", "--restart=no", "--no-healthcheck", "--log-driver=none",
                "--mount", "type=bind,src=" + source + ",dst=/input,readonly,bind-propagation=rprivate",
                "--mount", "type=bind,src=" + control + ",dst=/control,readonly,bind-propagation=rprivate",
                "--tmpfs", "/workspace:rw,nosuid,nodev,exec,size=" + properties.getWorkspaceMib() + "m,uid=65532,gid=65532,mode=0700",
                "--tmpfs", "/tmp:rw,nosuid,nodev,noexec,size=" + properties.getTmpMib() + "m,uid=65532,gid=65532,mode=0700",
                "--workdir", "/workspace", "--env", "HOME=/tmp/home", "--env", "LANG=C.UTF-8", "--env", "TZ=UTC",
                "--env", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "--entrypoint", "/bin/sh",
                properties.getImage(), "/control/entrypoint.sh"));
        try { args.addAll(3, List.of("--label", "miniagent.sandbox.scope=" + journal.scopeId())); }
        catch (IOException invalidRoot) { throw new SecurityException("sandbox scope root is unavailable", invalidRoot); }
        return List.copyOf(args);
    }
    private static JsonNode inspectState(ContainerRuntime runtime, String name) throws IOException {
        ContainerRuntime.Reply reply = control(runtime, List.of("inspect", "--format", "{{json .State}}", name), Duration.ofSeconds(5));
        if (!reply.ok()) throw new IOException("sandbox state inspection failed");
        try { return JSON.readTree(reply.output()); }
        catch (Exception invalid) { throw new IOException("invalid sandbox state receipt", invalid); }
    }
    private static ContainerRuntime.Reply control(ContainerRuntime runtime, List<String> args, Duration timeout) throws IOException {
        ContainerRuntime.Reply reply = runtime.call(args, timeout, CONTROL_BYTES, CONTROL_BYTES * 2);
        if (reply.truncated()) throw new IOException("Docker control response was incomplete");
        return reply;
    }
    private static Duration remaining(long deadline, int capSeconds) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IOException("sandbox total budget exhausted before dispatch");
        return Duration.ofNanos(Math.min(remaining, Duration.ofSeconds(capSeconds).toNanos()));
    }
    private static String bounded(String text, int length) { return text == null ? "" : text.substring(0, Math.min(text.length(), length)); }

    static String boundedLog(String text, int limit) {
        if (text == null || limit <= 0) return "";
        if (text.length() <= limit) return text;
        String marker = "\n[sandbox output truncated; middle omitted]\n";
        if (limit < marker.length()) {
            int start = text.length() - limit;
            if (Character.isLowSurrogate(text.charAt(start))) start++;
            return text.substring(start);
        }
        int available = Math.max(0, limit - marker.length());
        int head = available / 3, tail = available - head;
        int end = head;
        if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        int start = text.length() - tail;
        if (start < text.length() && Character.isLowSurrogate(text.charAt(start))) start++;
        return text.substring(0, end) + marker + text.substring(start);
    }
}
