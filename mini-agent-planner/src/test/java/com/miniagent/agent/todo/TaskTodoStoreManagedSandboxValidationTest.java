package com.miniagent.agent.todo;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ExecutionTurnContext;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.core.TaskExecutionContext;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.SandboxOperationJournal;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.miniagent.agent.sandbox.spi.SandboxExecutionIdentity;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Unit boundary fixture; a permissive verifier is not a real VM or durable acceptance test. */
class TaskTodoStoreManagedSandboxValidationTest {
    private static final String SESSION = "managed-code-session";
    private static final String RUN = "managed-code-run";
    private static final String COMMAND = "python3 -m unittest";
    @TempDir Path data;
    private TaskTodoStore todos;
    private SandboxValidationContext.Scope validationScope;
    private final AtomicBoolean stillCurrent = new AtomicBoolean(true);

    @BeforeEach void setUp() {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-7");
        AgentLoop.setCurrentSession(SESSION);
        WorkspaceContext.setSessionOverride(SESSION);
        TaskExecutionContext.set(17L);
        TaskExecutionContext.bindRun(RUN);
        ExecutionTurnContext.open(SESSION, "execution-1", 1, java.util.List.of(), () -> true);
        validationScope = SandboxValidationContext.bind(SandboxValidationContext.executionId(
                "tenant-7", 7L, SESSION, "execution-1"));
        ExecutionControl control = new ExecutionControl(60_000L, 100, 100_000L);
        control.start(SESSION, null, 7L, RUN);
        todos = new TaskTodoStore(data.resolve("todos").toString());
        todos.setValidationExecutionControl(control);
        todos.setManagedSandboxValidationVerifier((reference, command) -> stillCurrent.get());
        todos.recordCodeChange(SESSION, "main.py");
    }

    @AfterEach void cleanUp() {
        if (validationScope != null) validationScope.close();
        AgentLoop.clearCurrentSession();
        TaskExecutionContext.clear();
        ExecutionTurnContext.clear();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void managedCompletionIsRecheckedAndCannotReviveAfterAStaleRead() {
        recordManaged(result());
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isTrue();
        stillCurrent.set(false);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        stillCurrent.set(true);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
    }

    @Test void legacyJsonCannotPassEvenWithAnAvailablePermissiveVerifier() {
        todos.recordTrustedSandboxCodeValidation(RunScope.capture(), COMMAND,
                ToolResult.success("{\"success\":true,\"exit_code\":0,\"receiptHmacSha256\":\"" + "a".repeat(64) + "\"}"));
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void sourceRevisionAndExecutionRunInvalidateManagedCompletion() {
        recordManaged(result());
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isTrue();
        TaskExecutionContext.bindRun("different-run");
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        TaskExecutionContext.bindRun(RUN);
        recordManaged(result());
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isTrue();
        todos.recordCodeChange(SESSION, "main.py");
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
    }

    @Test void missingOrThrowingVerifierKeepsValidationPending() {
        todos.setManagedSandboxValidationVerifier(null);
        recordManaged(result());
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        todos.setManagedSandboxValidationVerifier((reference, command) -> { throw new IllegalStateException("CAS unavailable"); });
        recordManaged(result());
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    private static ToolResult result() {
        var request = mock(SandboxExecutionRequest.class);
        when(request.identity()).thenReturn(new SandboxExecutionIdentity("tenant-7", "7", SESSION,
                SandboxValidationContext.executionId("tenant-7", 7L, SESSION, "execution-1"), UUID.randomUUID()));
        when(request.requestDigest()).thenReturn("a".repeat(64));
        when(request.input()).thenReturn(new SandboxInputArtifact("input-1", "b".repeat(64), 10, 1));
        var completion = mock(ManagedSandboxExecutionCoordinator.CompletedExecution.class);
        when(completion.request()).thenReturn(request);
        when(completion.provider()).thenReturn(new SandboxOperationJournal.ProviderBinding("provider-1", "c".repeat(64), "d".repeat(64)));
        when(completion.outputSha256()).thenReturn("e".repeat(64));
        when(completion.artifactSha256ById()).thenReturn(Map.of());
        when(completion.journalVersion()).thenReturn(4L);
        return ToolResult.managedSandboxSuccess("{\"success\":true,\"exit_code\":0}", completion);
    }

    private void recordManaged(ToolResult result) {
        try (var ignored = RunScope.capture().bind()) {
            todos.recordTrustedSandboxCodeValidation(RunScope.capture(), COMMAND, result);
        }
    }
}
