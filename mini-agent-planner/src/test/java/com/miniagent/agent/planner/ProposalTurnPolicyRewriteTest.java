package com.miniagent.agent.planner;

import com.miniagent.agent.core.LoopTurnPolicy;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Post-hook admission must enforce the same scope without spending another call. */
class ProposalTurnPolicyRewriteTest {
    private static final String COMMAND = "node --test a.test.mjs";

    @Test
    void hookCannotRewriteWriteOrEditToAnUndeclaredPath() {
        for (String tool : List.of("write_file", "edit_file")) {
            ProposalTurnPolicy policy = policy(true, new ProposalTurnPolicy.ProgressGuard());
            assertThat(policy.denyToolInvocation(tool, fileArguments("a.txt"))).isNull();

            assertThat(policy.denyRewrittenToolInvocation(tool, fileArguments("b.txt")))
                    .as("post-hook path admission for %s", tool)
                    .contains("只能写入已声明的交付路径", "a.txt");
        }
    }

    @Test
    void hookCannotRewriteTheFrozenAcceptanceCommand() {
        ProposalTurnPolicy policy = policy(true, new ProposalTurnPolicy.ProgressGuard());
        assertThat(policy.denyToolInvocation("exec_command", commandArguments(COMMAND))).isNull();

        assertThat(policy.denyRewrittenToolInvocation("exec_command", commandArguments("node --test b.test.mjs")))
                .contains("只允许运行本节点声明的验收命令", COMMAND);
    }

    @Test
    void legalHookRewritesDoNotReserveNodeBudgetTwice() {
        AtomicInteger reservations = new AtomicInteger();
        ProposalTurnPolicy.ProgressGuard guard = new ProposalTurnPolicy.ProgressGuard(() ->
                reservations.incrementAndGet() <= 1
                        ? ProposalTurnPolicy.ProgressGuard.BudgetDecision.allowed()
                        : ProposalTurnPolicy.ProgressGuard.BudgetDecision.denied(
                                LoopTurnPolicy.StopKind.TOOL_BUDGET_EXHAUSTED, "节点预算已耗尽"));
        ProposalTurnPolicy policy = policy(true, guard);
        assertThat(policy.denyToolInvocation("write_file", fileArguments("a.txt"))).isNull();

        assertThat(policy.denyRewrittenToolInvocation("write_file",
                "{\"content\":\"hook-normalized content\",\"path\":\"a.txt\"}"))
                .isNull();
        // A second validation of the same effective invocation is also a pure
        // authorization check, not an additional dispatch reservation.
        assertThat(policy.denyRewrittenToolInvocation("write_file", fileArguments("a.txt"))).isNull();
        assertThat(reservations).hasValue(1);
        assertThat(guard.stopReason()).isEmpty();

        assertThat(policy.denyToolInvocation("write_file", fileArguments("a.txt")))
                .contains("节点预算已耗尽");
        assertThat(reservations).hasValue(2);
        assertThat(policy.stopKind()).isEqualTo(LoopTurnPolicy.StopKind.TOOL_BUDGET_EXHAUSTED);
    }

    @Test
    void softToolSurfaceStillEnforcesScopedDagPathsAndCommandsAfterRewriting() {
        ProposalTurnPolicy policy = policy(false, new ProposalTurnPolicy.ProgressGuard());
        assertThat(policy.hardGate()).isFalse();
        for (String tool : List.of("write_file", "edit_file")) {
            assertThat(policy.denyToolInvocation(tool, fileArguments("a.txt"))).isNull();
            assertThat(policy.denyRewrittenToolInvocation(tool, fileArguments("b.txt")))
                    .as("scoped DAG path admission with hardGate=false for %s", tool)
                    .contains("只能写入已声明的交付路径");
        }
        assertThat(policy.denyToolInvocation("exec_command", commandArguments(COMMAND))).isNull();
        assertThat(policy.denyRewrittenToolInvocation("exec_command", commandArguments("node --test b.test.mjs")))
                .contains("只允许运行本节点声明的验收命令");
    }

    @Test
    void malformedEmptyAndNullRewrittenArgumentsAreExplicitlyDeniedWithoutThrowing() {
        ProposalTurnPolicy policy = policy(true, new ProposalTurnPolicy.ProgressGuard());
        // null is the absent Java argument; "null" and "" exercise Jackson's
        // valid null node and absent document results as well as malformed JSON.
        List<String> invalidArguments = Arrays.asList(null, "null", "", "  ", "{", "not-json");
        for (String tool : List.of("write_file", "edit_file", "exec_command")) {
            for (String arguments : invalidArguments) {
                String denied = policy.denyRewrittenToolInvocation(tool, arguments);
                assertThat(denied)
                        .as("%s rejects rewritten arguments %s", tool, arguments)
                        .isNotBlank()
                        .contains("拒绝");
            }
        }
    }

    private static ProposalTurnPolicy policy(boolean hardGate, ProposalTurnPolicy.ProgressGuard guard) {
        return new ProposalTurnPolicy(List.of("write_file", "edit_file", "exec_command"), hardGate,
                "核验并更新声明产物", Set.of(1), 0, Set.of("a.txt"), COMMAND, guard, true);
    }

    private static String fileArguments(String path) {
        return "{\"path\":\"" + path + "\",\"content\":\"content\","
                + "\"oldString\":\"old\",\"newString\":\"new\"}";
    }

    private static String commandArguments(String command) {
        return "{\"command\":\"" + command + "\"}";
    }
}
