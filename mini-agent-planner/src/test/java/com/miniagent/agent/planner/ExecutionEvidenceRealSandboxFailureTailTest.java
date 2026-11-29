package com.miniagent.agent.planner;

import com.miniagent.agent.sandbox.ContainerRuntime;
import com.miniagent.agent.sandbox.ContainerSandboxExecutor;
import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.context.OwnerContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The actual sandbox must preserve failure details before envelope budgeting occurs. */
class ExecutionEvidenceRealSandboxFailureTailTest {
    private static final String COMMAND = "python3 -m unittest -v";
    private static final String ASSERTION = "AssertionError: expected interval [1, 6], got [1, 3]";

    @Test
    void ordinaryLongTestOutputRetainsItsFailureTailForRecovery(@TempDir Path data) throws Exception {
        verifyFailureTail(data, "test case progress\n".repeat(400) + ASSERTION);
    }

    @Test
    void jsonExpansionOfAnOtherwiseBoundedLogRetainsItsFailureTail(@TempDir Path data) throws Exception {
        verifyFailureTail(data, "\"".repeat(5_500) + ASSERTION);
    }

    @Test
    void shortFailureOutputStillReachesTheRecoveryObservation(@TempDir Path data) throws Exception {
        verifyFailureTail(data, "FAILED independent regression\n" + ASSERTION);
    }

    private static void verifyFailureTail(Path data, String output) throws Exception {
        String previousData = System.getProperty("miniagent.data.dir");
        Path previousRoot = WorkspaceContext.getRootOverride();
        String previousSession = WorkspaceContext.getSessionOverride();
        try (var ignored = OwnerContext.bind(new OwnerContext(7L, "default"))) {
            Path realData = data.toRealPath();
            System.setProperty("miniagent.data.dir", realData.toString());
            Path workspace = Files.createDirectories(realData.resolve("workspace/7")).toRealPath();
            Files.writeString(workspace.resolve("main.py"), "print('source needing repair')\n");
            WorkspaceContext.setRootOverride(workspace);
            WorkspaceContext.setSessionOverride("real-failure-tail-session");
            var properties = new SandboxProperties();
            properties.setMode("test");
            properties.setRuntimeEndpoint("unix:///run/user/1000/docker.sock");
            properties.setImage("busybox@sha256:" + "a".repeat(64));
            properties.setRuntimeExecutable(Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString());
            properties.setReceiptSigningKey("failure-tail-test-operator-key-with-at-least-32-characters");
            ContainerRuntime runtime = (arguments, timeout, captureBytes, hardBytes) -> reply(switch (arguments.getFirst()) {
                case "image" -> "null";
                case "create" -> "a".repeat(64);
                case "start" -> output;
                case "inspect" -> "{\"Running\":false,\"ExitCode\":1,\"OOMKilled\":false}";
                case "rm", "container" -> "";
                default -> throw new IOException("Unexpected Docker control operation");
            });
            var params = new SandboxExecParams();
            params.setCommand(COMMAND);
            var failure = new ContainerSandboxExecutor(properties, runtime).execute(params, workspace);
            assertThat(failure.status()).isEqualTo(ToolStatus.FAILED);
            assertThat(failure.errorCode()).isEqualTo(ToolErrorCode.EXECUTION_FAILED);
            String raw = failure.legacyText();
            var call = ToolExecutionRequest.builder().id("test").name("sandbox_exec")
                    .arguments("{\"command\":\"" + COMMAND + "\"}").build();
            String envelope = ExecutionEvidence.build("sandbox command exited with 1", List.of(
                    AiMessage.from(call), ToolExecutionResultMessage.from("test", "sandbox_exec", raw)));
            ExecutionEvidence evidence = ExecutionEvidence.fromEnvelope(envelope);
            assertThat(raw.length()).isLessThanOrEqualTo(12_000);
            assertThat(envelope.length()).isLessThanOrEqualTo(11_200);
            assertThat(evidence.observations()).hasSize(1);
            SoftAssertions checks = new SoftAssertions();
            checks.assertThat(raw.contains(ASSERTION))
                    .as("Real sandbox receipt must retain the final assertion (runtime output chars=%s)", output.length())
                    .isTrue();
            checks.assertThat(evidence.observations().getFirst().receipt().contains(ASSERTION))
                    .as("Recovery observation must contain the actual failing assertion")
                    .isTrue();
            checks.assertAll();
        } finally {
            if (previousData == null) System.clearProperty("miniagent.data.dir");
            else System.setProperty("miniagent.data.dir", previousData);
            WorkspaceContext.setRootOverride(previousRoot);
            WorkspaceContext.setSessionOverride(previousSession);
        }
    }

    private static ContainerRuntime.Reply reply(String output) {
        return new ContainerRuntime.Reply(0, output, output.length(), false, false, false, false);
    }
}
