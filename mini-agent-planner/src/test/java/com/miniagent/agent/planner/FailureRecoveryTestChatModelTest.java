package com.miniagent.agent.planner;

import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.todo.AcceptanceFeedback;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FailureRecoveryTestChatModelTest {
    @Test
    void emitsIdentityBoundStructuredRecoveryDecisionForCurrentNode() {
        Goal goal = new Goal("goal", "inspect file", "", "research", Map.of(), List.of(), List.of());
        TaskNode node = new TaskNode("inspect", "Inspect input", "research", List.of(), List.of(),
                List.of("facts"), TaskNodeStatus.FAILED, 80, DoneWhen.note(), "", Map.of(), "",
                List.of(), "tool budget exhausted", 0, "");
        StateSnapshot snapshot = new PlannerStateStore().init("session", "execution", goal,
                new TaskGraph(List.of(node)));
        var diagnosis = new RecoveryEngine(new PlannerStateStore(),
                new CapabilityRegistry(new ToolRegistry()), new PlannerProperties())
                .diagnoseSemanticFailure(node, "read_file", "NO_PROGRESS");

        var decision = new FailureRecoveryPlanner(null).analyze(FailureRecoveryTestChatModel.replanning(),
                snapshot, node, diagnosis, (AcceptanceFeedback) null, ExecutionEvidence.claims(""),
                List.of("read_file", "todo"));

        assertThat(decision.action()).isEqualTo(FailureRecoveryPlanner.Action.REPLAN);
        assertThat(decision.sessionId()).isEqualTo(snapshot.sessionId());
        assertThat(decision.executionId()).isEqualTo(snapshot.executionId());
        assertThat(decision.planVersion()).isEqualTo(snapshot.planVersion());
        assertThat(decision.nodeId()).isEqualTo(node.id());
        assertThat(decision.nextSteps()).isNotEmpty();
    }
}
