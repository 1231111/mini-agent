package com.miniagent.agent.planner;

import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Tests the managed authority boundary; verifier unit tests cover durable resolution and source snapshots. */
class StepEvaluatorSandboxReceiptTest {
    private static final String COMMAND = "python3 -m unittest";
    private static final String RECEIPT = "{\"success\":true,\"exit_code\":0,\"kind\":\"SANDBOX_EXECUTION\"}";
    private static TaskNode node() {
        return new TaskNode("test", "independent tests", "shell", List.of(), List.of(), List.of(),
                TaskNodeStatus.SUCCESS, 90, DoneWhen.command(COMMAND), "", "", 0, RECEIPT)
                .withToolStatus(ToolStatus.SUCCESS)
                .withOutput(RECEIPT, Map.of("__command_receipt", "{\"tool\":\"sandbox_exec\",\"command\":\"" + COMMAND + "\"}"));
    }
    private SandboxValidationContext.Scope validationScope;

    @BeforeEach void bindTrustedScope() {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-1");
        WorkspaceContext.setSessionOverride("session-1");
        validationScope = SandboxValidationContext.bind(proof().identity().executionId());
    }

    @AfterEach void clearTrustedScope() {
        if (validationScope != null) validationScope.close();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }
    @Test void commandReceiptCannotPassWithoutServerVerifier() {
        var evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
        assertThat(evaluator.evaluate(node(), ToolResult.success(RECEIPT), RECEIPT, "sandbox_exec",
                "{\"command\":\"" + COMMAND + "\"}").ok()).isFalse();
        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(node()))).ok()).isFalse();
    }
    @Test void finalGraphRevalidatesCurrentSourceAndCannotReuseAStaleSuccess() {
        var evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
        var verifier = mock(ManagedSandboxValidationVerifier.class);
        ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", verifier);
        ManagedSandboxProofRef proof = proof();
        when(verifier.verify(proof, COMMAND)).thenReturn(true, false);
        TaskNode persisted = node().withOutput(RECEIPT,
                Map.of("__command_receipt", "{\"tool\":\"sandbox_exec\",\"command\":\"" + COMMAND + "\"}",
                        "__sandbox_proof", proof.toJson()));
        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(persisted))).ok()).isTrue();
        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(persisted))).ok()).isFalse();
        verify(verifier, times(2)).verify(proof, COMMAND);
    }
    @Test void aLegacyReceiptCannotCreateAnOpaqueProofEvenWithTheVerifierInstalled() {
        var evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
        var verifier = mock(ManagedSandboxValidationVerifier.class);
        ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", verifier);
        assertThat(evaluator.evaluate(node(), ToolResult.success(RECEIPT), RECEIPT, "sandbox_exec",
                "{\"command\":\"" + COMMAND + "\"}").ok()).isFalse();
        assertThat(evaluator.evaluateGraph(null, new TaskGraph(List.of(node()))).ok()).isFalse();
        verifyNoInteractions(verifier);
    }
    @Test void sandboxRunsOnlyTheFrozenIndependentCommand() {
        var policy = new ProposalTurnPolicy(List.of("sandbox_exec"), true, "test", Set.of(), 0,
                Set.of(), COMMAND, new ProposalTurnPolicy.ProgressGuard());
        assertThat(policy.denyToolInvocation("sandbox_exec", "{\"command\":\"" + COMMAND + "\"}")).isNull();
        assertThat(policy.denyToolInvocation("sandbox_exec", "{\"command\":\"echo SUCCESS\"}"))
                .contains("只允许运行本节点声明的验收命令");
    }

    private static ManagedSandboxProofRef proof() {
        return new ManagedSandboxProofRef(1, ManagedSandboxProofRef.Outcome.SUCCESS,
                new SandboxExecutionIdentity("tenant-1", "7", "session-1",
                        SandboxValidationContext.executionId("tenant-1", 7L, "session-1", "execution-1"),
                        UUID.fromString("2ecb2243-d05b-4db4-b366-52002b14852e")),
                "a".repeat(64), "b".repeat(64), "c".repeat(64), "provider-1", "d".repeat(64),
                "e".repeat(64), 4, Map.of());
    }
}
