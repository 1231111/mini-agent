package com.miniagent.agent.planner;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ActionBinderComputeRecoveryTest {
    private static final String COMMAND = "assert solve() == 42";
    private static final String CANDIDATE = "def solve():\n    return 42\n";

    @Test
    void onlyTheExactAcceptedComputeInvocationIsEligible() {
        TaskNode node = node(Map.of("command", COMMAND, "candidate", CANDIDATE));
        ActionSpec exact = action(node, "sandbox_exec", "compute", node.toolArguments(), node.doneWhen());
        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(exact), node)).isTrue();
        assertThat(ActionBinder.bind(node, new TaskGraph(List.of(node))).arguments().get("candidate"))
                .isEqualTo(CANDIDATE).asString().endsWith("\n");
        assertThat(ActionBinder.canDirect(proposal(exact))).isFalse();

        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(action(node, "sandbox_exec", "compute",
                Map.of("command", COMMAND, "candidate", CANDIDATE.stripTrailing()), node.doneWhen())), node)).isFalse();
        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(action(node, "sandbox_exec", "compute",
                Map.of("command", "different", "candidate", CANDIDATE), node.doneWhen())), node)).isFalse();
        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(action(node, "other", "compute",
                node.toolArguments(), node.doneWhen())), node)).isFalse();
        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(action(node, "sandbox_exec", "shell",
                node.toolArguments(), node.doneWhen())), node)).isFalse();
        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(action(node, "sandbox_exec", "compute",
                node.toolArguments(), DoneWhen.command("other"))), node)).isFalse();
        TaskNode otherNode = node(Map.of("command", COMMAND, "candidate", CANDIDATE));
        ActionSpec wrongId = new ActionSpec("a", "other", "sandbox_exec", "compute", otherNode.toolArguments(),
                otherNode.doneWhen(), "", "key", 60, ActionRetryPolicy.none(), "");
        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(wrongId), node)).isFalse();
        assertThat(ActionBinder.canDispatchComputeRecovery(new ActionProposal("p", 1, 1, "e",
                List.of(exact, exact)), node)).isFalse();
    }

    @Test
    void rejectsUnknownArgumentsEvenIfTheyWereInThePlan() {
        TaskNode node = node(Map.of("command", COMMAND, "candidate", CANDIDATE, "extra", "value"));
        assertThat(ActionBinder.canDispatchComputeRecovery(proposal(action(node, "sandbox_exec", "compute",
                node.toolArguments(), node.doneWhen())), node)).isFalse();
    }

    private static TaskNode node(Map<String, Object> arguments) {
        return new TaskNode("compute", "verify", "compute", List.of(), List.of(), List.of(),
                TaskNodeStatus.RUNNING, 60, DoneWhen.command(COMMAND), "", "", 0, "")
                .withToolArguments(arguments);
    }

    private static ActionSpec action(TaskNode node, String tool, String capability,
                                     Map<String, Object> arguments, DoneWhen done) {
        return new ActionSpec("a", node.id(), tool, capability, arguments, done,
                "", "key", 60, ActionRetryPolicy.none(), "");
    }

    private static ActionProposal proposal(ActionSpec action) {
        return new ActionProposal("p", 1, 1, "e", List.of(action));
    }
}
