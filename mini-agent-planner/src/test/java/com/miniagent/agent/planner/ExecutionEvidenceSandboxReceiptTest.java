package com.miniagent.agent.planner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.sandbox.ContainerRuntime;
import com.miniagent.agent.sandbox.ContainerSandboxExecutor;
import com.miniagent.agent.sandbox.SandboxProperties;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.context.OwnerContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Real executor signatures and source checks, with only the Docker control plane faked. */
class ExecutionEvidenceSandboxReceiptTest {
    private static final String COMMAND = "python3 -m unittest";
    private static final String ARGUMENTS = "{\"command\":\"" + COMMAND + "\"}";

    @Test
    void shrinkingClaimsKeepsTheExactSignedSuccessVerifiable(@TempDir Path data) throws Exception {
        withSandbox(data, "all tests passed", (executor, raw) -> {
            String encoded = evidence("\"".repeat(8_000), raw);
            ExecutionEvidence parsed = ExecutionEvidence.fromEnvelope(encoded);
            assertThat(encoded.length()).isLessThanOrEqualTo(11_200);
            assertThat(parsed.observations()).hasSize(1);
            ExecutionEvidence.Observation observation = parsed.observations().get(0);
            assertThat(observation.receipt()).isEqualTo(raw);
            assertThat(observation.truncated()).isFalse();
            assertThat(executor.verifyCurrentReceipt(observation.receipt(), COMMAND)).isTrue();
            assertThat(parsed.completeness().complete()).isFalse();
            assertThat(parsed.completeness().truncated()).isTrue();
        });
    }

    @Test
    void aPartialCopyOfAGenuineSignedSuccessCannotPassReceiptVerification(@TempDir Path data) throws Exception {
        withSandbox(data, "\"".repeat(3_000) + "all tests passed", (executor, raw) -> {
            String encoded = evidence("", raw);
            ExecutionEvidence parsed = ExecutionEvidence.fromEnvelope(encoded);
            assertThat(encoded.length()).isLessThanOrEqualTo(11_200);
            assertThat(parsed.observations()).hasSize(1);
            ExecutionEvidence.Observation observation = parsed.observations().get(0);
            assertThat(observation.success()).isTrue(); // original tool outcome stays factual
            assertThat(observation.truncated()).isTrue();
            var diagnostic = new ObjectMapper().readTree(observation.receipt());
            assertThat(diagnostic.path("diagnosticOnly").asBoolean()).isTrue();
            assertThat(diagnostic.path("success").asBoolean()).isFalse();
            assertThat(diagnostic.path("originalSuccess").asBoolean()).isTrue();
            assertThat(diagnostic.has("receiptHmacSha256")).isFalse();
            assertThat(executor.verifyCurrentReceipt(observation.receipt(), COMMAND)).isFalse();
            assertThat(parsed.completeness().complete()).isFalse();
            assertThat(parsed.completeness().truncated()).isTrue();
        });
    }

    private static String evidence(String claims, String raw) {
        var call = ToolExecutionRequest.builder().id("test").name("sandbox_exec").arguments(ARGUMENTS).build();
        return ExecutionEvidence.build(claims, List.of(AiMessage.from(call),
                ToolExecutionResultMessage.from("test", "sandbox_exec", raw)));
    }

    private static void withSandbox(Path data, String output, ReceiptCheck check) throws Exception {
        String previousData = System.getProperty("miniagent.data.dir");
        Path previousRoot = WorkspaceContext.getRootOverride();
        String previousSession = WorkspaceContext.getSessionOverride();
        try (var ignored = OwnerContext.bind(new OwnerContext(7L, "default"))) {
            Path realData = data.toRealPath();
            System.setProperty("miniagent.data.dir", realData.toString());
            Path workspace = Files.createDirectories(realData.resolve("workspace/7")).toRealPath();
            Files.writeString(workspace.resolve("main.py"), "print('verified source')\n");
            WorkspaceContext.setRootOverride(workspace);
            WorkspaceContext.setSessionOverride("evidence-session");
            var properties = new SandboxProperties();
            properties.setMode("test");
            properties.setRuntimeEndpoint("unix:///run/user/1000/docker.sock");
            properties.setImage("busybox@sha256:" + "a".repeat(64));
            properties.setRuntimeExecutable(Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString());
            properties.setReceiptSigningKey("evidence-test-operator-key-with-at-least-32-characters");
            ContainerRuntime runtime = (arguments, timeout, captureBytes, hardBytes) -> reply(switch (arguments.getFirst()) {
                case "image" -> "null";
                case "create" -> "a".repeat(64);
                case "start" -> output;
                case "inspect" -> "{\"Running\":false,\"ExitCode\":0,\"OOMKilled\":false}";
                case "rm", "container" -> "";
                default -> throw new IOException("Unexpected Docker operation");
            });
            var executor = new ContainerSandboxExecutor(properties, runtime);
            var params = new SandboxExecParams();
            params.setCommand(COMMAND);
            var result = executor.execute(params, workspace);
            assertThat(result.isSuccess()).as(result.legacyText()).isTrue();
            String raw = result.legacyText();
            assertThat(executor.verifyCurrentReceipt(raw, COMMAND)).isTrue();
            check.verify(executor, raw);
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

    @FunctionalInterface
    private interface ReceiptCheck {
        void verify(ContainerSandboxExecutor executor, String raw) throws Exception;
    }
}
