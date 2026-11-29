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
import java.util.UUID;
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
    void realTimeoutKillsTheScopedProcessTreeAndProducesOnlyASafeRetryReceipt() throws Exception {
        String command = "sleep 30 & child=$!; wait \"$child\"";
        ToolResult result = executor.execute(params(command, 2), workspace);

        assertThat(result.isSuccess()).isFalse();
        assertThat(executor.verifySafeRetryReceipt(result.legacyText(), command)).isTrue();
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
}
