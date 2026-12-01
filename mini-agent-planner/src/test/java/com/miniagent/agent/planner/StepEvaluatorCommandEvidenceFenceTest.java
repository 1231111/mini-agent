package com.miniagent.agent.planner;

import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.tool.ToolStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Admission checks; real signed receipt/snapshot races are covered by the planning loop acceptance suite. */
class StepEvaluatorCommandEvidenceFenceTest {
    private static final String COMMAND = "python3 -m unittest";
    private static final String RECEIPT = "{\"success\":true,\"exit_code\":0,\"kind\":\"SANDBOX_EXECUTION\"}";
    private static final ManagedSandboxProofRef PROOF = new ManagedSandboxProofRef(1, ManagedSandboxProofRef.Outcome.SUCCESS,
            new SandboxExecutionIdentity("tenant-1", "7", "session-1",
                    SandboxValidationContext.executionId("tenant-1", 7L, "session-1", "execution-1"),
                    UUID.fromString("2ecb2243-d05b-4db4-b366-52002b14852e")),
            "a".repeat(64), "b".repeat(64), "c".repeat(64), "provider-1", "d".repeat(64),
            "e".repeat(64), 4, Map.of());
    private SandboxValidationContext.Scope validationScope;

    @BeforeEach void bindTrustedScope() {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-1");
        WorkspaceContext.setSessionOverride("session-1");
        validationScope = SandboxValidationContext.bind(PROOF.identity().executionId());
    }

    @AfterEach void clearTrustedScope() {
        if (validationScope != null) validationScope.close();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test
    void rejectsProofThatBecomesStaleAfterTheOriginalGraphEvaluation() {
        ManagedSandboxValidationVerifier verifier = mock(ManagedSandboxValidationVerifier.class);
        LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
        StepEvaluator evaluator = evaluator(verifier, judge);
        when(verifier.verify(PROOF, COMMAND)).thenReturn(true, false);
        TaskGraph graph = graph(node());

        assertThat(evaluator.evaluateGraph(null, graph).ok()).isTrue();
        StepEvaluator.GraphEval rejected = evaluator.revalidateCommandEvidence(graph);

        assertThat(rejected.ok()).isFalse();
        assertThat(rejected.nodeId()).isEqualTo("test");
        assertThat(rejected.reason()).contains("当前源码快照");
        verify(verifier, times(2)).verify(PROOF, COMMAND);
        verifyNoInteractions(judge);
    }

    @Test
    void currentCommandProofCanBeRevalidatedWithoutRepeatingSemanticJudges() {
        ManagedSandboxValidationVerifier verifier = mock(ManagedSandboxValidationVerifier.class);
        LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
        StepEvaluator evaluator = evaluator(verifier, judge);
        when(verifier.verify(PROOF, COMMAND)).thenReturn(true);
        TaskNode command = node().withDoneWhen(new DoneWhen(DoneWhen.COMMAND, COMMAND, "",
                List.of("The independent tests cover the requested behavior")));

        assertThat(evaluator.revalidateCommandEvidence(graph(command)).ok()).isTrue();

        verify(verifier).verify(PROOF, COMMAND);
        verifyNoInteractions(judge);
    }

    @Test
    void commandCannotPassWithoutPersistedReceiptOrServerVerifier() {
        StepEvaluator evaluator = evaluator(null, null);
        assertThat(evaluator.revalidateCommandEvidence(graph(node())).ok()).isFalse();
        assertThat(evaluator.revalidateCommandEvidence(graph(node().withOutput(RECEIPT, Map.of()))).ok())
                .isFalse();
        TaskNode differentCommand = node().withOutput(RECEIPT,
                Map.of("__command_receipt", "{\"tool\":\"sandbox_exec\",\"command\":\"echo success\"}"));
        assertThat(evaluator.revalidateCommandEvidence(graph(differentCommand)).ok()).isFalse();
    }

    @Test
    void hostTestReceiptCannotCertifyCurrentCodeAndArbitraryCommandsRemainSupported() {
        StepEvaluator evaluator = evaluator(null, null);
        TaskNode hostTest = node().withOutput(RECEIPT,
                Map.of("__command_receipt", "{\"tool\":\"exec_command\",\"command\":\"" + COMMAND + "\"}"));

        StepEvaluator.GraphEval rejectedTest = evaluator.revalidateCommandEvidence(graph(hostTest));
        assertThat(rejectedTest.ok()).isFalse();
        assertThat(rejectedTest.reason()).contains("未绑定当前源码快照");

        TaskNode informational = new TaskNode("status", "Read status", "shell", List.of(), List.of(), List.of(),
                TaskNodeStatus.SUCCESS, 90, DoneWhen.command("git status --short"), "", "", 0, "exit_code=0\nclean")
                .withToolStatus(ToolStatus.SUCCESS).withOutput("exit_code=0\nclean",
                        Map.of("__command_receipt", "{\"tool\":\"exec_command\",\"command\":\"git status --short\"}"));
        assertThat(evaluator.revalidateCommandEvidence(graph(informational)).ok()).isTrue();
    }

    @Test
    void unsuccessfulStateCannotReuseAnEarlierSuccessfulCommandBody() {
        ManagedSandboxValidationVerifier verifier = mock(ManagedSandboxValidationVerifier.class);
        when(verifier.verify(PROOF, COMMAND)).thenReturn(true);
        StepEvaluator evaluator = evaluator(verifier, null);
        assertThat(evaluator.revalidateCommandEvidence(graph(node().withStatus(TaskNodeStatus.RUNNING))).ok())
                .isFalse();
        assertThat(evaluator.revalidateCommandEvidence(graph(node().withToolStatus(ToolStatus.UNKNOWN))).ok())
                .isFalse();
        assertThat(evaluator.revalidateCommandEvidence(graph(node().withOutput("exit_code=1"))).ok()).isFalse();
        verifyNoInteractions(verifier);
    }

    @Test
    void emptyGraphFailsAndGraphWithoutCommandsNeedsNoCommandProof() {
        StepEvaluator evaluator = evaluator(null, null);
        assertThat(evaluator.revalidateCommandEvidence(null).ok()).isFalse();
        assertThat(evaluator.revalidateCommandEvidence(new TaskGraph(List.of())).ok()).isFalse();
        TaskNode note = new TaskNode("note", "Findings", "deliver", List.of(), List.of(), List.of(),
                TaskNodeStatus.PENDING, 50, DoneWhen.note(), "", "", 0, "");
        assertThat(evaluator.revalidateCommandEvidence(graph(note)).ok()).isTrue();
    }

    private static StepEvaluator evaluator(ManagedSandboxValidationVerifier verifier, LlmJudgeTodoValidator judge) {
        StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);
        ReflectionTestUtils.setField(evaluator, "managedSandboxValidationVerifier", verifier);
        return evaluator;
    }

    private static TaskNode node() {
        return new TaskNode("test", "Independent tests", "shell", List.of(), List.of(), List.of(),
                TaskNodeStatus.SUCCESS, 90, DoneWhen.command(COMMAND), "", "", 0, RECEIPT)
                .withToolStatus(ToolStatus.SUCCESS).withOutput(RECEIPT,
                        Map.of("__command_receipt", "{\"tool\":\"sandbox_exec\",\"command\":\"" + COMMAND + "\"}",
                                "__sandbox_proof", PROOF.toJson()));
    }

    private static TaskGraph graph(TaskNode node) {
        return new TaskGraph(List.of(node));
    }
}
