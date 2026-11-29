package com.miniagent.agent.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.tool.*;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.context.OwnerContext;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.*;

class ContainerSandboxExecutorContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IMAGE = "busybox@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec";
    @TempDir Path data;
    private Path workspace;
    private SandboxProperties properties;
    private String previousData;
    @BeforeEach void setup() throws Exception {
        previousData = System.getProperty("miniagent.data.dir");
        System.setProperty("miniagent.data.dir", data.toString());
        data = data.toRealPath();
        System.setProperty("miniagent.data.dir", data.toString());
        workspace = Files.createDirectories(data.resolve("workspace/7")).toRealPath();
        Files.writeString(workspace.resolve("main.py"), "print('source version one')\n");
        OwnerContext.setCurrentUser(7L); WorkspaceContext.setRootOverride(workspace); WorkspaceContext.setSessionOverride("sandbox-session");
        PathGuard.setLocalFilesystemAccess(false);
        properties = configured();
    }
    @AfterEach void clear() {
        if (previousData == null) System.clearProperty("miniagent.data.dir"); else System.setProperty("miniagent.data.dir", previousData);
        WorkspaceContext.clearAll(); OwnerContext.clearCurrentUser(); Thread.interrupted();
    }
    @Test void fixedDigestOfflineNonRootWorkerNeverReceivesHostWritablePathsOrModelRuntimeOptions() {
        var executor = new ContainerSandboxExecutor(properties, new FakeRuntime());
        List<String> args = executor.createArguments("miniagent-sandbox-test", data.resolve("safe-input"), "echo command; rm -rf /anything");
        assertThat(args).contains("--pull=never", "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges:true",
                "65532:65532", "--pids-limit", "--cpus", "--memory-swap", "--init", "--no-healthcheck", IMAGE);
        assertThat(args.stream().filter(a -> a.startsWith("type=bind")).toList()).hasSize(2)
                .allSatisfy(mount -> assertThat(mount).contains("readonly,bind-propagation=rprivate"));
        assertThat(args).contains("/workspace:rw,nosuid,nodev,exec,size=128m,uid=65532,gid=65532,mode=0700");
        assertThat(args.getLast()).isEqualTo("/control/entrypoint.sh");
        assertThat(args).doesNotContain("echo command; rm -rf /anything");
        assertThat(args).doesNotContain("--privileged", "/var/run/docker.sock", "--network=host");
    }
    @Test void signedReceiptBindsActualOwnerSessionCurrentSourceAndExactCommand() throws Exception {
        var runtime = new FakeRuntime();
        var executor = new ContainerSandboxExecutor(properties, runtime);
        var result = executor.execute(params("python3 -m unittest"), workspace);
        assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
        var receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("exitCode").asInt()).isZero();
        assertThat(receipt.path("exit_code").asInt()).isZero();
        assertThat(receipt.path("workspaceWriteback").asBoolean()).isFalse();
        assertThat(receipt.path("sourceSnapshotSha256").asText()).isEqualTo(receipt.path("stagingSnapshotSha256").asText());
        assertThat(executor.verifyCurrentReceipt(result.legacyText(), "python3 -m unittest")).isTrue();
        assertThat(executor.verifyCurrentReceipt(result.legacyText(), "different command")).isFalse();
        WorkspaceContext.setSessionOverride("other-session");
        assertThat(executor.verifyCurrentReceipt(result.legacyText(), "python3 -m unittest")).isFalse();
        WorkspaceContext.setSessionOverride("sandbox-session"); OwnerContext.setCurrentUser(8L);
        assertThat(executor.verifyCurrentReceipt(result.legacyText(), "python3 -m unittest")).isFalse();
        OwnerContext.setCurrentUser(7L);
        Files.writeString(workspace.resolve("main.py"), "print('later version')\n");
        assertThat(executor.verifyCurrentReceipt(result.legacyText(), "python3 -m unittest")).isFalse();
    }

    @Test void confirmedNativeCancellationProducesTerminalReceiptWithoutRecoveryAuthorization() throws Exception {
        SandboxProperties nativeProperties = new SandboxProperties() {
            @Override public List<String> validationErrors() { return List.of(); }
            @Override public void requireValid() { }
        };
        nativeProperties.setMode("linux-bwrap");
        nativeProperties.setReceiptSigningKey("stable-test-signing-key-with-at-least-32-characters");
        LinuxBubblewrapBackend cancelledBackend = new LinuxBubblewrapBackend("Linux", "amd64",
                Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl")) {
            @Override public void probe(SandboxProperties ignored) { }
            @Override public ExecutionResult execute(WorkspaceSandbox staging, String command, int timeoutSeconds,
                                                     SandboxProperties ignored, String executionId,
                                                     Runnable markDispatched) {
                markDispatched.run();
                return new ExecutionResult(143, "cancelled by test", false, false, false, true, true);
            }
        };
        SandboxRunJournal journal = new SandboxRunJournal(nativeProperties, null, java.time.Clock.systemUTC());
        ContainerSandboxExecutor executor = new ContainerSandboxExecutor(nativeProperties, null, journal, cancelledBackend);

        ToolResult result = executor.execute(params("sleep 30"), workspace);

        assertThat(result.isSuccess()).isFalse();
        assertThat(executor.verifyRecoverableFailureReceipt(result.legacyText(), "sleep 30")).as(result.legacyText()).isFalse();
        var receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("status").asText()).isEqualTo("cancelled");
        assertThat(receipt.path("errorCode").asText()).isEqualTo("CANCELLED");
        assertThat(receipt.path("cancelled").asBoolean()).isTrue();
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(receipt.path("sourceUnchanged").asBoolean()).isTrue();
        // Cancellation is safe to feed into the planner's verified recovery path,
        // but is never advertised as a blind/direct tool replay.
        assertThat(receipt.path("retriable").asBoolean()).isFalse();
        assertThat(receipt.path("oomKilled").asBoolean()).isFalse();
        assertThat(journal.isBlocked()).isFalse();
        assertThat(Files.exists(data.resolve("sandbox-runs").resolve(
                receipt.path("executionId").asText() + ".json"))).isFalse();
    }

    @Test void preflightCancellationIsCleanedWithoutClaimingCommandDispatch() throws Exception {
        SandboxProperties nativeProperties = new SandboxProperties() {
            @Override public List<String> validationErrors() { return List.of(); }
            @Override public void requireValid() { }
        };
        nativeProperties.setMode("linux-bwrap");
        nativeProperties.setReceiptSigningKey("stable-test-signing-key-with-at-least-32-characters");
        LinuxBubblewrapBackend cancelledProbe = new LinuxBubblewrapBackend("Linux", "amd64",
                Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl")) {
            @Override public void probe(SandboxProperties ignored) throws IOException {
                Thread.currentThread().interrupt();
                throw new IOException("preflight interrupted");
            }
        };
        SandboxRunJournal journal = new SandboxRunJournal(nativeProperties, null, java.time.Clock.systemUTC());
        ContainerSandboxExecutor executor = new ContainerSandboxExecutor(nativeProperties, null, journal, cancelledProbe);

        ToolResult result = executor.execute(params("sleep 30"), workspace);

        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.CANCELLED);
        var receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("status").asText()).isEqualTo("cancelled");
        assertThat(receipt.path("cancelled").asBoolean()).isTrue();
        assertThat(receipt.path("dispatched").asBoolean()).isFalse();
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(journal.isBlocked()).isFalse();
        assertThat(Files.exists(data.resolve("sandbox-staging/run-" + receipt.path("executionId").asText()))).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test void journalFailureAfterKnownExecutionClearsTheRetryClaim() throws Exception {
        SandboxProperties nativeProperties = new SandboxProperties() {
            @Override public List<String> validationErrors() { return List.of(); }
            @Override public void requireValid() { }
        };
        nativeProperties.setMode("linux-bwrap");
        nativeProperties.setReceiptSigningKey("stable-test-signing-key-with-at-least-32-characters");
        LinuxBubblewrapBackend failedBackend = new LinuxBubblewrapBackend("Linux", "amd64",
                Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl")) {
            @Override public void probe(SandboxProperties ignored) { }
            @Override public ExecutionResult execute(WorkspaceSandbox staging, String command, int timeoutSeconds,
                                                     SandboxProperties ignored, String executionId,
                                                     Runnable markDispatched) {
                markDispatched.run();
                return new ExecutionResult(143, "cancelled by test", false, false, false, true, true);
            }
        };
        SandboxRunJournal journal = new SandboxRunJournal(nativeProperties, null, java.time.Clock.systemUTC()) {
            @Override public synchronized void complete(String id, boolean cleanupConfirmed) throws IOException {
                throw new IOException("simulated journal persistence failure");
            }
        };
        ContainerSandboxExecutor executor = new ContainerSandboxExecutor(nativeProperties, null, journal, failedBackend);

        ToolResult result = executor.execute(params("sleep 30"), workspace);

        var receipt = JSON.readTree(result.legacyText());
        assertThat(receipt.path("cleanupConfirmed").asBoolean()).isFalse();
        assertThat(receipt.path("errorCode").asText()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(receipt.path("retriable").asBoolean()).isFalse();
        assertThat(executor.verifyRecoverableFailureReceipt(result.legacyText(), "sleep 30")).isFalse();
    }

    @Test void durableReservationAndSourceHashExistBeforeTheContainerCanBeCreated() throws Exception {
        var runtime = new FakeRuntime();
        runtime.onCreate = input -> {
            try (var records = Files.list(data.resolve("sandbox-runs"))) {
                Path record = records.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
                var run = JSON.readTree(Files.readString(record));
                assertThat(run.path("state").asText()).isEqualTo("RUNNING");
                assertThat(run.path("sourceSnapshotSha256").asText()).matches("[a-f0-9]{64}");
                assertThat(run.path("expiresAtEpochMs").asLong()).isGreaterThan(System.currentTimeMillis());
                assertThat(Files.readString(input.getParent().resolve("control/command.sh")))
                        .isEqualTo("python3 -c 'print(\"quoted literal\")'\n");
            }
        };
        assertThat(new ContainerSandboxExecutor(properties, runtime)
                .execute(params("python3 -c 'print(\"quoted literal\")'"), workspace).isSuccess()).isTrue();
        try (var records = Files.list(data.resolve("sandbox-runs"))) {
            assertThat(records.filter(path -> path.toString().endsWith(".json")).toList()).isEmpty();
        }
    }
    @Test void hmacRejectsSelfReportedSuccessAndCanBeVerifiedByReplicasWithTheSameOperatorKey() throws Exception {
        var executor = new ContainerSandboxExecutor(properties, new FakeRuntime());
        String raw = executor.execute(params("echo test"), workspace).legacyText();
        ObjectNode forged = (ObjectNode) JSON.readTree(raw);
        forged.put("output", "model supplied replacement output");
        assertThat(executor.verifyCurrentReceipt(forged.toString(), "echo test")).isFalse();
        assertThat(new ContainerSandboxExecutor(properties, new FakeRuntime()).verifyCurrentReceipt(raw, "echo test")).isTrue();
        var different = configured(); different.setReceiptSigningKey("a-different-replica-key-with-32-characters");
        assertThat(new ContainerSandboxExecutor(different, new FakeRuntime()).verifyCurrentReceipt(raw, "echo test")).isFalse();
        assertThat(executor.verifyCurrentReceipt("{\"success\":true}", "echo test")).isFalse();
    }
    @Test void secretsAndGitCredentialsAreOmittedFromReadOnlyStagingAndOriginalsAreNeverRewritten() throws Exception {
        Files.writeString(workspace.resolve(".env"), "API_KEY=private-test-value");
        Files.writeString(workspace.resolve(".npmrc"), "//registry/:_authToken=private-test-value");
        Files.createDirectories(workspace.resolve(".git")); Files.writeString(workspace.resolve(".git/config"), "credential helper");
        var runtime = new FakeRuntime();
        runtime.onCreate = input -> {
            assertThat(Files.exists(input.resolve("main.py"))).isTrue();
            assertThat(Files.exists(input.resolve(".env"))).isFalse();
            assertThat(Files.exists(input.resolve(".npmrc"))).isFalse();
            assertThat(Files.exists(input.resolve(".git"))).isFalse();
        };
        var result = new ContainerSandboxExecutor(properties, runtime).execute(params("touch main.py"), workspace);
        assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
        assertThat(Files.readString(workspace.resolve("main.py"))).contains("source version one");
        assertThat(Files.readString(workspace.resolve(".env"))).contains("private-test-value");
        assertThat(result.legacyText()).doesNotContain("private-test-value");
    }
    @Test void timeoutKillsTheNamedContainerAndUnconfirmedCleanupBecomesUnknownWithoutRetry() {
        var runtime = new FakeRuntime(); runtime.run = new ContainerRuntime.Reply(-1, "partial output", 14, false, true, false, false);
        var result = new ContainerSandboxExecutor(properties, runtime).execute(params("sleep 100"), workspace);
        assertThat(result.status()).isEqualTo(ToolStatus.TIMEOUT);
        assertThat(result.data().path("cleanupConfirmed").asBoolean()).isTrue();
        assertThat(runtime.operations).contains("rm", "container");
        assertThat(result.retriable()).isFalse();
        runtime.cleanupPresent = true;
        var uncertain = new ContainerSandboxExecutor(properties, runtime).execute(params("sleep 100"), workspace);
        assertThat(uncertain.status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(uncertain.errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(uncertain.retriable()).isFalse();
    }
    @Test void oomExitAndMissingTerminalEvidenceNeverPass() {
        for (String state : List.of("{\"Running\":false,\"ExitCode\":137,\"OOMKilled\":true}",
                "{\"Running\":false,\"ExitCode\":7,\"OOMKilled\":false}", "{\"Running\":true}", "{}")) {
            var runtime = new FakeRuntime(); runtime.state = state;
            var result = new ContainerSandboxExecutor(properties, runtime).execute(params("run tests"), workspace);
            assertThat(result.isSuccess()).as(state).isFalse(); assertThat(result.retriable()).isFalse();
        }
    }
    @Test void sourceChangeDuringExecutionInvalidatesTheReceiptAndOversizedOutputStaysBounded() throws Exception {
        var runtime = new FakeRuntime();
        runtime.onRun = () -> Files.writeString(workspace.resolve("main.py"), "changed independently");
        runtime.run = new ContainerRuntime.Reply(0, "\"\\\n".repeat(5000), 15000, true, false, false, false);
        var result = new ContainerSandboxExecutor(properties, runtime).execute(params("check"), workspace);
        assertThat(result.isSuccess()).isFalse(); assertThat(result.errorCode()).isEqualTo(ToolErrorCode.CONFLICT);
        assertThat(result.data().path("sourceUnchanged").asBoolean()).isFalse();
        assertThat(result.legacyText().length()).isLessThanOrEqualTo(12_000);
        assertThat(JSON.readTree(result.legacyText()).isObject()).isTrue();
    }
    @Test void missingOwnerDisabledRuntimeAndOtherUsersWorkspacesCannotDispatch() throws Exception {
        var runtime = new FakeRuntime(); var executor = new ContainerSandboxExecutor(properties, runtime);
        Path other = Files.createDirectories(data.resolve("workspace/8"));
        assertThat(executor.execute(params("echo"), other).isSuccess()).isFalse();
        OwnerContext.clearCurrentUser(); assertThat(executor.execute(params("echo"), workspace).isSuccess()).isFalse();
        OwnerContext.setCurrentUser(7L); properties.setMode("disabled");
        assertThat(executor.execute(params("echo"), workspace).isSuccess()).isFalse();
        assertThat(runtime.operations).isEmpty();
    }
    @Test void legacyDockerModeCannotDispatchEvenWhenAnInjectedRuntimeIsAvailable() throws Exception {
        var runtime = new FakeRuntime();
        properties.setMode("docker");
        var result = new ContainerSandboxExecutor(properties, runtime).execute(params("echo must-not-run"), workspace);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.message()).contains("sandbox_exec is disabled");
        assertThat(runtime.operations).isEmpty();
        assertThat(properties.validationErrors()).anyMatch(error -> error.contains("Docker sandbox mode is retired"));
    }
    @Test void fileBudgetAndLinksFailBeforeContainerCreation() throws Exception {
        properties.setMaxInputBytes(4);
        var runtime = new FakeRuntime();
        assertThat(new ContainerSandboxExecutor(properties, runtime).execute(params("echo"), workspace).isSuccess()).isFalse();
        assertThat(runtime.operations).isEmpty();
        properties.setMaxInputBytes(64 * 1024 * 1024);
        try { Files.createSymbolicLink(workspace.resolve("escape"), data.resolve("outside")); }
        catch (UnsupportedOperationException | IOException denied) { return; }
        assertThat(new ContainerSandboxExecutor(properties, runtime).execute(params("echo"), workspace).isSuccess()).isFalse();
        assertThat(runtime.operations).isEmpty();
    }
    @Test void legacyDockerConfigurationIsRejectedAndTestRuntimeSettingsBindCorrectly() {
        var env = new MockEnvironment().withProperty("agent.tools.sandbox.mode", "test")
                .withProperty("agent.tools.sandbox.memory-mib", "768").withProperty("agent.tools.sandbox.workspace-mib", "192")
                .withProperty("agent.tools.sandbox.tmp-mib", "48").withProperty("agent.tools.sandbox.receipt-signing-key", "shared-key-with-at-least-thirty-two-characters");
        SandboxProperties bound = Binder.get(env).bind("agent.tools.sandbox", SandboxProperties.class).get();
        assertThat(bound.getMemoryMib()).isEqualTo(768); assertThat(bound.getWorkspaceMib()).isEqualTo(192); assertThat(bound.getTmpMib()).isEqualTo(48);
        assertThat(bound.validationErrors()).anyMatch(error -> error.contains("runtime-executable"));
        bound.setMode("docker");
        assertThat(bound.validationErrors()).anyMatch(error -> error.contains("Docker sandbox mode is retired"));
        bound.setMode("test");
        properties.setImage("busybox:latest"); assertThat(properties.validationErrors()).isNotEmpty();
        properties.setImage(IMAGE); properties.setRuntimeEndpoint("tcp://remote:2375"); assertThat(properties.validationErrors()).isNotEmpty();
    }
    @Test void sandboxDescriptorIsScopedNonIdempotentAndNeverSharesHostExecReadOnlyEscalation() {
        assertThat(ToolConcurrencyPolicy.sideEffectOf("sandbox_exec", "{\"command\":\"cat source\"}")).isEqualTo(ToolSideEffect.WRITE);
        assertThat(ToolConcurrencyPolicy.isIdempotent("sandbox_exec", "{}")).isFalse();
        assertThat(ToolConcurrencyPolicy.profileOf("sandbox_exec", "{\"timeout\":300}").outerGateSeconds()).isEqualTo(360);
        assertThat(ToolConcurrencyPolicy.profileOf("sandbox_exec").maxRetries()).isZero();
        assertThat(ToolConcurrencyPolicy.profileOf("sandbox_exec").timeoutRecovery()).isEqualTo(ToolTimeoutRecovery.ABORT);
    }
    private SandboxExecParams params(String command) { var result = new SandboxExecParams(); result.setCommand(command); return result; }
    private SandboxProperties configured() {
        var result = new SandboxProperties(); result.setMode("test"); result.setImage(IMAGE);
        result.setRuntimeExecutable(Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString());
        result.setRuntimeEndpoint(System.getProperty("os.name", "").toLowerCase().contains("win")
                ? "npipe:////./pipe/docker_engine" : "unix:///run/user/1000/docker.sock");
        result.setReceiptSigningKey("stable-test-signing-key-with-at-least-32-characters");
        return result;
    }
    @FunctionalInterface interface IoAction { void run() throws IOException; }
    @FunctionalInterface interface InputAction { void run(Path input) throws IOException; }
    static class FakeRuntime implements ContainerRuntime {
        final List<String> operations = new ArrayList<>();
        Reply run = ok("completed");
        String state = "{\"Running\":false,\"ExitCode\":0,\"OOMKilled\":false}";
        boolean cleanupPresent;
        IoAction onRun = () -> { };
        InputAction onCreate = input -> { };
        @Override public Reply call(List<String> args, Duration timeout, int captureBytes, int hardBytes) throws IOException {
            operations.add(args.getFirst());
            return switch (args.getFirst()) {
                case "image" -> ok("null");
                case "create" -> { String mount = args.get(args.indexOf("--mount") + 1); onCreate.run(Path.of(mount.substring("type=bind,src=".length(), mount.indexOf(",dst=")))); yield ok("a".repeat(64)); }
                case "start" -> { onRun.run(); yield run; }
                case "inspect" -> ok(state);
                case "rm" -> ok("removed");
                case "container" -> ok(cleanupPresent ? "a".repeat(64) : "");
                default -> throw new IOException("unexpected Docker control command");
            };
        }
        static Reply ok(String text) { return new Reply(0, text, text.length(), false, false, false, false); }
    }
}
