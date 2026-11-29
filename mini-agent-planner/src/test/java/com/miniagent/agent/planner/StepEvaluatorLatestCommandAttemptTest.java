package com.miniagent.agent.planner;

import com.miniagent.agent.sandbox.ContainerRuntime;
import com.miniagent.agent.sandbox.ContainerSandboxExecutor;
import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Real signed sandbox receipts; only Docker's control plane is simulated. */
class StepEvaluatorLatestCommandAttemptTest {
    private static final String COMMAND = "python3 -m unittest -v";
    private static final String ARGUMENTS = "{\"command\":\"" + COMMAND + "\"}";

    @Test
    void latestFailedAttemptCannotBeHiddenByEarlierSignedSuccessAndLaterTodo(@TempDir Path data) throws Exception {
        withSandbox(data, (executor, runtime, workspace) -> {
            ToolResult earlierSuccess = run(executor, workspace);
            assertThat(executor.verifyCurrentReceipt(earlierSuccess.legacyText(), COMMAND)).isTrue();
            runtime.exitCode = 1;
            ToolResult latestFailure = run(executor, workspace);
            assertThat(latestFailure.status()).isEqualTo(ToolStatus.FAILED);
            List<StepEvaluator.CommandReceipt> receipts = List.of(receipt(earlierSuccess), receipt(latestFailure));
            StepEvaluator.EvalResult evaluated = evaluator(executor).evaluate(node(), successfulTodo(),
                    earlierSuccess.legacyText(), receipts);
            assertThat(evaluated.ok()).as("The latest real verifier failed; todo success cannot restore old proof").isFalse();
            assertThat(StepEvaluator.matchingCommandReceipt(receipts, COMMAND)).isNull();
        });
    }

    @Test
    void latestUnknownAttemptCannotFallBackToAnEarlierSignedSuccess(@TempDir Path data) throws Exception {
        withSandbox(data, (executor, runtime, workspace) -> {
            ToolResult earlierSuccess = run(executor, workspace);
            assertThat(executor.verifyCurrentReceipt(earlierSuccess.legacyText(), COMMAND)).isTrue();
            runtime.cleanupPresent = true;
            ToolResult latestUnknown = run(executor, workspace);
            assertThat(latestUnknown.status()).isEqualTo(ToolStatus.UNKNOWN);
            List<StepEvaluator.CommandReceipt> receipts = List.of(receipt(earlierSuccess), receipt(latestUnknown));
            assertThat(StepEvaluator.matchingCommandReceipt(receipts, COMMAND))
                    .as("An unresolved latest sandbox attempt cannot reuse old success").isNull();
            assertThat(evaluator(executor).evaluate(node(), successfulTodo(), earlierSuccess.legacyText(), receipts).ok())
                    .isFalse();
        });
    }

    @Test
    void latestTimeoutAttemptCannotFallBackToAnEarlierSignedSuccess(@TempDir Path data) throws Exception {
        withSandbox(data, (executor, runtime, workspace) -> {
            ToolResult earlierSuccess = run(executor, workspace);
            assertThat(executor.verifyCurrentReceipt(earlierSuccess.legacyText(), COMMAND)).isTrue();
            runtime.timedOut = true;
            ToolResult latestTimeout = run(executor, workspace);
            assertThat(latestTimeout.status()).isEqualTo(ToolStatus.TIMEOUT);
            List<StepEvaluator.CommandReceipt> receipts = List.of(receipt(earlierSuccess), receipt(latestTimeout));
            assertThat(StepEvaluator.matchingCommandReceipt(receipts, COMMAND))
                    .as("The latest timed out verifier cannot reuse old success").isNull();
            assertThat(evaluator(executor).evaluate(node(), successfulTodo(), earlierSuccess.legacyText(), receipts).ok())
                    .isFalse();
        });
    }

    @Test
    void onlySignedAndCleanedSandboxTimeoutIsRecoverable(@TempDir Path data) throws Exception {
        withSandbox(data, (executor, runtime, workspace) -> {
            runtime.timedOut = true;
            ToolResult timedOut = run(executor, workspace);

            assertThat(timedOut.status()).isEqualTo(ToolStatus.TIMEOUT);
            assertThat(executor.verifyRecoverableFailureReceipt(timedOut.legacyText(), COMMAND)).isTrue();
            assertThat(executor.verifyCurrentReceipt(timedOut.legacyText(), COMMAND)).isFalse();
            String tampered = timedOut.legacyText().replace("\"cleanupConfirmed\":true", "\"cleanupConfirmed\":false");
            assertThat(executor.verifyRecoverableFailureReceipt(tampered, COMMAND)).isFalse();
        });
    }

    @Test
    void latestSuccessfulAttemptCanReplaceARealEarlierFailure(@TempDir Path data) throws Exception {
        withSandbox(data, (executor, runtime, workspace) -> {
            runtime.exitCode = 1;
            ToolResult earlierFailure = run(executor, workspace);
            runtime.exitCode = 0;
            ToolResult latestSuccess = run(executor, workspace);
            assertThat(executor.verifyCurrentReceipt(latestSuccess.legacyText(), COMMAND)).isTrue();
            List<StepEvaluator.CommandReceipt> receipts = List.of(receipt(earlierFailure), receipt(latestSuccess));
            assertThat(StepEvaluator.matchingCommandReceipt(receipts, COMMAND)).isSameAs(receipts.getLast());
            assertThat(evaluator(executor).evaluate(node(), successfulTodo(), latestSuccess.legacyText(), receipts).ok())
                    .isTrue();
        });
    }

    private static StepEvaluator evaluator(ContainerSandboxExecutor executor) {
        var evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
        ReflectionTestUtils.setField(evaluator, "sandboxExecutor", executor);
        return evaluator;
    }

    private static TaskNode node() {
        return new TaskNode("test", "independent tests", "shell", List.of(), List.of(), List.of(),
                TaskNodeStatus.RUNNING, 90, DoneWhen.command(COMMAND), "sandbox_exec", Map.of("command", COMMAND),
                "", List.of(), "", 0, "");
    }

    private static ToolResult successfulTodo() {
        return ToolResult.success("{\"success\":true,\"action\":\"list\",\"items\":[]}");
    }

    private static StepEvaluator.CommandReceipt receipt(ToolResult result) {
        return new StepEvaluator.CommandReceipt("sandbox_exec", ARGUMENTS, result);
    }

    private static ToolResult run(ContainerSandboxExecutor executor, Path workspace) {
        var params = new SandboxExecParams();
        params.setCommand(COMMAND);
        return executor.execute(params, workspace);
    }

    private static void withSandbox(Path data, ReceiptCheck check) throws Exception {
        String previousData = System.getProperty("miniagent.data.dir");
        Path previousRoot = WorkspaceContext.getRootOverride();
        String previousSession = WorkspaceContext.getSessionOverride();
        try (var ignored = OwnerContext.bind(new OwnerContext(7L, "default"))) {
            Path realData = data.toRealPath();
            System.setProperty("miniagent.data.dir", realData.toString());
            Path workspace = Files.createDirectories(realData.resolve("workspace/7")).toRealPath();
            Files.writeString(workspace.resolve("main.py"), "print('verified source')\n");
            WorkspaceContext.setRootOverride(workspace);
            WorkspaceContext.setSessionOverride("latest-command-session");
            var properties = new SandboxProperties();
            properties.setMode("test");
            properties.setRuntimeEndpoint("unix:///run/user/1000/docker.sock");
            properties.setImage("busybox@sha256:" + "a".repeat(64));
            properties.setRuntimeExecutable(Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString());
            properties.setReceiptSigningKey("latest-command-test-operator-key-with-at-least-32-characters");
            FakeRuntime runtime = new FakeRuntime();
            check.verify(new ContainerSandboxExecutor(properties, runtime), runtime, workspace);
        } finally {
            if (previousData == null) System.clearProperty("miniagent.data.dir");
            else System.setProperty("miniagent.data.dir", previousData);
            WorkspaceContext.setRootOverride(previousRoot);
            WorkspaceContext.setSessionOverride(previousSession);
        }
    }

    private static final class FakeRuntime implements ContainerRuntime {
        int exitCode;
        boolean timedOut;
        boolean cleanupPresent;

        @Override
        public Reply call(List<String> arguments, Duration timeout, int captureBytes, int hardBytes) throws IOException {
            return switch (arguments.getFirst()) {
                case "image" -> reply("null");
                case "create" -> reply("a".repeat(64));
                case "start" -> timedOut ? new Reply(-1, "partial test output", 19, false, true, false, false)
                        : reply(exitCode == 0 ? "all tests passed" : "AssertionError: expected 2, got 1");
                case "inspect" -> reply("{\"Running\":false,\"ExitCode\":" + exitCode + ",\"OOMKilled\":false}");
                case "rm" -> reply("");
                case "container" -> reply(cleanupPresent ? "a".repeat(64) : "");
                default -> throw new IOException("Unexpected Docker control operation");
            };
        }

        private static Reply reply(String output) {
            return new Reply(0, output, output.length(), false, false, false, false);
        }
    }

    @FunctionalInterface
    private interface ReceiptCheck {
        void verify(ContainerSandboxExecutor executor, FakeRuntime runtime, Path workspace) throws Exception;
    }
}
