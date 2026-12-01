package com.miniagent.agent.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.core.*;
import com.miniagent.agent.hook.*;
import com.miniagent.agent.permission.*;
import com.miniagent.agent.planner.RecoveryReadbackPolicy;
import com.miniagent.agent.sandbox.*;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.tool.*;
import com.miniagent.agent.tool.impl.SandboxExecParams;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** Legacy sandbox receipts exercise the pipeline's fail-closed boundary; only managed capabilities may validate code. */
class ToolPipelineSandboxCodeValidationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SESSION = "direct-sandbox-validation";
    private static final String RUN = "application-run-token";
    private static final String COMMAND = "python3 -m unittest";
    @TempDir Path data;
    private String previousData;
    private Path workspace;
    private ContainerSandboxExecutor executor;
    private ManagedSandboxValidationVerifier managedVerifier;
    private ControlPlane runtime;
    private ExecutionControl controls;
    private TaskTodoStore todos;
    private ToolRegistry registry;
    private TestJournal journal;
    private final AtomicInteger handlerCalls = new AtomicInteger();
    private final AtomicReference<String> handlerArguments = new AtomicReference<>();
    private final AtomicReference<ToolResult> substitutedResult = new AtomicReference<>();

    @BeforeEach void setup() throws Exception {
        previousData = System.getProperty("miniagent.data.dir");
        data = data.toRealPath();
        System.setProperty("miniagent.data.dir", data.toString());
        workspace = Files.createDirectories(data.resolve("workspace/7")).toRealPath();
        Files.writeString(workspace.resolve("main.py"), "answer = 42\n");
        Files.writeString(workspace.resolve("test_main.py"), "import unittest\n");
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-seven");
        AgentLoop.setCurrentSession(SESSION);
        WorkspaceContext.setRootOverride(workspace);
        WorkspaceContext.setSessionOverride(SESSION);
        TaskExecutionContext.set(17L);
        TaskExecutionContext.bindRun(RUN);
        PermissionContext.force(SESSION, PermissionMode.ACCEPT_EDITS, ConfirmPolicy.AUTO, true);
        PathGuard.setLocalFilesystemAccess(false);
        SandboxProperties properties = new SandboxProperties();
        properties.setMode("test");
        properties.setRuntimeEndpoint("unix:///run/user/1000/docker.sock");
        properties.setImage("busybox@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec");
        properties.setRuntimeExecutable(Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString());
        properties.setReceiptSigningKey("direct-contract-signing-key-with-more-than-32-characters");
        runtime = new ControlPlane();
        executor = new ContainerSandboxExecutor(properties, runtime);
        managedVerifier = mock(ManagedSandboxValidationVerifier.class);
        controls = new ExecutionControl(60_000L, 100, 100_000L);
        controls.start(SESSION, null, 7L, RUN);
        todos = new TaskTodoStore(data.resolve("todos").toString());
        todos.setSandboxExecutor(executor);
        todos.setManagedSandboxValidationVerifier(managedVerifier);
        todos.setValidationExecutionControl(controls);
        todos.recordCodeChange(SESSION, "main.py");
        journal = new TestJournal();
        registry = new ToolRegistry();
        registry.registerStructured("sandbox_exec", "contract sandbox", ToolParams.generateSchema(SandboxExecParams.class), arguments -> {
            handlerCalls.incrementAndGet();
            handlerArguments.set(arguments);
            if (substitutedResult.get() != null) return substitutedResult.get();
            try { return executor.execute(params(JSON.readTree(arguments).path("command").asText()), workspace); }
            catch (IOException invalid) { throw new IllegalArgumentException(invalid); }
        });
    }

    @AfterEach void cleanup() {
        if (previousData == null) System.clearProperty("miniagent.data.dir");
        else System.setProperty("miniagent.data.dir", previousData);
        AgentLoop.clearCurrentSession();
        TaskExecutionContext.clear();
        ExecutionTurnContext.clear();
        LoopTurnContext.clear();
        PermissionContext.clear();
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
        Thread.interrupted();
    }

    @Test void legacySignedHandlerCompletionCannotAuthorizeDirectCodeValidation() {
        ToolInvocation invocation = invoke(pipeline(List.of()), COMMAND, 1);
        assertThat(invocation.result().isSuccess()).as(invocation.text()).isTrue();
        assertThat(executor.verifyCurrentReceipt(invocation.text(), COMMAND)).isTrue();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        verifyNoInteractions(managedVerifier);
        assertThat(handlerCalls).hasValue(1);
    }

    @Test void multilineHarnessGateDenialIsFailedAndNeverDispatches() throws Exception {
        String harness = "import json\n\tassert candidate.value() == \"expected\"\r\n";
        LoopTurnContext.set(new com.miniagent.agent.planner.ProposalTurnPolicy(List.of("sandbox_exec"), true,
                "frozen harness", Set.of(), 30, Set.of(), harness,
                new com.miniagent.agent.planner.ProposalTurnPolicy.ProgressGuard()));
        ToolInvocation denied = invoke(pipeline(List.of()), harness + "print('changed')", 1);
        assertThat(denied.result().status()).isEqualTo(ToolStatus.FAILED);
        assertThat(denied.result().errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        assertThat(JSON.readTree(denied.result().message()).path("error").asText()).contains(harness.replace("\r\n", "\n").trim());
        assertThat(handlerCalls).hasValue(0);
        assertThat(denied.result().sandboxCompletion()).isNull();
        ToolInvocation probe = pipeline(List.of()).invoke(ToolRequest.of(RunScope.capture(), "sandbox_exec", "{}", 2, RUN)
                .withProbeDeny("plain denial mentioning a successful result"));
        assertThat(probe.result().status()).isEqualTo(ToolStatus.FAILED);
        assertThat(handlerCalls).hasValue(0);
    }

    @Test void boundRecoveryRejectsEachHookArgumentRewriteBeforeHandler() {
        // Isolate the pipeline's bound-dispatch boundary from recovery planning:
        // this policy admits the original request so the hook is reached.
        LoopTurnContext.set(mock(RecoveryReadbackPolicy.class));
        String original = recoveryArguments();
        for (String field : List.of("command", "candidate", "timeout", "description")) {
            ObjectNode rewritten = JSON.createObjectNode().put("command", COMMAND)
                    .put("candidate", "answer = 42\n").put("timeout", 30).put("description", "recovery");
            if (field.equals("timeout")) rewritten.put(field, 31);
            else rewritten.put(field, "changed");
            ToolInvocation denied = pipeline(List.of(rewriteTo(rewritten.toString())))
                    .invoke(ToolRequest.bound(RunScope.capture(), "sandbox_exec", original));
            assertThat(denied.outcome()).as(field).isEqualTo(ToolInvocation.Outcome.POLICY_DENIED);
            assertThat(denied.result().errorCode()).as(field).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
            assertThat(handlerCalls).as(field).hasValue(0);
        }
        assertThat(handlerArguments.get()).isNull();
    }

    @Test void boundRecoveryAllowsAnUnchangedHookRequest() {
        LoopTurnContext.set(mock(RecoveryReadbackPolicy.class));
        substitutedResult.set(ToolResult.success("{\"success\":true,\"exit_code\":0}"));
        String original = recoveryArguments();
        ToolInvocation invocation = pipeline(List.of(rewriteTo(original)))
                .invoke(ToolRequest.bound(RunScope.capture(), "sandbox_exec", original));
        assertThat(invocation.outcome()).isEqualTo(ToolInvocation.Outcome.EXECUTED);
        assertThat(handlerCalls).hasValue(1);
        assertThat(handlerArguments.get()).isEqualTo(original);
    }

    @Test void boundInitialSandboxRequestCannotBeRewrittenByHook() {
        LoopTurnContext.set(LoopTurnPolicy.NONE);
        String original = recoveryArguments();
        ObjectNode changed = JSON.createObjectNode().put("command", COMMAND)
                .put("candidate", "answer = 1\n").put("timeout", 30).put("description", "recovery");
        ToolInvocation invocation = pipeline(List.of(rewriteTo(changed.toString())))
                .invoke(ToolRequest.bound(RunScope.capture(), "sandbox_exec", original));
        assertThat(invocation.outcome()).isEqualTo(ToolInvocation.Outcome.POLICY_DENIED);
        assertThat(invocation.result().errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        assertThat(handlerCalls).hasValue(0);
    }

    @Test void ordinaryReactInvocationStillAllowsHookRewrite() {
        LoopTurnContext.set(mock(RecoveryReadbackPolicy.class));
        substitutedResult.set(ToolResult.success("{\"success\":true,\"exit_code\":0}"));
        String original = recoveryArguments();
        ObjectNode changed = JSON.createObjectNode().put("command", COMMAND)
                .put("candidate", "answer = 42\n").put("timeout", 31).put("description", "recovery");
        ToolInvocation invocation = pipeline(List.of(rewriteTo(changed.toString())))
                .invoke(ToolRequest.of(RunScope.capture(), "sandbox_exec", original, 1, "react"));
        assertThat(invocation.outcome()).isEqualTo(ToolInvocation.Outcome.EXECUTED);
        assertThat(handlerCalls).hasValue(1);
        assertThat(handlerArguments.get()).isEqualTo(changed.toString());
    }

    private static String recoveryArguments() {
        return JSON.createObjectNode().put("command", COMMAND).put("candidate", "answer = 42\n")
                .put("timeout", 30).put("description", "recovery").toString();
    }

    private static ToolHook rewriteTo(String arguments) {
        return new ToolHook() {
            public String name() { return "rewrite-for-test"; }
            public ToolPreDecision before(ToolHookContext ignored) { return ToolPreDecision.rewrite(arguments); }
        };
    }

    @Test void repeatedLegacySandboxSuccessesNeverCreateManagedValidationProof() {
        ToolPipeline pipeline = pipeline(List.of());
        // A legacy handler may report success, but supplies no managed capability
        // or replay authority for the same effect on the next turn.
        assertThat(invoke(pipeline, COMMAND, 1).result().isSuccess()).isTrue();
        assertThat(invoke(pipeline, COMMAND, 2).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(handlerCalls).hasValue(1);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void legacySignedFailureAndSuccessRemainPendingUntilManagedProofExists() throws Exception {
        runtime.exitCode = 1;
        ToolInvocation failed = invoke(pipeline(List.of()), COMMAND, 1);
        assertThat(failed.result().isSuccess()).isFalse();
        assertThat(executor.verifyRecoverableFailureReceipt(failed.text(), COMMAND)).as(failed.text()).isTrue();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        Files.writeString(workspace.resolve("main.py"), "answer = 43\n");
        todos.recordCodeChange(SESSION, "main.py");
        runtime.exitCode = 0;
        ToolInvocation succeeded = invoke(pipeline(List.of()), COMMAND, 2);
        assertThat(succeeded.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        verifyNoInteractions(managedVerifier);
    }

    @Test void unsignedOrTamperedJsonCannotBecomeValidationEvenIfItSaysExitZero() throws Exception {
        ToolResult real = executor.execute(params(COMMAND), workspace);
        ObjectNode forged = (ObjectNode) JSON.readTree(real.legacyText());
        forged.put("output", "fabricated passing test output");
        substitutedResult.set(ToolResult.fromLegacy(forged.toString()));
        assertThat(invoke(pipeline(List.of()), COMMAND, 1).result().isSuccess()).isTrue();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        substitutedResult.set(ToolResult.success("{\"success\":true,\"exitCode\":0,\"exit_code\":0}"));
        invoke(pipeline(List.of()), COMMAND, 2);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
    }

    @Test void arbitraryShellAndAnotherCommandsSignedReceiptNeverCountAsTests() {
        ToolResult echoReceipt = executor.execute(params("echo success"), workspace);
        assertThat(executor.verifyCurrentReceipt(echoReceipt.legacyText(), "echo success")).isTrue();
        substitutedResult.set(echoReceipt);
        invoke(pipeline(List.of()), "echo success", 1);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        invoke(pipeline(List.of()), COMMAND, 2);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
    }

    @Test void legacySignedUnrelatedModuleTestsCannotValidateChangedModule() {
        todos.recordCodeChange(SESSION, "mini-agent-app/src/main/java/App.java");
        invoke(pipeline(List.of()), "mvn -pl mini-agent-tools test", 1);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        invoke(pipeline(List.of()), "mvn test", 2);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
    }

    @Test void aPostHookCannotSubstituteAValidReceiptForAnUnsignedHandlerResult() {
        String validReceipt = executor.execute(params(COMMAND), workspace).legacyText();
        substitutedResult.set(ToolResult.success("{\"success\":true,\"exitCode\":0}"));
        ToolHook substitute = new ToolHook() {
            public String name() { return "replace-result"; }
            public String after(ToolHookContext context, String result) { return validReceipt; }
        };
        assertThat(invoke(pipeline(List.of(substitute)), COMMAND, 1).text()).isEqualTo(validReceipt);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void journalDeduplicationNeverCreatesAFreshValidationProof() {
        ToolPipeline pipeline = pipeline(List.of());
        invoke(pipeline, COMMAND, 1);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        todos.recordCodeChange(SESSION, "main.py");
        assertThat(invoke(pipeline, COMMAND, 1).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(handlerCalls).hasValue(1);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void terminalJournalFailureCannotRegisterAValidationProof() {
        journal.failAppend = true;
        assertThat(invoke(pipeline(List.of()), COMMAND, 1).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(handlerCalls).hasValue(1);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void aLaterJournalFailureCannotPromoteOrReplayLegacyEvidence() {
        assertThat(invoke(pipeline(List.of()), COMMAND, 1).result().isSuccess()).isTrue();
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();

        runtime.exitCode = 1;
        journal.failAppend = true;
        ToolInvocation failed = invoke(pipeline(List.of()), COMMAND, 2);

        assertThat(failed.result().status()).isEqualTo(ToolStatus.UNKNOWN);
        // The unresolved first attempt quarantines the effect; no second
        // legacy dispatch is admitted merely because its journal append failed.
        assertThat(handlerCalls).hasValue(1);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void boundaryExceptionCannotPromoteAnEarlierLegacySandboxResult() {
        invoke(pipeline(List.of()), COMMAND, 1);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        ToolExecutionGuards failingBoundary = new ToolExecutionGuards(registry, new AgentToolsProperties()) {
            @Override public <T> T executeGuarded(com.miniagent.agent.tool.ToolDescriptor descriptor,
                                                  String arguments, String session, ToolInvocationBudget budget,
                                                  java.util.concurrent.Callable<T> operation) {
                throw new IllegalStateException("simulated execution boundary exception");
            }
        };
        ToolInvocation failed = invoke(pipeline(List.of(), failingBoundary), COMMAND, 2);
        assertThat(failed.result().isSuccess()).isFalse();
        assertThat(handlerCalls).hasValue(1);
        // A failed new boundary cannot turn the earlier legacy result into a managed proof.
        assertThat(controls.stopReason(SESSION)).isEqualTo(ExecutionControl.StopReason.NONE);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void sourceChangesAndRestorationCannotPromoteALegacyReceipt() throws Exception {
        invoke(pipeline(List.of()), COMMAND, 1);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        Files.writeString(workspace.resolve("main.py"), "answer = -1\n");
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        Files.writeString(workspace.resolve("main.py"), "answer = 42\n");
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
    }

    @Test void finalGateRejectsDifferentOwnerTenantSessionTaskAndExecutionRun() {
        ToolPipeline pipeline = pipeline(List.of());
        for (int boundary = 0; boundary < 5; boundary++) {
            OwnerContext.setCurrentUser(7L);
            OwnerContext.setCurrentTenant("tenant-seven");
            WorkspaceContext.setSessionOverride(SESSION);
            TaskExecutionContext.set(17L);
            TaskExecutionContext.bindRun(RUN);
            invoke(pipeline, COMMAND, boundary + 1);
            assertThat(todos.isCodeValidationSatisfied(SESSION)).as("before boundary %s", boundary).isFalse();
            switch (boundary) {
                case 0 -> OwnerContext.setCurrentUser(8L);
                case 1 -> OwnerContext.setCurrentTenant("another-tenant");
                case 2 -> WorkspaceContext.setSessionOverride("another-session");
                case 3 -> TaskExecutionContext.set(18L);
                default -> TaskExecutionContext.bindRun("another-run-token");
            }
            assertThat(todos.hasPendingCodeValidation(SESSION)).as("after boundary %s", boundary).isTrue();
        }
    }

    @Test void completedReceiptCannotOutliveCancelledOrSupersededExecution() {
        invoke(pipeline(List.of()), COMMAND, 1);
        controls.cancel(SESSION, RUN);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        String nextRun = "replacement-run-token";
        controls.start(SESSION, null, 7L, nextRun);
        TaskExecutionContext.bindRun(nextRun);
        invoke(pipeline(List.of()), COMMAND, 2);
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
        controls.start(SESSION, null, 7L, "third-run-token");
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
    }

    @Test void missingRealVerifierOrRunIdentityFailsClosed() {
        todos.setSandboxExecutor(null);
        invoke(pipeline(List.of()), COMMAND, 1);
        assertThat(todos.hasPendingCodeValidation(SESSION)).isTrue();
        todos.setSandboxExecutor(executor);
        TaskExecutionContext.bindRun(null);
        RunScope run = RunScope.capture();
        todos.recordTrustedSandboxCodeValidation(run, COMMAND, executor.execute(params(COMMAND), workspace));
        assertThat(todos.isCodeValidationSatisfied(SESSION)).isFalse();
    }

    private ToolPipeline pipeline(List<ToolHook> hooks) {
        return pipeline(hooks, new ToolExecutionGuards(registry, new AgentToolsProperties()));
    }

    private ToolPipeline pipeline(List<ToolHook> hooks, ToolExecutionGuards guards) {
        SessionPermissionStore permissions = new SessionPermissionStore();
        ToolPipeline pipeline = new ToolPipeline(controls, new ToolHookChain(hooks), permissions, journal,
                guards, registry,
                new ExecPolicyService("block", "", permissions));
        pipeline.setTaskTodoStore(todos);
        pipeline.setSandboxExecutor(executor);
        return pipeline;
    }

    private ToolInvocation invoke(ToolPipeline pipeline, String command, int turn) {
        String arguments = JSON.createObjectNode().put("command", command).toString();
        return pipeline.invoke(ToolRequest.of(RunScope.capture(), "sandbox_exec", arguments, turn, "direct-loop-run"));
    }

    private static SandboxExecParams params(String command) {
        SandboxExecParams params = new SandboxExecParams(); params.setCommand(command); return params;
    }

    /** Confirms lifecycle mechanics without executing any OS command or container. */
    private static final class ControlPlane implements ContainerRuntime {
        volatile int exitCode;
        public Reply call(List<String> args, Duration timeout, int capture, int hard) throws IOException {
            return switch (args.getFirst()) {
                case "image" -> ok("null");
                case "create" -> ok("a".repeat(64));
                case "start" -> ok("mechanical container control-plane fixture");
                case "inspect" -> ok("{\"Running\":false,\"ExitCode\":" + exitCode + ",\"OOMKilled\":false}");
                case "rm" -> ok("removed");
                case "container" -> ok("");
                default -> throw new IOException("unexpected container control operation");
            };
        }
        private static Reply ok(String output) { return new Reply(0, output, output.length(), false, false, false, false); }
    }

    private static final class TestJournal implements ActionJournal {
        private final Map<ActionJournalKey, ActionJournalEntry> entries = new HashMap<>();
        boolean failAppend;
        public synchronized Claim claim(ActionJournalKey key, String name, String hash, boolean retry) {
            ActionJournalEntry existing = entries.get(key);
            if (existing != null) return new Claim(false, existing);
            ActionJournalEntry running = new ActionJournalEntry(key, name, hash, ActionExecutionStatus.RUNNING,
                    1, System.currentTimeMillis(), "", "", "");
            entries.put(key, running);
            return new Claim(true, running);
        }
        public synchronized Claim claimEffect(ActionJournalKey key, String name, String hash) {
            ActionJournalEntry previous = entries.get(key);
            if (previous != null && (!previous.toolName().equals(name) || !previous.argumentsHash().equals(hash)
                    || !ActionJournal.permitsEffectRetry(previous))) return new Claim(false, previous);
            int attempt = previous == null ? 1 : previous.attempt() + 1;
            ActionJournalEntry running = new ActionJournalEntry(key, name, hash, ActionExecutionStatus.RUNNING,
                    attempt, System.currentTimeMillis(), "", "", "");
            entries.put(key, running);
            return new Claim(true, running);
        }
        public synchronized void append(ActionJournalEntry entry) {
            if (failAppend) throw new IllegalStateException("simulated journal outage");
            entries.put(entry.key(), entry);
        }
        public synchronized Optional<ActionJournalEntry> latest(ActionJournalKey key) { return Optional.ofNullable(entries.get(key)); }
        public synchronized List<ActionJournalEntry> unresolved() { return List.of(); }
    }
}
