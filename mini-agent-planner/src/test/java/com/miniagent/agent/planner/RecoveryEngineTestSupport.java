package com.miniagent.agent.planner;

import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.ToolRegistry;
import org.mockito.Mockito;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Delegates diagnosis calls to the real classifier while tests control recovery budgets. */
final class RecoveryEngineTestSupport {
    private RecoveryEngineTestSupport() { }

    static void configureDiagnoses(RecoveryEngine mocked, PlannerStateStore store,
                                   PlannerProperties properties) {
        RecoveryEngine classifier = new RecoveryEngine(store,
                new CapabilityRegistry(new ToolRegistry()), properties);
        when(mocked.diagnose(any(TaskNode.class), anyString(), anyString()))
                .thenAnswer(invocation -> classifier.diagnose(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2)));
        when(mocked.diagnose(any(TaskNode.class), anyString(), anyString(), any(com.miniagent.agent.tool.ToolErrorCode.class)))
                .thenAnswer(invocation -> classifier.diagnose(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)));
        when(mocked.diagnoseSemanticFailure(any(TaskNode.class), anyString(), anyString()))
                .thenAnswer(invocation -> classifier.diagnoseSemanticFailure(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2)));
        when(mocked.diagnoseAcceptance(any(TaskNode.class), anyString(), any()))
                .thenAnswer(invocation -> classifier.diagnoseAcceptance(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2)));
    }
}
