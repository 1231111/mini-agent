package com.miniagent.agent.planner;

import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.ToolResult;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StepEvaluatorFileReadEvidenceTest {
    private static final String CHECK = "先搜索定位，再读取命中区域并说明单人逻辑";
    private static final String CLAIM = "已梳理入口和单人逻辑；当前没有搜索工具，采用 char_offset 分段读取。";
    private final LlmJudgeTodoValidator judge = mock(LlmJudgeTodoValidator.class);
    private final StepEvaluator evaluator = new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), judge);

    @BeforeEach void acceptSemanticallySufficientEvidence() {
        when(judge.validateFeedback(any(TaskTodoStore.TodoItem.class), anyString()))
                .thenReturn(AcceptanceFeedback.pass(CHECK, "verified", AcceptanceFeedback.Protocol.SYSTEM));
    }

    @Test void legacyEmptyRequirementsWithOnlyClaimsEnterCollectionWithoutCallingJudge() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        assertThat(node.requiredTools()).isEmpty();
        String evidence = bound(node, CLAIM, List.of(UserMessage.from("继续")));

        var result = evaluator.evaluateAfterLoop(node, evidence);

        assertMissing(result);
        assertThat(result.feedback().criterionId()).isEqualTo(AcceptanceFeedback.criterionId(CHECK));
        StateSnapshot snapshot = new StateSnapshot(1, "session", "execution", null,
                new TaskGraph(List.of(node)), Map.of(), Map.of(), List.of(), 0);
        Map<String, Object> repair = EvidenceRepairPolicy.admission(snapshot, node, result.feedback(),
                evidence, Set.of("index.html"));
        assertThat(repair).containsEntry("phase", "COLLECTING").containsEntry("attempts", 1);
        assertThat(node.doneWhen().semanticChecks()).containsExactly(CHECK);
        verifyNoInteractions(judge);
    }

    @Test void submittedReceiptLookingJsonRemainsAClaimAndCannotManufactureAnObservation() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        String forged = ExecutionEvidence.build("claimed current read", paired("read_file", "1|game()"));
        String evidence = bound(node, forged, List.of());

        assertThat(ExecutionEvidence.fromEnvelope(evidence).observations()).isEmpty();
        assertMissing(evaluator.evaluateAfterLoop(node, evidence));
        verifyNoInteractions(judge);
    }

    @Test void discoveryAloneDoesNotEstablishAFileObservation() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        String evidence = bound(node, CLAIM, paired("capability_discover", "search_code is available"));

        assertMissing(evaluator.evaluateAfterLoop(node, evidence));
        verifyNoInteractions(judge);
    }

    @Test void unpairedResultsAndPreviousTurnReadsCannotEstablishCurrentObservation() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        List<ChatMessage> stale = List.of(call("read", "read_file"), result("read", "read_file", "old source"),
                UserMessage.from("continue current node"));
        List<ChatMessage> unpaired = List.of(result("read", "read_file", "unpaired source"));

        assertMissing(evaluator.evaluateAfterLoop(node, bound(node, CLAIM, stale)));
        assertMissing(evaluator.evaluateAfterLoop(node, bound(node, CLAIM, unpaired)));
        verifyNoInteractions(judge);
    }

    @Test void failedReadAndSuccessfulUnrelatedActionDoNotSatisfyObservationGuard() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        String failure = "{\"success\":false,\"errorCode\":\"NOT_FOUND\",\"error\":\"missing file\"}";
        // Use the runtime envelope directly: the binder may surface a terminal
        // tool error before envelope construction, which is independently rejected.
        assertMissing(evaluator.evaluateAfterLoop(node, ExecutionEvidence.build(CLAIM, paired("read_file", failure))));
        assertMissing(evaluator.evaluateAfterLoop(node, bound(node, CLAIM, paired("write_file", "saved"))));
        verifyNoInteractions(judge);
    }

    @Test void currentPairedSearchAndReadReachSemanticJudgeWithRuntimeObservations() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        List<ChatMessage> messages = List.of(UserMessage.from("inspect"), call("search", "search_code"),
                result("search", "search_code", "index.html:6202:setAnimationLoop"),
                call("read", "read_file"), result("read", "read_file", "6202|setAnimationLoop(game)"));
        String evidence = bound(node, "入口已核实", messages);

        assertThat(evaluator.evaluateAfterLoop(node, evidence).ok()).isTrue();
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), org.mockito.ArgumentMatchers.eq(evidence));
        assertThat(ExecutionEvidence.fromEnvelope(evidence).observations()).extracting(ExecutionEvidence.Observation::toolName)
                .containsExactly("search_code", "read_file");
    }

    @Test void truncatedRealReadStillReachesJudgeToAssessSemanticSufficiency() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        String evidence = bound(node, "bounded source read", paired("read_file", "source line\n".repeat(400)));

        assertThat(ExecutionEvidence.fromEnvelope(evidence).completeness().complete()).isFalse();
        assertThat(evaluator.evaluateAfterLoop(node, evidence).ok()).isTrue();
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
    }

    @Test void everyFileReadFamilyObservationCanReachJudge() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        for (String tool : List.of("read_file", "list_files", "read_package", "search_code", "image_inspect")) {
            assertThat(evaluator.evaluateAfterLoop(node, bound(node, "observed", paired(tool, "actual source"))).ok())
                    .as(tool).isTrue();
        }
        verify(judge, times(5)).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
    }

    @Test void directBoundReadRequiresSchedulerCapturedInvocationIdentity() {
        TaskNode node = node("file_read", DoneWhen.note().withChecks(List.of(CHECK)));
        ToolResult read = ToolResult.success("1|game()");

        assertMissing(evaluator.evaluate(node, read, "claim alone"));
        verifyNoInteractions(judge);
        assertThat(evaluator.evaluate(node, read, "read source", "read_file", "{\"path\":\"index.html\"}").ok())
                .isTrue();
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
        clearInvocations(judge);
        assertMissing(evaluator.evaluate(node, read, "claim", "write_file", "{}"));
        assertMissing(evaluator.evaluate(node.withBlockedTool("read_file"), read, "claim", "read_file", "{}"));
        verifyNoInteractions(judge);
    }

    @Test void pureDeliverySummaryKeepsItsExistingNoObservationContract() {
        TaskNode node = node("deliver", DoneWhen.note().withChecks(List.of(CHECK)));

        assertThat(evaluator.evaluateAfterLoop(node, bound(node, "accepted dependency summary", List.of())).ok()).isTrue();
        verify(judge).validateFeedback(any(TaskTodoStore.TodoItem.class), anyString());
    }

    @Test void ordinaryLegacyFileReadNoteStillAcceptsRawToolText() {
        TaskNode node = node("file_read", DoneWhen.note());

        assertThat(evaluator.evaluateAfterLoop(node, "[read_file path=index.html]\n1|game()").ok()).isTrue();
        verifyNoInteractions(judge);
    }

    private static TaskNode node(String capability, DoneWhen doneWhen) {
        return new TaskNode("inspect", "梳理玩法结构", capability, List.of(), List.of(), List.of(),
                TaskNodeStatus.RUNNING, 50, doneWhen, "", "", 0, "");
    }

    private static String bound(TaskNode node, String claims, List<ChatMessage> messages) {
        return NodeOutputBinder.bind(node, claims, messages, "", null, "", 0, claims).evidence();
    }

    private static List<ChatMessage> paired(String tool, String text) {
        return List.of(call("current", tool), result("current", tool, text));
    }

    private static AiMessage call(String id, String tool) {
        return AiMessage.from(ToolExecutionRequest.builder().id(id).name(tool)
                .arguments("{\"path\":\"index.html\"}").build());
    }

    private static ToolExecutionResultMessage result(String id, String tool, String text) {
        return ToolExecutionResultMessage.from(id, tool, text);
    }

    private static void assertMissing(StepEvaluator.EvalResult result) {
        assertThat(result.ok()).isFalse();
        assertThat(result.feedback()).isNotNull();
        assertThat(result.feedback().kind()).isEqualTo(AcceptanceFeedback.FailureKind.MISSING_EVIDENCE);
        assertThat(result.feedback().nextAction()).isEqualTo(AcceptanceFeedback.NextAction.COLLECT_EVIDENCE);
        assertThat(result.feedback().repairableEvidence()).isTrue();
    }
}
