package com.miniagent.agent.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.RunScope;
import com.miniagent.agent.delegate.SubagentContext;
import com.miniagent.agent.hook.ToolHookChain;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.ExecPolicyService;
import com.miniagent.agent.permission.PermissionContext;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.permission.ToolRiskPolicy;
import com.miniagent.agent.tool.ToolParams;
import com.miniagent.agent.tool.ToolDescriptor;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.agent.tool.impl.ExecCommandParams;
import com.miniagent.agent.tool.impl.WriteFileParams;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.common.permission.ExecPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real resource-lock wait, registry dispatch, file side effect and durable journal. */
class ToolPipelinePermissionTighteningTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SESSION = "permission-tightening";
    @TempDir Path data;
    private final AtomicInteger handlerCalls = new AtomicInteger();
    private final CountDownLatch queued = new CountDownLatch(1);
    private SessionPermissionStore permissions;
    private ExecutionControl controls;
    private ToolExecutionGuards guards;
    private FileActionJournal journal;
    private ToolPipeline pipeline;
    private ToolRegistry registry;
    private RunScope scope;
    private Path output;
    private String writeArgs;

    @BeforeEach void setup() throws Exception {
        output = data.resolve("result.txt");
        writeArgs = JSON.writeValueAsString(Map.of("path", output.toString(), "content", "delivered"));
        permissions = new SessionPermissionStore();
        permissions.setMode(SESSION, PermissionMode.ACCEPT_EDITS);
        permissions.setConfirmPolicy(SESSION, ConfirmPolicy.AUTO);
        permissions.setExecPolicyOverride(SESSION, ExecPolicy.ALLOW);
        controls = new ExecutionControl(60_000L, 100, 100_000L);
        controls.start(SESSION);
        AgentLoop.setCurrentSession(SESSION);
        PermissionContext.force(SESSION, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        scope = RunScope.capture().withSession(SESSION);
        registry = new ToolRegistry();
        registry.registerStructured("write_file", "write isolated test output",
                ToolParams.generateSchema(WriteFileParams.class), raw -> {
                    handlerCalls.incrementAndGet();
                    try {
                        var args = JSON.readTree(raw);
                        Files.writeString(Path.of(args.path("path").asText()), args.path("content").asText());
                        return ToolResult.success("written");
                    } catch (Exception failure) { throw new IllegalStateException(failure); }
                });
        registry.registerStructured("read_file", "read isolated state", Map.of(), raw -> {
            handlerCalls.incrementAndGet();
            return ToolResult.success("observed");
        });
        registry.registerStructured("exec_command", "count dispatch without starting a host process",
                ToolParams.generateSchema(ExecCommandParams.class), raw -> {
                    handlerCalls.incrementAndGet();
                    return ToolResult.success("exit_code=0");
                });
        guards = new ToolExecutionGuards(registry, new AgentToolsProperties()) {
            @Override public <T> T executeGuarded(ToolDescriptor descriptor, String args, String session,
                                                 ToolInvocationBudget budget, Callable<T> operation) throws Exception {
                if (Thread.currentThread().getName().startsWith("tool-handler-")) queued.countDown();
                return super.executeGuarded(descriptor, args, session, budget, operation);
            }
        };
        journal = new FileActionJournal(new AgentDataPaths(data.toString()));
        journal.initialize();
        pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), permissions,
                journal, guards, registry, new ExecPolicyService("allow", "", permissions));
    }

    @AfterEach void cleanup() {
        journal.close();
        PermissionContext.clear();
        AgentLoop.clearCurrentSession();
        SubagentContext.exit();
        WorkspaceContext.clearAll();
    }

    @Test void switchingToReadOnlyWhileWaitingForResourcePreventsActualWrite() throws Exception {
        ToolInvocation result = queuedCall(scope, "write_file", writeArgs,
                () -> permissions.setMode(SESSION, PermissionMode.READ_ONLY));
        assertRejectedWithoutSideEffect(result);
    }

    @Test void introducingAskWhileWaitingForResourceRevokesAutomaticAdmission() throws Exception {
        ToolInvocation result = queuedCall(scope, "write_file", writeArgs,
                () -> permissions.setMode(SESSION, PermissionMode.ASK));
        assertRejectedWithoutSideEffect(result);
    }

    @Test void enteringUnapprovedPlanWhileQueuedPreventsActualWrite() throws Exception {
        ToolInvocation result = queuedCall(scope, "write_file", writeArgs,
                () -> permissions.setMode(SESSION, PermissionMode.PLAN));
        assertRejectedWithoutSideEffect(result);
    }

    @Test void rootSessionRevocationAlsoStopsQueuedDescendant() throws Exception {
        RunScope child = scope.asSubagent("child", "coder", PermissionMode.ACCEPT_EDITS, data)
                .asSubagent("grandchild", "coder", PermissionMode.ACCEPT_EDITS, data);
        controls.start(child.sessionId());
        ToolInvocation result = queuedCall(child, "write_file", writeArgs,
                () -> permissions.setMode(SESSION, PermissionMode.READ_ONLY));
        assertRejectedWithoutSideEffect(result);
    }

    @Test void unchangedParentAuthorizationAllowsChildToFinishAfterResourceWait() throws Exception {
        RunScope child = scope.asSubagent("child", "coder", PermissionMode.ACCEPT_EDITS, data);
        controls.start(child.sessionId());
        ToolInvocation result = queuedCall(child, "write_file", writeArgs, () -> { });
        assertThat(result.result().isSuccess()).as(result.text()).isTrue();
        assertThat(handlerCalls).hasValue(1);
        assertThat(output).hasContent("delivered");
        assertThat(journal.unresolved()).isEmpty();
    }

    @Test void readOnlyObservationStillFinishesWhenPermissionIsTightened() throws Exception {
        ToolInvocation result = queuedCall(scope, "read_file", "{}",
                () -> permissions.setMode(SESSION, PermissionMode.READ_ONLY));
        assertThat(result.result().isSuccess()).as(result.text()).isTrue();
        assertThat(handlerCalls).hasValue(1);
        assertThat(journal.unresolved()).isEmpty();
    }

    @Test void looseningCurrentSessionCannotWidenFrozenChildRestrictions() {
        RunScope child = scope.asSubagent("read-only-child", "reviewer", PermissionMode.READ_ONLY, data);
        controls.start(child.sessionId());
        ToolInvocation result = pipeline.invoke(ToolRequest.of(child, "write_file", writeArgs, 1, "run"));
        assertThat(result.outcome()).isEqualTo(ToolInvocation.Outcome.POLICY_DENIED);
        assertThat(handlerCalls).hasValue(0);
        assertThat(output).doesNotExist();
        assertThat(queued.getCount()).isEqualTo(1);
    }

    @Test void unchangedExactApprovalRemainsValidAcrossResourceWait() throws Exception {
        permissions.setMode(SESSION, PermissionMode.ASK);
        var approval = permissions.issueAskGrant(SESSION, "write_file", writeArgs, 60_000L,
                registry.capture("write_file").identity());
        assertThat(permissions.grantAskToken(SESSION, approval.token(), "write_file")).isPresent();
        ToolInvocation result = queuedCall(scope, "write_file", writeArgs, () -> { });
        assertThat(result.result().isSuccess()).as(result.text()).isTrue();
        assertThat(handlerCalls).hasValue(1);
        assertThat(output).hasContent("delivered");
    }

    @Test void explicitExecPolicyTighteningInvalidatesFullAutoQueuedPermit() throws Exception {
        // Supported server configuration can exempt exec from the extra risk
        // gate; the session's explicit exec policy must still be enforced.
        ToolRiskPolicy risk = new ToolRiskPolicy();
        risk.configure("http_post");
        pipeline.setRiskPolicy(risk);
        ToolInvocation result = queuedCall(scope, "exec_command", "{\"command\":\"echo probe\"}",
                () -> permissions.setExecPolicyOverride(SESSION, ExecPolicy.ASK));
        assertRejectedWithoutSideEffect(result);
    }

    @Test void replacingApprovedGenerationRequiresFreshApproval() {
        permissions.setMode(SESSION, PermissionMode.ASK);
        var approval = permissions.issueAskGrant(SESSION, "write_file", writeArgs, 60_000L,
                registry.capture("write_file").identity());
        assertThat(permissions.grantAskToken(SESSION, approval.token(), "write_file")).isPresent();
        registry.unregister("write_file");
        registry.registerStructured("write_file", "replacement", ToolParams.generateSchema(WriteFileParams.class),
                raw -> { handlerCalls.incrementAndGet(); return ToolResult.success("replacement"); });
        ToolInvocation result = pipeline.invoke(ToolRequest.of(scope, "write_file", writeArgs, 1, "run"));
        assertThat(result.outcome()).isEqualTo(ToolInvocation.Outcome.PERMISSION_ASK);
        assertThat(handlerCalls).hasValue(0);
        assertThat(output).doesNotExist();
    }

    @Test void childUsesRootApprovalAndEmitsRootEventForTheOriginalWaiter() throws Exception {
        permissions.setMode(SESSION, PermissionMode.ASK);
        permissions = spy(permissions);
        pipeline = new ToolPipeline(controls, new ToolHookChain(List.of()), permissions,
                journal, guards, registry, new ExecPolicyService("allow", "", permissions));
        RunScope child = scope.asSubagent("child-approval", "coder", PermissionMode.ASK, data);
        controls.start(child.sessionId());
        var eventCenter = mock(com.miniagent.agent.core.SessionEventCenter.class);
        var event = new java.util.concurrent.atomic.AtomicReference<String>();
        var emitted = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (com.miniagent.common.MessageConstants.SSE_PERMISSION_ASK.equals(invocation.getArgument(1))) {
                event.set(invocation.getArgument(2)); emitted.countDown();
            }
            return null;
        }).when(eventCenter).publish(anyString(), anyString(), anyString());
        pipeline.setEventCenter(eventCenter);
        FutureTask<ToolInvocation> call = new FutureTask<>(() -> pipeline.invoke(
                ToolRequest.of(child, "write_file", writeArgs, 1, "child-run").withApprovalWait()));
        Thread.ofVirtual().start(call);
        assertThat(emitted.await(5, TimeUnit.SECONDS)).isTrue();
        String token = JSON.readTree(event.get()).path("grantToken").asText();
        assertThat(token).isNotBlank();
        verify(eventCenter).publish(eq(SESSION), eq(com.miniagent.common.MessageConstants.SSE_PERMISSION_ASK), anyString());
        verify(permissions, atLeastOnce()).get(eq(SESSION), any());
        verify(permissions, never()).get(eq(child.sessionId()), any());
        assertThat(permissions.grantAskTokenForResume(child.sessionId(), token, "write_file")).isEmpty();
        assertThat(permissions.grantAskTokenForResume(SESSION, token, "write_file")).isPresent();
        assertThat(call.get(5, TimeUnit.SECONDS).result().isSuccess()).isTrue();
        assertThat(handlerCalls).hasValue(1);
        assertThat(output).hasContent("delivered");
    }

    @Test void childExecCannotRelaxRootBlockOrAsk() {
        RunScope child = scope.asSubagent("child-exec", "coder", PermissionMode.ASK, data);
        controls.start(child.sessionId());
        permissions.setExecPolicyOverride(SESSION, ExecPolicy.BLOCK);
        assertThat(pipeline.invoke(ToolRequest.of(child, "exec_command", "{\"command\":\"echo probe\"}", 1, "child"))
                .outcome()).isEqualTo(ToolInvocation.Outcome.POLICY_DENIED);
        permissions.setExecPolicyOverride(SESSION, ExecPolicy.ASK);
        assertThat(pipeline.invoke(ToolRequest.of(child, "exec_command", "{\"command\":\"echo probe\"}", 2, "child"))
                .outcome()).isEqualTo(ToolInvocation.Outcome.PERMISSION_ASK);
        assertThat(handlerCalls).hasValue(0);
    }

    @Test void revokedAndReplacedGenerationCannotConsumePriorAdmission() throws Exception {
        AtomicInteger replacementCalls = new AtomicInteger();
        ToolInvocation result = queuedCall(scope, "write_file", writeArgs, () -> {
            registry.unregister("write_file");
            registry.registerStructured("write_file", "replacement",
                    ToolParams.generateSchema(WriteFileParams.class), raw -> {
                        replacementCalls.incrementAndGet();
                        return ToolResult.success("replacement ran");
                    });
        });
        assertThat(result.result().errorCode())
                .isEqualTo(com.miniagent.agent.tool.ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        assertThat(handlerCalls).hasValue(0);
        assertThat(replacementCalls).hasValue(0);
        assertThat(output).doesNotExist();
    }

    private ToolInvocation queuedCall(RunScope callScope, String tool, String args,
                                      Runnable permissionChange) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<Void> holder = new FutureTask<>(() -> guards.executeGuarded(
                tool, args, callScope.sessionId(), null, () -> {
                    held.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("holder timed out");
                    return null;
                }));
        Thread.ofVirtual().start(holder);
        FutureTask<ToolInvocation> call = new FutureTask<>(() -> pipeline.invoke(
                ToolRequest.of(callScope, tool, args, 1, "run")));
        try {
            assertThat(held.await(5, TimeUnit.SECONDS)).as("actual resource acquired by competing invocation").isTrue();
            Thread.ofVirtual().start(call);
            assertThat(queued.await(5, TimeUnit.SECONDS)).as("pipeline reached resource-lock wait").isTrue();
            assertThat(call.isDone()).isFalse();
            assertThat(handlerCalls).hasValue(0);
            permissionChange.run();
        } finally {
            release.countDown();
        }
        holder.get(5, TimeUnit.SECONDS);
        return call.get(5, TimeUnit.SECONDS);
    }

    private void assertRejectedWithoutSideEffect(ToolInvocation result) throws Exception {
        assertThat(result.outcome()).as(result.text()).isEqualTo(ToolInvocation.Outcome.POLICY_DENIED);
        assertThat(handlerCalls).hasValue(0);
        assertThat(output).doesNotExist();
        assertThat(journal.unresolved()).isEmpty();
        var records = Files.readAllLines(data.resolve("executor/action-journal.jsonl"));
        assertThat(JSON.readTree(records.getLast()).path("status").asText()).isEqualTo("FAILED");
    }
}
