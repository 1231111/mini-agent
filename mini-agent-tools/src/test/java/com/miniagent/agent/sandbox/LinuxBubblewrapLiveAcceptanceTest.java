package com.miniagent.agent.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.context.OwnerContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Host acceptance only. Run on a dedicated Linux worker with bubblewrap, a user systemd
 * session and delegated cgroup v2 after setting MINI_AGENT_RUN_LINUX_SANDBOX_ACCEPTANCE=true.
 * This exercises real processes; it is intentionally skipped on ordinary developer builds.
 */
@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "MINI_AGENT_RUN_LINUX_SANDBOX_ACCEPTANCE", matches = "true")
class LinuxBubblewrapLiveAcceptanceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long OWNER = 42_198;
    private static final String SESSION = "linux-sandbox-acceptance";
    private static final String SIGNING_KEY = "linux-live-acceptance-signing-key-0123456789abcdef";

    @TempDir Path data;
    private String previousDataRoot;
    private Path workspace;
    private SandboxProperties properties;
    private ContainerSandboxExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        previousDataRoot = System.getProperty("miniagent.data.dir");
        data = data.toRealPath();
        System.setProperty("miniagent.data.dir", data.toString());
        workspace = Files.createDirectories(data.resolve("workspace").resolve(Long.toString(OWNER))).toRealPath();
        Files.writeString(workspace.resolve("input.txt"), "original-input\n");
        Files.writeString(data.resolve("host-secret.txt"), "must-not-be-mounted\n");
        OwnerContext.setCurrentUser(OWNER);
        WorkspaceContext.setSessionOverride(SESSION);
        WorkspaceContext.setRootOverride(workspace);
        properties = new SandboxProperties();
        properties.setMode("linux-bwrap");
        properties.setReceiptSigningKey(SIGNING_KEY);
        executor = new ContainerSandboxExecutor(properties);
    }

    @AfterEach
    void tearDown() {
        OwnerContext.clearCurrentUser();
        WorkspaceContext.clearAll();
        if (previousDataRoot == null) System.clearProperty("miniagent.data.dir");
        else System.setProperty("miniagent.data.dir", previousDataRoot);
    }

    @Test
    void realExecutionProvesSnapshotIsolationAndCleanupBeforeReceiptAcceptance() throws Exception {
        String command = "test -r /input/input.txt && ! touch /input/write-probe && ! touch /.write-probe "
                + "&& printf 'modified only in private tmpfs\\n' > /workspace/input.txt "
                + "&& test ! -e " + shellQuote(data.resolve("host-secret.txt").toString())
                + " && printf 'LINUX_LIVE_ISOLATION_OK\\n'";
        ToolResult result = executor.execute(params(command, 20), workspace);

        assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
        JsonNode receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("output").asText()).contains("LINUX_LIVE_ISOLATION_OK");
        assertThat(executor.verifyCurrentReceipt(result.legacyText(), command)).isTrue();
        assertThat(Files.readString(workspace.resolve("input.txt"))).isEqualTo("original-input\n");
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
    }

    @Test
    void realTimeoutKillsTheScopedProcessTreeAndProducesRecoveryEvidence() throws Exception {
        String command = "sleep 30 & child=$!; wait \"$child\"";
        ToolResult result = executor.execute(params(command, 2), workspace);

        assertThat(result.isSuccess()).isFalse();
        assertThat(executor.verifyRecoverableFailureReceipt(result.legacyText(), command)).isTrue();
        JsonNode receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
    }

    @Test
    void realOutputOverflowStopsTheServiceAndKeepsTheSourceSnapshotUnchanged() throws Exception {
        properties.setMaxOutputBytes(1024);
        properties.setHardOutputBytes(4096);
        String command = "head -c 8192 /dev/zero | tr '\\000' A";

        ToolResult result = executor.execute(params(command, 20), workspace);

        assertThat(result.isSuccess()).as(result.legacyText()).isFalse();
        JsonNode receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("outputLimitExceeded").asBoolean()).isTrue();
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(receipt.path("sourceUnchanged").asBoolean()).isTrue();
        assertThat(Files.readString(workspace.resolve("input.txt"))).isEqualTo("original-input\n");
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
    }

    @Test
    void realWorkspaceTmpfsRejectsWritesPastItsHardSizeAndCleansTheRun() throws Exception {
        properties.setWorkspaceMib(16);
        properties.setTmpMib(4);
        String command = "if dd if=/dev/zero of=/workspace/fill.bin bs=1048576 count=32 status=none 2>/dev/null; then "
                + "echo WORKSPACE_LIMIT_NOT_ENFORCED; exit 90; fi; "
                + "size=$(df -B1 --output=size /workspace | tail -n 1 | tr -d ' '); "
                + "test \"$size\" -le 16777216 && echo WORKSPACE_TMPFS_LIMIT_ENFORCED";

        ToolResult result = executor.execute(params(command, 20), workspace);

        assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
        JsonNode receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("output").asText()).contains("WORKSPACE_TMPFS_LIMIT_ENFORCED")
                .doesNotContain("WORKSPACE_LIMIT_NOT_ENFORCED");
        assertThat(receipt.path("isolation").path("workspaceMiB").asInt()).isEqualTo(16);
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
        assertThat(Files.readString(workspace.resolve("input.txt"))).isEqualTo("original-input\n");
    }

    @Test
    void realPidsCgroupRejectsForkBombGrowthAndReapsEveryChild() throws Exception {
        properties.setPidsLimit(16);
        String script = "import subprocess\n"
                + "children = []\n"
                + "try:\n"
                + "    for _ in range(128):\n"
                + "        try:\n"
                + "            children.append(subprocess.Popen([\"/usr/bin/sleep\", \"30\"]))\n"
                + "        except OSError:\n"
                + "            print(\"PID_LIMIT_ENFORCED\", flush=True)\n"
                + "            break\n"
                + "    else:\n"
                + "        raise SystemExit(91)\n"
                + "finally:\n"
                + "    for child in children:\n"
                + "        child.terminate()\n"
                + "    for child in children:\n"
                + "        child.wait()\n";
        String command = "python3 -c " + shellQuote(script);

        ToolResult result = executor.execute(params(command, 20), workspace);

        assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
        JsonNode receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("output").asText()).contains("PID_LIMIT_ENFORCED");
        assertThat(receipt.path("isolation").path("pidsLimit").asInt()).isEqualTo(16);
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
    }

    @Test
    void realMemoryCgroupKillsAnOverBudgetProcessAndConfirmsCleanup() throws Exception {
        properties.setMemoryMib(128);
        properties.setWorkspaceMib(16);
        properties.setTmpMib(4);
        properties.setMaxInputBytes(8L * 1024 * 1024);
        String command = "python3 -c " + shellQuote(
                "import time; value = bytearray(256 * 1024 * 1024); time.sleep(1); print('MEMORY_LIMIT_NOT_ENFORCED')");

        ToolResult result = executor.execute(params(command, 20), workspace);

        assertThat(result.isSuccess()).as(result.legacyText()).isFalse();
        JsonNode receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("exitCode").asInt()).isEqualTo(137);
        assertThat(receipt.path("oomKilled").asBoolean()).isTrue();
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(receipt.path("sourceUnchanged").asBoolean()).isTrue();
        assertThat(receipt.path("output").asText()).doesNotContain("MEMORY_LIMIT_NOT_ENFORCED");
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
        assertThat(executor.verifyRecoverableFailureReceipt(result.legacyText(), command)).isFalse();
        assertThat(Files.readString(workspace.resolve("input.txt"))).isEqualTo("original-input\n");
    }

    @Test
    void cancellingARealRunStopsItsUnitAndReturnsASafelyRetriableReceipt() throws Exception {
        AtomicReference<ToolResult> result = new AtomicReference<>();
        AtomicBoolean interruptRestored = new AtomicBoolean();
        CountDownLatch workerReady = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            OwnerContext.setCurrentUser(OWNER);
            WorkspaceContext.setSessionOverride(SESSION);
            WorkspaceContext.setRootOverride(workspace);
            try {
                workerReady.countDown();
                result.set(executor.execute(params("sleep 30", 60), workspace));
                interruptRestored.set(Thread.currentThread().isInterrupted());
            } finally {
                OwnerContext.clearCurrentUser();
                WorkspaceContext.clearAll();
            }
        }, "sandbox-live-cancellation-test");
        worker.start();
        assertThat(workerReady.await(5, TimeUnit.SECONDS)).isTrue();
        String unit = awaitExecutionUnit(Duration.ofSeconds(45));
        worker.interrupt();
        worker.join(TimeUnit.SECONDS.toMillis(30));

        assertThat(worker.isAlive()).as("cancelled sandbox call must finish after bounded cleanup").isFalse();
        assertThat(result.get()).isNotNull();
        assertThat(result.get().isSuccess()).isFalse();
        assertThat(executor.verifyRecoverableFailureReceipt(result.get().legacyText(), "sleep 30")).isFalse();
        JsonNode receipt = JSON.readTree(result.get().legacyText());
        assertThat(receipt.path("status").asText()).isEqualTo("cancelled");
        assertThat(receipt.path("cancelled").asBoolean()).isTrue();
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(interruptRestored).isTrue();
        assertThat(unitIsGone(unit, Duration.ofSeconds(10))).isTrue();
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
    }

    @Test
    void concurrentRunsKeepIndependentUnitsAndBothCleanUp() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<ToolResult> first = workers.submit(() -> executeBoundToCurrentOwner("sleep 2; echo CONCURRENT_FIRST", 20));
            Future<ToolResult> second = workers.submit(() -> executeBoundToCurrentOwner("sleep 2; echo CONCURRENT_SECOND", 20));
            ToolResult firstResult = first.get(60, TimeUnit.SECONDS);
            ToolResult secondResult = second.get(60, TimeUnit.SECONDS);

            assertThat(firstResult.isSuccess()).as(firstResult.legacyText()).isTrue();
            assertThat(secondResult.isSuccess()).as(secondResult.legacyText()).isTrue();
            JsonNode firstReceipt = JSON.readTree(firstResult.legacyText());
            JsonNode secondReceipt = JSON.readTree(secondResult.legacyText());
            assertThat(firstReceipt.path("executionId").asText()).isNotEqualTo(secondReceipt.path("executionId").asText());
            assertThat(firstReceipt.path("runnerUnit").asText()).isNotEqualTo(secondReceipt.path("runnerUnit").asText());
            assertThat(firstReceipt.path("cleanupConfirmed").asBoolean()).isTrue();
            assertThat(secondReceipt.path("cleanupConfirmed").asBoolean()).isTrue();
            assertThat(Files.exists(data.resolve("sandbox-staging/run-" + firstReceipt.path("executionId").asText()))).isFalse();
            assertThat(Files.exists(data.resolve("sandbox-staging/run-" + secondReceipt.path("executionId").asText()))).isFalse();
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(awaitNoExecutionUnits(Duration.ofSeconds(10))).isTrue();
    }

    @Test
    void realExpiredJournalReconcilesOrphanedSystemdServiceAndStaging() throws Exception {
        String executionId = UUID.randomUUID().toString();
        String unit = "miniagent-sandbox-" + executionId;
        Path staging = Files.createDirectories(data.resolve("sandbox-staging/run-" + executionId));
        SandboxRunJournal crashedWorker = new SandboxRunJournal(properties);
        SandboxRunJournal restartedWorker = new SandboxRunJournal(properties, null,
                Clock.offset(Clock.systemUTC(), Duration.ofHours(1)));

        try {
            crashedWorker.reserve(executionId, unit, OWNER, SESSION, workspace, 20);
            crashedWorker.sourceStaged(executionId, "a".repeat(64));
            Process service = new ProcessBuilder("/usr/bin/systemd-run", "--user", "--quiet",
                    "--unit=" + unit, "--description=MiniAgent sandbox " + executionId,
                    "--property=MemoryAccounting=yes", "--property=MemoryMax=536870912",
                    "--property=MemorySwapMax=0", "--property=TasksMax=128",
                    "--property=CPUAccounting=yes", "--property=CPUQuota=100%",
                    "--", "/bin/sh", "-c", "sleep 30").redirectErrorStream(true).start();
            assertThat(service.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(service.exitValue()).as(new String(service.getInputStream().readAllBytes())).isZero();

            assertThat(restartedWorker.reapExpired()).isEqualTo(1);
            assertThat(restartedWorker.isBlocked()).isFalse();
            assertThat(Files.exists(staging)).isFalse();
            assertThat(Files.exists(data.resolve("sandbox-runs").resolve(executionId + ".json"))).isFalse();
        } finally {
            assertThat(LinuxBubblewrapBackend.stopAndConfirmUnit(unit)).isTrue();
        }
    }

    @Test
    void forciblyKilledWorkerJvmLeavesARecoverableLeaseForTheRestartedReaper() throws Exception {
        String executionId = UUID.randomUUID().toString();
        String unit = "miniagent-sandbox-" + executionId;
        Path staging = data.resolve("sandbox-staging/run-" + executionId);
        Path ready = data.resolve("crash-worker-ready-" + executionId);
        Files.createDirectories(staging);
        Path output = data.resolve("crash-worker-" + executionId + ".log");
        String testClasspath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process worker = new ProcessBuilder(java, "-cp", testClasspath,
                LinuxSandboxCrashWorker.class.getName(), data.toString(), workspace.toString(), executionId, ready.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();

        try {
            long readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < readyDeadline && !Files.exists(ready) && worker.isAlive()) Thread.sleep(100);
            assertThat(worker.isAlive()).as("worker JVM should remain alive until forcibly killed")
                    .withFailMessage(Files.exists(output) ? Files.readString(output) : "worker did not create output")
                    .isTrue();
            assertThat(Files.exists(ready)).as(Files.exists(output) ? Files.readString(output) : "worker was not ready").isTrue();
            assertThat(Files.exists(data.resolve("sandbox-runs").resolve(executionId + ".json"))).isTrue();

            worker.destroyForcibly();
            assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();

            SandboxRunJournal restartedWorker = new SandboxRunJournal(properties, null,
                    Clock.offset(Clock.systemUTC(), Duration.ofHours(1)));
            assertThat(restartedWorker.reapExpired()).isEqualTo(1);
            assertThat(restartedWorker.isBlocked()).isFalse();
            assertThat(Files.exists(staging)).isFalse();
            assertThat(Files.exists(data.resolve("sandbox-runs").resolve(executionId + ".json"))).isFalse();
            assertThat(unitIsGone(unit, Duration.ofSeconds(10))).isTrue();
        } finally {
            if (worker.isAlive()) {
                worker.destroyForcibly();
                worker.waitFor(10, TimeUnit.SECONDS);
            }
            assertThat(LinuxBubblewrapBackend.stopAndConfirmUnit(unit)).isTrue();
            Files.deleteIfExists(ready);
            Files.deleteIfExists(output);
        }
    }

    private static SandboxExecParams params(String command, int timeoutSeconds) {
        SandboxExecParams params = new SandboxExecParams();
        params.setCommand(command);
        params.setTimeout(timeoutSeconds);
        params.setDescription("dedicated Linux host acceptance");
        return params;
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private ToolResult executeBoundToCurrentOwner(String command, int timeoutSeconds) {
        OwnerContext.setCurrentUser(OWNER);
        WorkspaceContext.setSessionOverride(SESSION);
        WorkspaceContext.setRootOverride(workspace);
        try {
            return executor.execute(params(command, timeoutSeconds), workspace);
        } finally {
            OwnerContext.clearCurrentUser();
            WorkspaceContext.clearAll();
        }
    }

    private static String awaitExecutionUnit(Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            List<String> units = listedSandboxUnits();
            for (String unit : units) {
                if (unit.matches("miniagent-sandbox-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.service"))
                    return unit.substring(0, unit.length() - ".service".length());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("timed out waiting for the actual sandbox execution unit");
    }

    private static boolean awaitNoExecutionUnits(Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (listedSandboxUnits().stream().noneMatch(unit -> unit.matches(
                    "miniagent-sandbox-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.service"))) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private static boolean unitIsGone(String unit, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!listedSandboxUnits().contains(unit + ".service")) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private static List<String> listedSandboxUnits() throws Exception {
        Process process = new ProcessBuilder("/usr/bin/systemctl", "--user", "--no-pager", "list-units",
                "--all", "--type=service", "--no-legend", "--plain", "--full").redirectErrorStream(true).start();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("systemctl list-units exceeded five seconds");
        }
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as(output).isZero();
        List<String> units = new ArrayList<>();
        for (String line : output.lines().toList()) {
            String trimmed = line.trim();
            if (trimmed.startsWith("miniagent-sandbox-") && trimmed.contains(".service"))
                units.add(trimmed.substring(0, trimmed.indexOf(' ')));
        }
        return units;
    }
}
