package com.miniagent.agent.planner;

import com.miniagent.agent.sandbox.ContainerSandboxExecutor;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Tests the admission boundary; actual HMAC/snapshot/OCI checks are in the tools acceptance suite. */
class StepEvaluatorSandboxReceiptTest {
    private static final String COMMAND = "python3 -m unittest";
    private static final String RECEIPT = "{\"success\":true,\"exit_code\":0,\"kind\":\"SANDBOX_EXECUTION\"}";
    private static TaskNode node() {
        return new TaskNode("test", "independent tests", "shell", List.of(), List.of(), List.of(),
                TaskNodeStatus.SUCCESS, 90, DoneWhen.command(COMMAND), "", "", 0, RECEIPT)
                .withToolStatus(ToolStatus.SUCCESS)
                .withOutput(RECEIPT, Map.of("__command_receipt", "{\"tool\":\"sandbox_exec\",\"command\":\"" + COMMAND + "\"}"));
    }
    @Test void commandReceiptCannotPassWithoutServerVerifier() {
        var evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
        assertThat(evaluator.evaluate(node(), ToolResult.success(RECEIPT), RECEIPT, "sandbox_exec",
                "{\"command\":\"" + COMMAND + "\"}").ok()).isFalse();
        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(node()))).ok()).isFalse();
    }
    @Test void finalGraphRevalidatesCurrentSourceAndCannotReuseAStaleSuccess() {
        var evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
        var verifier = mock(ContainerSandboxExecutor.class);
        ReflectionTestUtils.setField(evaluator, "sandboxExecutor", verifier);
        when(verifier.verifyCurrentReceipt(RECEIPT, COMMAND)).thenReturn(true, false);
        assertThat(evaluator.evaluate(node(), ToolResult.success(RECEIPT), RECEIPT, "sandbox_exec",
                "{\"command\":\"" + COMMAND + "\"}").ok()).isTrue();
        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(node()))).ok()).isFalse();
        verify(verifier, times(2)).verifyCurrentReceipt(RECEIPT, COMMAND);
    }
    @Test void sandboxRunsOnlyTheFrozenIndependentCommand() {
        var policy = new ProposalTurnPolicy(List.of("sandbox_exec"), true, "test", Set.of(), 0,
                Set.of(), COMMAND, new ProposalTurnPolicy.ProgressGuard());
        assertThat(policy.denyToolInvocation("sandbox_exec", "{\"command\":\"" + COMMAND + "\"}")).isNull();
        assertThat(policy.denyToolInvocation("sandbox_exec", "{\"command\":\"echo SUCCESS\"}"))
                .contains("只允许运行本节点声明的验收命令");
    }
}
