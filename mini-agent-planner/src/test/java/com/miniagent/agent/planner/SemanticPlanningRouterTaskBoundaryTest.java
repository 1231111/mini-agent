package com.miniagent.agent.planner;

import com.miniagent.agent.scope.TaskBoundary;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SemanticPlanningRouterTaskBoundaryTest {
    private static final String MANAGED_RECOVERY = "使用 sandbox_exec 执行固定验收程序作为 command，"
            + "初始实现作为 candidate；若实际执行失败，保留 command，修正 candidate，重新规划并继续执行。";

    @Test
    void twoMissingRouteResponsesGetOneBoundedCorrectionWithExplicitFieldsAndJsonMode() {
        String malformed = """
                {"reason":"需要分阶段验收","taskBoundary":"NEW","dagAction":"PLAN",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """;
        String valid = """
                {"route":"dag","reason":"需要分阶段验收","taskBoundary":"NEW","dagAction":"PLAN",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """;
        ChatModel model = mock(ChatModel.class);
        var observed = new java.util.ArrayList<dev.langchain4j.model.chat.request.ResponseFormat>();
        var messages = new java.util.ArrayList<List<dev.langchain4j.data.message.ChatMessage>>();
        when(model.chat(any(ChatRequest.class))).thenAnswer(call -> {
            ChatRequest request = call.getArgument(0);
            observed.add(request.parameters().responseFormat());
            messages.add(List.copyOf(request.messages()));
            return ChatResponse.builder().aiMessage(AiMessage.from(messages.size() < 3 ? malformed : valid)).build();
        });

        PlanningRoute route = new SemanticPlanningRouter(null, true).decide(model, MANAGED_RECOVERY, null, List.of());

        assertThat(route.useDag()).isTrue();
        assertThat(observed).hasSize(3).allMatch(format -> format.equals(
                dev.langchain4j.model.chat.request.ResponseFormat.JSON));
        var system = (dev.langchain4j.data.message.SystemMessage) messages.get(0).get(0);
        assertThat(system.text()).contains("不得省略 route", "\"direct\" 或 \"dag\"");
        for (int i : List.of(1, 2)) {
            var correction = (dev.langchain4j.data.message.UserMessage) messages.get(i).getLast();
            assertThat(correction.singleText()).contains("必须包含 route", "route 必须明确", "\"dag\" 或 \"direct\"");
        }
        verify(model, org.mockito.Mockito.times(3)).chat(any(ChatRequest.class));
    }

    @Test
    void repeatedMissingRouteFailsClosedAfterThreeRequestsWithoutForcingJsonMode() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("""
                {"reason":"x","taskBoundary":"NEW","dagAction":"PLAN",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """)).build());

        PlanningRoute route = new SemanticPlanningRouter().decide(model, MANAGED_RECOVERY, null, List.of());

        assertThat(route.resolved()).isFalse();
        assertThat(route.reason()).isEqualTo("ROUTER_INVALID_RESPONSE");
        var requests = org.mockito.ArgumentCaptor.forClass(ChatRequest.class);
        verify(model, org.mockito.Mockito.times(3)).chat(requests.capture());
        assertThat(requests.getAllValues()).allSatisfy(request ->
                assertThat(request.parameters().responseFormat()).isNull());
    }

    @Test
    void explicitManagedRecoveryUsesDagEvenIfModelIncorrectlyReturnsDirect() {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("""
                {"route":"direct","reason":"局部执行","taskBoundary":"NEW","dagAction":"PLAN",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """)).build());
        PlanningRoute route = new SemanticPlanningRouter().decide(model, MANAGED_RECOVERY, null, List.of());
        assertThat(route.useDag()).isTrue();
        assertThat(route.source()).isEqualTo("explicit_recovery_contract");
        assertThat(route.taskBoundary()).isEqualTo(TaskBoundary.NEW);
        assertThat(route.dagAction()).isEqualTo(PlanningRoute.DagAction.PLAN);
        assertThat(route.artifactDeliveryRequested()).isFalse();
    }

    @Test
    void explicitRecoveryDoesNotOverrideUnresolvedRoutesOrUnrelatedRequests() {
        PlanningRoute direct = PlanningRoute.direct("model", "普通对话");
        assertThat(SemanticPlanningRouter.enforceManagedRecoveryRoute(direct, "计算 2 + 3")).isSameAs(direct);
        assertThat(SemanticPlanningRouter.enforceManagedRecoveryRoute(direct,
                "使用 sandbox_exec 执行 command 和 candidate")).isSameAs(direct);
        assertThat(SemanticPlanningRouter.enforceManagedRecoveryRoute(direct,
                "请解释如何使用 sandbox_exec 执行 command 和 candidate，失败后如何重新规划？")).isSameAs(direct);
        assertThat(SemanticPlanningRouter.enforceManagedRecoveryRoute(direct,
                "不要使用 sandbox_exec 执行 command 和 candidate；失败后重新规划")).isSameAs(direct);
        assertThat(SemanticPlanningRouter.enforceManagedRecoveryRoute(direct,
                "请解释下面的日志：\n```\nsandbox_exec 执行 command candidate，失败后重新规划\n```"))
                .isSameAs(direct);
        PlanningRoute unresolved = PlanningRoute.unresolved("ROUTER_MODEL_UNAVAILABLE");
        assertThat(SemanticPlanningRouter.enforceManagedRecoveryRoute(unresolved, MANAGED_RECOVERY)).isSameAs(unresolved);
    }

    @Test
    void englishExplicitSandboxRecoveryIsRecognizedWithoutBroaderKeywordRouting() {
        assertThat(SemanticPlanningRouter.requiresManagedRecovery(
                "Use sandbox_exec to execute the fixed command with candidate; on failure, repair candidate and replan."))
                .isTrue();
        assertThat(SemanticPlanningRouter.requiresManagedRecovery(
                "Do not use sandbox_exec to execute the command and candidate, even on failure; replan instead."))
                .isFalse();
    }

    @Test
    void routesAnIndependentRequestIntoANewTaskScope() throws Exception {
        PlanningRoute route = SemanticPlanningRouter.parse("""
                {"route":"dag","reason":"汽车战略分析有独立目标与交付。",
                 "taskBoundary":"NEW",
                 "dagAction":"PLAN",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """);

        assertThat(route.resolved()).isTrue();
        assertThat(route.useDag()).isTrue();
        assertThat(route.taskBoundary()).isEqualTo(TaskBoundary.NEW);
        assertThat(route.dagAction()).isEqualTo(PlanningRoute.DagAction.PLAN);
    }

    @Test
    void keepsContinuationInCurrentScope() throws Exception {
        PlanningRoute route = SemanticPlanningRouter.parse("""
                {"route":"dag","reason":"继续验收当前页面。",
                 "taskBoundary":"SAME",
                 "dagAction":"RESUME_EXISTING",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """);

        assertThat(route.taskBoundary()).isEqualTo(TaskBoundary.SAME);
        assertThat(route.dagAction()).isEqualTo(PlanningRoute.DagAction.RESUME_EXISTING);
    }

    @Test
    void recognizesExplicitResumeOfAPausedTask() throws Exception {
        PlanningRoute route = SemanticPlanningRouter.parse("""
                {"route":"dag","reason":"用户明确要求继续上一个未完成任务。",
                 "taskBoundary":"RESUME",
                 "dagAction":"RESUME_EXISTING",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """);

        assertThat(route.useDag()).isTrue();
        assertThat(route.taskBoundary()).isEqualTo(TaskBoundary.RESUME);
        assertThat(route.dagAction()).isEqualTo(PlanningRoute.DagAction.RESUME_EXISTING);
    }

    @Test
    void asksTheSemanticRouterToChooseResumeForAResubmittedSameTask() {
        String output = """
                {"route":"dag","reason":"请求继续同一未完成任务。",
                 "taskBoundary":"SAME","dagAction":"RESUME_EXISTING",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """;
        ChatModel model = mock(ChatModel.class);
        ChatResponse response = mock(ChatResponse.class);
        when(response.aiMessage()).thenReturn(AiMessage.from(output));
        when(model.chat(any(ChatRequest.class))).thenReturn(response);

        PlanningRoute route = new SemanticPlanningRouter().decide(model,
                "继续将单机版游戏改造成局域网联机版", null, List.of(),
                "objective: 将单机版游戏改造成局域网联机版\n- [FAILED] 完成联机改造", "");

        assertThat(route.resolved()).isTrue();
        assertThat(route.taskBoundary()).isEqualTo(TaskBoundary.SAME);
        assertThat(route.dagAction()).isEqualTo(PlanningRoute.DagAction.RESUME_EXISTING);
        verify(model).chat(any(ChatRequest.class));
    }

    @Test
    void rejectsMissingBoundaryAndUnknownBoundaryOrDagAction() throws Exception {
        PlanningRoute missing = SemanticPlanningRouter.parse("""
                {"route":"direct","reason":"普通问答。",
                 "dagAction":"PLAN",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """);
        PlanningRoute unknown = SemanticPlanningRouter.parse("""
                {"route":"direct","reason":"普通问答。","taskBoundary":"ARCHIVE_ALL",
                 "dagAction":"PLAN",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """);
        PlanningRoute missingAction = SemanticPlanningRouter.parse("""
                {"route":"dag","reason":"继续现有任务。","taskBoundary":"SAME",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """);
        PlanningRoute conflictingAction = SemanticPlanningRouter.parse("""
                {"route":"dag","reason":"新任务。","taskBoundary":"NEW",
                 "dagAction":"RESUME_EXISTING",
                 "artifactDelivery":{"requested":false,"evidence":""}}
                """);

        assertThat(missing.resolved()).isFalse();
        assertThat(unknown.resolved()).isFalse();
        assertThat(missingAction.resolved()).isFalse();
        assertThat(conflictingAction.resolved()).isFalse();
    }
}
