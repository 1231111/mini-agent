package com.miniagent.agent.planner;

import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.execution.ActionJournalKey;
import com.miniagent.agent.execution.SandboxOperationCorrelation;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ManagedSandboxRecoveryMetadataTest {
    @Test void exactRuntimeCauseIsClearedBeforeAnotherToolCanMakeTheNodeUnknown() {
        try (var owner = OwnerContext.bind(new OwnerContext(7L, "tenant"))) {
            String oldSession = WorkspaceContext.getSessionOverride(); WorkspaceContext.setSessionOverride("session");
            var oldExecution = ExecutionTurnContext.current();
            try {
                var execution = ExecutionTurnContext.open("session", "execution", 1,
                        List.of(new ExecutionTurnContext.ActionBinding("action", "node", "sandbox_exec", "call")), () -> true);
                var run = RunScope.capture().withSession("session");
                var store = new PlannerStateStore();
                var node = new TaskNode("node", "Verify", "code", List.of(), List.of(), List.of(), TaskNodeStatus.RUNNING,
                        1, DoneWhen.command("print(1)"), "", "", 0, "");
                var snapshot = store.init("session", "execution", null, new TaskGraph(List.of(node)));
                var operation = new ActionJournalKey("session", "plan", "node", "call");
                var effect = new ActionJournalKey("session", "execution", "effect", "effect");
                String arguments = "{\"command\":\"print(1)\"}";
                var identity = new SandboxExecutionIdentity("tenant", "7", "session",
                        SandboxValidationContext.executionId("tenant", 7L, "session", "execution"),
                        SandboxValidationContext.actionId(operation.sessionId(), operation.planVersion(), operation.nodeId(), operation.idempotencyKey(), 1));
                var correlation = new SandboxOperationCorrelation(1, SandboxOperationCorrelation.receiptId(operation), 1,
                        SandboxOperationCorrelation.commandDigest(arguments), SandboxOperationCorrelation.receiptId(effect), 1, "b".repeat(64),
                        identity, "c".repeat(64), SandboxOperationCorrelation.commandDigest("print(1)"), "d".repeat(64));
                ManagedSandboxRecoveryMetadata.register(store, run, node.id(), arguments, "print(1)", correlation);
                ManagedSandboxRecoveryMetadata.unknown(store, run, node.id(), correlation.operationReceiptId());
                var selected = ManagedSandboxRecoveryMetadata.selector(store.get("session").orElseThrow(), node);
                assertThat(selected.correlation()).isEqualTo(correlation);
                ManagedSandboxRecoveryMetadata.unknown(store, run, node.id(), null);
                assertThat(ManagedSandboxRecoveryMetadata.selector(store.get("session").orElseThrow(), node)).isNull();
                assertThat(store.get("session").orElseThrow().version()).isGreaterThan(snapshot.version());
            } finally {
                ExecutionTurnContext.set(oldExecution); WorkspaceContext.setSessionOverride(oldSession);
            }
        }
    }
}
