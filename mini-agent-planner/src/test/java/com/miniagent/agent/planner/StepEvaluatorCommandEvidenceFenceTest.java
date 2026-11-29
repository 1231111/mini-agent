package com.miniagent.agent.planner;

import com.miniagent.agent.sandbox.ContainerSandboxExecutor;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.tool.ToolStatus;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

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

    @Test
    void rejectsProofThatBecomesStaleAfterTheOriginalGraphEvaluation() {
        ContainerSandboxExecutor verifier = mock(ContainerSandboxExecutor.class);
        LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
        StepEvaluator evaluator = evaluator(verifier, judge);
        when(verifier.verifyCurrentReceipt(RECEIPT, COMMAND)).thenReturn(true, false);
        TaskGraph graph = graph(node());

        assertThat(evaluator.evaluateGraph(null, graph).ok()).isTrue();
        StepEvaluator.GraphEval rejected = evaluator.revalidateCommandEvidence(graph);

        assertThat(rejected.ok()).isFalse();
        assertThat(rejected.nodeId()).isEqualTo("test");
        assertThat(rejected.reason()).contains("当前源码快照");
        verify(verifier, times(2)).verifyCurrentReceipt(RECEIPT, COMMAND);
        verifyNoInteractions(judge);
    }

    @Test
    void currentCommandProofCanBeRevalidatedWithoutRepeatingSemanticJudges() {
        ContainerSandboxExecutor verifier = mock(ContainerSandboxExecutor.class);
        LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
        StepEvaluator evaluator = evaluator(verifier, judge);
        when(verifier.verifyCurrentReceipt(RECEIPT, COMMAND)).thenReturn(true);
        TaskNode command = node().withDoneWhen(new DoneWhen(DoneWhen.COMMAND, COMMAND, "",
                List.of("The independent tests cover the requested behavior")));

        assertThat(evaluator.revalidateCommandEvidence(graph(command)).ok()).isTrue();

        verify(verifier).verifyCurrentReceipt(RECEIPT, COMMAND);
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
        ContainerSandboxExecutor verifier = mock(ContainerSandboxExecutor.class);
        when(verifier.verifyCurrentReceipt(RECEIPT, COMMAND)).thenReturn(true);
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

    private static StepEvaluator evaluator(ContainerSandboxExecutor verifier, LlmJudgeTodoValidator judge) {
        StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);
        ReflectionTestUtils.setField(evaluator, "sandboxExecutor", verifier);
        return evaluator;
    }

    private static TaskNode node() {
        return new TaskNode("test", "Independent tests", "shell", List.of(), List.of(), List.of(),
                TaskNodeStatus.SUCCESS, 90, DoneWhen.command(COMMAND), "", "", 0, RECEIPT)
                .withToolStatus(ToolStatus.SUCCESS).withOutput(RECEIPT,
                        Map.of("__command_receipt", "{\"tool\":\"sandbox_exec\",\"command\":\"" + COMMAND + "\"}"));
    }

    private static TaskGraph graph(TaskNode node) {
        return new TaskGraph(List.of(node));
    }
}
