package com.miniagent.agent.planner;

import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.core.LoopTurnPolicy;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryExecutionGuardTest {
    private static final String PATH = "D:/workspace/index.html";
    private static final String TEST_COMMAND = "python3 -m unittest discover -s tests";

    @Test void failedOfflineTestsCanContinueThroughReadRepairAndIndependentSandboxRetest() throws Exception {
        TaskNode failedTest = testNode("failed-test", TaskNodeStatus.FAILED)
                .withOutput(ExecutionEvidence.build("tests failed", List.of(
                        AiMessage.from(ToolExecutionRequest.builder().id("sandbox-1").name("sandbox_exec")
                                .arguments(JSON_COMMAND).build()),
                        ToolExecutionResultMessage.from("sandbox-1", "sandbox_exec", ToolResult.failure(
                                ToolErrorCode.EXECUTION_FAILED, "sandbox command exited with 1", false,
                                "{\"success\":false,\"errorCode\":\"EXECUTION_FAILED\",\"exit_code\":1,\"output\":\"AssertionError: expected 2, got 1\"}").legacyText()))))
                .withToolStatus(ToolStatus.FAILED);
        StateSnapshot source = snapshot(failedTest);
        TaskNode repair = node("repair-source", TaskNodeStatus.PENDING);
        TaskNode retest = testNode("retest", TaskNodeStatus.PENDING)
                .withIdentityAndDependencies("retest", List.of(repair.id()));
        TaskGraph graph = new TaskGraph(List.of(repair, retest));
        StateSnapshot recovery = RecoveryExecutionGuard.register(
                source.revisePlan(graph, source.goal(), "repair-source-and-retest"), source, graph);

        // Preserve the mutation guard for the real host source repair.
        assertThat(RecoveryExecutionGuard.requiresVerification(recovery, repair)).isTrue();
        assertThat(RecoveryExecutionGuard.check(recovery, repair, write(repair, PATH), null).allowed()).isFalse();
        assertThat(RecoveryExecutionGuard.check(recovery, repair, write(repair, PATH),
                RecoveryExecutionGuard.Verification.of(recovery, repair.id(),
                        evidence("read_file", "{\"path\":\"" + PATH + "\"}", true))).allowed()).isTrue();

        StateSnapshot repaired = recovery.withGraph(recovery.graph().replace(repair.withStatus(TaskNodeStatus.SUCCESS)));
        var policy = new RecoveryReadbackPolicy(repaired, retest, LoopTurnPolicy.NONE);
        // A sandbox command has no host path; arbitrary path evidence cannot be
        // required here. Both pre-hook and final post-hook admission must pass.
        assertThat(policy.denyToolInvocation("sandbox_exec", JSON_COMMAND)).isNull();
        assertThat(policy.denyRewrittenToolInvocation("sandbox_exec", JSON_COMMAND)).isNull();
        assertThat(RecoveryExecutionGuard.check(repaired, retest,
                action(retest, "sandbox_exec", Map.of("command", TEST_COMMAND)), null).allowed()).isTrue();
        assertThat(com.miniagent.agent.tool.ToolConcurrencyPolicy.isReadOnly("sandbox_exec", JSON_COMMAND)).isFalse();
        assertThat(RecoveryExecutionGuard.check(repaired, retest,
                action(retest, "exec_command", Map.of("command", TEST_COMMAND)), null).allowed()).isFalse();
        assertThat(RecoveryExecutionGuard.check(repaired, retest,
                action(retest, "sandbox_exec", Map.of("command", "echo fake success")), null).code())
                .isEqualTo("RECOVERY_SANDBOX_COMMAND_MISMATCH");
        assertThat(RecoveryExecutionGuard.check(repaired, retest,
                action(retest, "sandbox_exec", Map.of("command", TEST_COMMAND, "workspaceWriteback", true)), null).allowed()).isFalse();
    }

    @Test void unknownResultsCannotUseTheOfflineSandboxRecoveryException() {
        TaskNode failedTest = testNode("test", TaskNodeStatus.FAILED);
        StateSnapshot recovery = register(snapshot(node("old-write", TaskNodeStatus.FAILED)), failedTest);
        TaskNode unknown = failedTest.withStatus(TaskNodeStatus.OUTCOME_UNKNOWN).withToolStatus(ToolStatus.UNKNOWN);
        StateSnapshot unresolved = recovery.withGraph(recovery.graph().replace(unknown));
        assertThat(RecoveryExecutionGuard.check(unresolved, unknown,
                action(unknown, "sandbox_exec", Map.of("command", TEST_COMMAND)), null).code())
                .isEqualTo("RECOVERY_SANDBOX_OUTCOME_UNKNOWN");

        TaskNode anotherUnknown = node("other", TaskNodeStatus.OUTCOME_UNKNOWN).withToolStatus(ToolStatus.UNKNOWN);
        unresolved = recovery.withGraph(new TaskGraph(List.of(failedTest, anotherUnknown)));
        assertThat(RecoveryExecutionGuard.check(unresolved, failedTest,
                action(failedTest, "sandbox_exec", Map.of("command", TEST_COMMAND)), null).allowed()).isFalse();
        TaskNode altered = failedTest.withDoneWhen(DoneWhen.command("echo fake success"));
        assertThat(RecoveryExecutionGuard.check(recovery, altered,
                action(altered, "sandbox_exec", Map.of("command", "echo fake success")), null).code())
                .isEqualTo("RECOVERY_SANDBOX_SCOPE_INVALID");
    }

    private static final String JSON_COMMAND = "{\"command\":\"" + TEST_COMMAND + "\"}";

    @Test void wasiCandidateRepairPreservesFrozenHarnessAcrossBothAdmissionHooks() throws Exception {
        String harness = "assert candidate.solve([2, 3]) == 6";
        TaskNode retest = testNode("retest", TaskNodeStatus.PENDING).withDoneWhen(DoneWhen.command(harness));
        StateSnapshot recovery = register(snapshot(node("old-write", TaskNodeStatus.FAILED)), retest);
        var args = Map.<String, Object>of("command", harness,
                "candidate", "def solve(values):\n    return __import__('math').prod(values)", "timeout", 30, "description", "repair");
        assertThat(RecoveryExecutionGuard.check(recovery, retest, action(retest, "sandbox_exec", args), null).allowed()).isTrue();
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(args);
        var policy = new RecoveryReadbackPolicy(recovery, retest, LoopTurnPolicy.NONE);
        assertThat(policy.denyToolInvocation("sandbox_exec", json)).isNull();
        assertThat(policy.denyRewrittenToolInvocation("sandbox_exec", json)).isNull();
        assertThat(RecoveryExecutionGuard.check(recovery, retest, action(retest, "sandbox_exec",
                Map.of("command", "assert True", "candidate", "def solve(values): return 6")), null).code())
                .isEqualTo("RECOVERY_SANDBOX_COMMAND_MISMATCH");
        assertThat(RecoveryExecutionGuard.check(recovery, retest, action(retest, "sandbox_exec",
                Map.of("command", harness, "candidate", "pass", "writeback", true)), null).code())
                .isEqualTo("RECOVERY_SANDBOX_COMMAND_MISMATCH");
    }

    @Test void candidateSizeIsMeasuredInUtf8AndCombinedWithTheFrozenHarness() {
        String harness = "assert True";
        TaskNode retest = testNode("retest", TaskNodeStatus.PENDING).withDoneWhen(DoneWhen.command(harness));
        StateSnapshot recovery = register(snapshot(node("old-write", TaskNodeStatus.FAILED)), retest);
        int remaining = 65_536 - harness.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertThat(RecoveryExecutionGuard.check(recovery, retest, action(retest, "sandbox_exec",
                Map.of("command", harness, "candidate", "x".repeat(remaining))), null).allowed()).isTrue();
        for (Object invalid : List.of("", " \n\t", 12, List.of("pass"), Map.of("source", "pass"),
                "x".repeat(remaining + 1), "界".repeat(22_000), "\uD800")) {
            assertThat(RecoveryExecutionGuard.check(recovery, retest, action(retest, "sandbox_exec",
                    Map.of("command", harness, "candidate", invalid)), null).code())
                    .isEqualTo("RECOVERY_SANDBOX_CANDIDATE_INVALID");
        }
        assertThat(RecoveryExecutionGuard.check(recovery, retest, action(retest, "sandbox_exec",
                Map.of("command", harness)), null).allowed()).isTrue();
    }

    @Test void computeRecoveryRetainsFrozenCommandAndUnknownOutcomeFences() throws Exception {
        String harness = "assert candidate.solve([2, 3]) == 6";
        String repaired = "def solve(values): return 6";
        TaskNode candidate = new TaskNode("calculate", "离线计算结果", "compute", List.of(), List.of(),
                List.of("result"), TaskNodeStatus.PENDING, 50, DoneWhen.command(harness), "sandbox_exec",
                Map.of("command", harness, "candidate", repaired), "", List.of(), "", 0, "");
        StateSnapshot recovery = register(snapshot(node("old-write", TaskNodeStatus.FAILED)), candidate);
        var args = Map.<String, Object>of("command", harness, "candidate", repaired);
        assertThat(RecoveryExecutionGuard.check(recovery, candidate, action(candidate, "sandbox_exec", args), null)
                .allowed()).isTrue();
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(args);
        var policy = new RecoveryReadbackPolicy(recovery, candidate, LoopTurnPolicy.NONE);
        assertThat(policy.denyToolInvocation("sandbox_exec", json)).isNull();
        assertThat(policy.denyRewrittenToolInvocation("sandbox_exec", json)).isNull();
        assertThat(RecoveryExecutionGuard.check(recovery, candidate, action(candidate, "sandbox_exec",
                Map.of("command", "assert True", "candidate", "pass")), null).code())
                .isEqualTo("RECOVERY_SANDBOX_COMMAND_MISMATCH");
        var oldArgs = Map.<String, Object>of("command", harness, "candidate", "def solve(values): return 0");
        assertThat(RecoveryExecutionGuard.check(recovery, candidate, action(candidate, "sandbox_exec", oldArgs), null).code())
                .isEqualTo("RECOVERY_SANDBOX_CANDIDATE_MISMATCH");
        assertThat(RecoveryExecutionGuard.check(recovery, candidate,
                action(candidate, "sandbox_exec", Map.of("command", harness)), null).code())
                .isEqualTo("RECOVERY_SANDBOX_CANDIDATE_MISMATCH");
        String oldJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(oldArgs);
        assertThat(policy.denyToolInvocation("sandbox_exec", oldJson)).contains("候选源码");
        assertThat(policy.denyRewrittenToolInvocation("sandbox_exec", oldJson)).contains("候选源码");
        TaskNode unknown = candidate.withStatus(TaskNodeStatus.OUTCOME_UNKNOWN).withToolStatus(ToolStatus.UNKNOWN);
        assertThat(RecoveryExecutionGuard.check(recovery.withGraph(recovery.graph().replace(unknown)), unknown,
                action(unknown, "sandbox_exec", args), null).code()).isEqualTo("RECOVERY_SANDBOX_OUTCOME_UNKNOWN");
    }

    @Test void computeRecoveryDirectInlineCannotIntroduceUnplannedCandidate() {
        String harness = "print(6)";
        TaskNode direct = new TaskNode("calculate", "离线计算结果", "compute", List.of(), List.of(),
                List.of("result"), TaskNodeStatus.PENDING, 50, DoneWhen.command(harness), "sandbox_exec",
                Map.of("command", harness), "", List.of(), "", 0, "");
        StateSnapshot recovery = register(snapshot(node("old-write", TaskNodeStatus.FAILED)), direct);

        assertThat(RecoveryExecutionGuard.check(recovery, direct,
                action(direct, "sandbox_exec", Map.of("command", harness)), null).allowed()).isTrue();
        assertThat(RecoveryExecutionGuard.check(recovery, direct,
                action(direct, "sandbox_exec", Map.of("command", harness, "candidate", "pass")), null).code())
                .isEqualTo("RECOVERY_SANDBOX_CANDIDATE_MISMATCH");
    }

    @Test void currentRunningMarkerAdmitsOnlyItsOwnFrozenSandboxVerification() {
        TaskNode pending = testNode("retest", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node("old-write", TaskNodeStatus.FAILED)), pending);
        // PlanningLoop persists this marker before dispatching the current node.
        TaskNode running = pending.withStatus(TaskNodeStatus.RUNNING).withToolStatus(ToolStatus.UNKNOWN);
        StateSnapshot inFlight = recovery.withGraph(recovery.graph().replace(running));

        assertThat(RecoveryExecutionGuard.check(inFlight, running,
                action(running, "sandbox_exec", Map.of("command", TEST_COMMAND)), null).allowed()).isTrue();
        assertThat(RecoveryExecutionGuard.check(inFlight, running,
                action(running, "sandbox_exec", Map.of("command", "echo forged")), null).code())
                .isEqualTo("RECOVERY_SANDBOX_COMMAND_MISMATCH");

        TaskNode otherRunning = node("other", TaskNodeStatus.RUNNING).withToolStatus(ToolStatus.UNKNOWN);
        StateSnapshot anotherInFlight = inFlight.withGraph(new TaskGraph(List.of(running, otherRunning)));
        assertThat(RecoveryExecutionGuard.check(anotherInFlight, running,
                action(running, "sandbox_exec", Map.of("command", TEST_COMMAND)), null).code())
                .isEqualTo("RECOVERY_SANDBOX_OUTCOME_UNKNOWN");

        TaskNode stoppedUnknown = running.withStatus(TaskNodeStatus.PENDING);
        StateSnapshot interrupted = inFlight.withGraph(inFlight.graph().replace(stoppedUnknown));
        assertThat(RecoveryExecutionGuard.check(interrupted, stoppedUnknown,
                action(stoppedUnknown, "sandbox_exec", Map.of("command", TEST_COMMAND)), null).code())
                .isEqualTo("RECOVERY_SANDBOX_OUTCOME_UNKNOWN");
    }

    @Test void currentRunningMarkerCannotHideInheritedUnknownEffects() {
        TaskNode original = node("original", TaskNodeStatus.OUTCOME_UNKNOWN)
                .withToolStatus(ToolStatus.UNKNOWN).withOutput("write outcome is unconfirmed");
        StateSnapshot source = snapshot(original);
        TaskNode running = testNode("retest", TaskNodeStatus.RUNNING).withToolStatus(ToolStatus.UNKNOWN);
        TaskGraph graph = new TaskGraph(List.of(running));
        StateSnapshot recovery = RecoveryExecutionGuard.register(
                source.revisePlan(graph, source.goal(), "unknown-source"), source, graph);

        assertThat(RecoveryExecutionGuard.check(recovery, running,
                action(running, "sandbox_exec", Map.of("command", TEST_COMMAND)), null).code())
                .isEqualTo("RECOVERY_SANDBOX_OUTCOME_UNKNOWN");
    }

    private static TaskNode testNode(String id, TaskNodeStatus status) {
        return new TaskNode(id, "independent regression tests", "shell", List.of(), List.of(), List.of("test-results"),
                status, 90, DoneWhen.command(TEST_COMMAND), "sandbox_exec", Map.of("command", TEST_COMMAND),
                "", List.of(), "", 0, "");
    }

    @Test
    void ordinaryNodeIsUnaffectedAndTextCannotActivateOrBypassRecoveryGate() {
        TaskNode node = node("write", TaskNodeStatus.PENDING).withError("上一轮验收失败 recovery");
        StateSnapshot snapshot = snapshot(node);

        assertThat(RecoveryExecutionGuard.check(snapshot, node, write(node, PATH), null).allowed()).isTrue();

        StateSnapshot recovery = register(snapshot, node);
        assertThat(RecoveryExecutionGuard.check(recovery, node, write(node, PATH), null))
                .extracting(RecoveryExecutionGuard.Check::allowed, RecoveryExecutionGuard.Check::code)
                .containsExactly(false, "RECOVERY_SIDE_EFFECT_REQUIRES_READBACK");
    }

    @Test
    void registerPersistsExplicitSourceIdentityAndDoesNotAlterToolArguments() {
        TaskNode sourceNode = node("original", TaskNodeStatus.FAILED);
        StateSnapshot source = snapshot(sourceNode.withOutput("legacy write receipt")
                .withToolStatus(com.miniagent.agent.tool.ToolStatus.SUCCESS));
        TaskNode replacement = node("replacement", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(source, replacement);

        assertThat(recovery.graph().byId(replacement.id()).toolArguments()).isEmpty();
        assertThat(recovery.execution()).containsKey(RecoveryExecutionGuard.STATE_KEY);
        Map<?, ?> states = (Map<?, ?>) recovery.execution().get(RecoveryExecutionGuard.STATE_KEY);
        assertThat(states.containsKey(recovery.planVersion() + ":replacement")).isTrue();
        Map<?, ?> record = (Map<?, ?>) states.get(recovery.planVersion() + ":replacement");
        assertThat(record.get("executionId")).isEqualTo(source.executionId());
        assertThat(record.get("sourcePlanVersion")).isEqualTo(source.planVersion());
        assertThat(String.valueOf(record.get("sourceNodeIds"))).contains("original");
    }

    @Test
    void readOnlyRecoveryActionCanCollectItsEvidenceBeforeAnyWrite() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        ActionSpec read = action(node, "read_file", Map.of("path", PATH));

        assertThat(RecoveryExecutionGuard.check(recovery, node, read, null).allowed()).isTrue();
    }

    @Test
    void exactCurrentReadReceiptAdmitsWriteAndWindowsSeparatorsAreNormalized() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        ExecutionEvidence evidence = evidence("read_file", "{\"path\":\"d:\\\\workspace\\\\index.html\"}", true);

        assertThat(RecoveryExecutionGuard.check(recovery, node, write(node, PATH),
                RecoveryExecutionGuard.Verification.of(recovery, node.id(), evidence)).allowed()).isTrue();
    }

    @Test
    void anotherExecutionPlanOrNodeCannotSupplyTheReadReceipt() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        ExecutionEvidence evidence = evidence("read_file", "{\"path\":\"" + PATH + "\"}", true);

        for (RecoveryExecutionGuard.Verification verification : List.of(
                new RecoveryExecutionGuard.Verification("different-execution", recovery.planVersion(), node.id(), evidence),
                new RecoveryExecutionGuard.Verification(recovery.executionId(), recovery.planVersion() - 1, node.id(), evidence),
                new RecoveryExecutionGuard.Verification(recovery.executionId(), recovery.planVersion(), "different-node", evidence),
                new RecoveryExecutionGuard.Verification(recovery.executionId(), recovery.planVersion(), "", evidence))) {
            assertThat(RecoveryExecutionGuard.check(recovery, node, write(node, PATH), verification).code())
                    .isEqualTo("RECOVERY_VERIFICATION_SCOPE_MISMATCH");
        }
    }

    @Test
    void claimsFailedReadsAndUnpairedOrTruncatedReceiptsCannotAuthorizeWrite() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        ExecutionEvidence paired = evidence("read_file", "{\"path\":\"" + PATH + "\"}", true);
        ExecutionEvidence failed = evidence("read_file", "{\"path\":\"" + PATH + "\"}", false);
        ExecutionEvidence truncated = new ExecutionEvidence(paired.observations(), "",
                new ExecutionEvidence.Completeness(false, true, 1, 1, 0, 0, 0));
        ExecutionEvidence unpaired = new ExecutionEvidence(paired.observations(), "",
                new ExecutionEvidence.Completeness(false, false, 2, 1, 1, 0, 0));

        for (ExecutionEvidence evidence : List.of(ExecutionEvidence.claims("read_file " + PATH + " succeeded"),
                failed, truncated, unpaired)) {
            assertThat(RecoveryExecutionGuard.check(recovery, node, write(node, PATH),
                    RecoveryExecutionGuard.Verification.of(recovery, node.id(), evidence)).allowed()).isFalse();
        }
    }

    @Test
    void targetTextInReceiptOrQueryDoesNotCountAsReadingTheTarget() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        ExecutionEvidence anotherFile = evidence("read_file", "{\"path\":\"D:/workspace/other.txt\"}",
                ToolResult.success("Contents mention " + PATH).legacyText());
        ExecutionEvidence query = evidence("search_code", "{\"query\":\"" + PATH + "\",\"path\":\"D:/workspace\"}", true);
        ExecutionEvidence prefix = evidence("read_file", "{\"path\":\"" + PATH + ".backup\"}", true);
        for (ExecutionEvidence evidence : List.of(anotherFile, query, prefix)) {
            assertThat(RecoveryExecutionGuard.check(recovery, node, write(node, PATH),
                    RecoveryExecutionGuard.Verification.of(recovery, node.id(), evidence)).code())
                    .isEqualTo("RECOVERY_READBACK_MISSING");
        }
    }

    @Test
    void arbitraryReadCannotAuthorizeAnUnboundExternalSideEffect() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        ExecutionEvidence evidence = evidence("read_file", "{\"path\":\"" + PATH + "\"}", true);
        ActionSpec external = action(node, "exec_command", Map.of("command", "npm install"));

        assertThat(RecoveryExecutionGuard.check(recovery, node, external,
                RecoveryExecutionGuard.Verification.of(recovery, node.id(), evidence)).code())
                .isEqualTo("RECOVERY_TARGET_UNVERIFIABLE");
    }

    @Test
    void legacyObservationWithoutPairMetadataCannotAuthorizeWrite() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        ExecutionEvidence evidence = new ExecutionEvidence(List.of(new ExecutionEvidence.Observation(
                "read_file", "{\"path\":\"" + PATH + "\"}", "SUCCESS", "read ok")), "",
                new ExecutionEvidence.Completeness(true, false, 1, 1, 0, 0, 0));

        assertThat(RecoveryExecutionGuard.check(recovery, node, write(node, PATH),
                RecoveryExecutionGuard.Verification.of(recovery, node.id(), evidence)).allowed()).isFalse();
    }

    @Test
    void pureReadFailureDoesNotGuardOrdinaryDeliveryOrVerification() {
        TaskNode readOnly = node("inspect", TaskNodeStatus.FAILED).withCapability("file_read")
                .withDoneWhen(DoneWhen.note()).withOutput(ExecutionEvidence.build("", List.of()))
                .withToolStatus(com.miniagent.agent.tool.ToolStatus.SUCCESS);
        StateSnapshot source = snapshot(readOnly);
        TaskNode delivery = node("deliver", TaskNodeStatus.PENDING).withCapability("deliver");
        StateSnapshot recovery = RecoveryExecutionGuard.register(
                source.revisePlan(new TaskGraph(List.of(delivery)), source.goal(), "read-failure"),
                source, new TaskGraph(List.of(delivery)));

        assertThat(RecoveryExecutionGuard.requiresVerification(recovery, delivery)).isFalse();
        assertThat(RecoveryExecutionGuard.check(recovery, delivery,
                action(delivery, "exec_command", Map.of("command", "npm test")), null).allowed()).isTrue();
    }

    @Test
    void pairedMutationRecordsTheActualSourceToolAndTarget() {
        List<ChatMessage> messages = List.of(
                AiMessage.from(ToolExecutionRequest.builder().id("write1").name("write_file")
                        .arguments("{\"path\":\"" + PATH + "\",\"content\":\"page\"}").build()),
                ToolExecutionResultMessage.from("write1", "write_file", ToolResult.success("written").legacyText()));
        TaskNode original = node("original", TaskNodeStatus.FAILED)
                .withOutput(ExecutionEvidence.build("", messages));
        StateSnapshot source = snapshot(original);
        TaskNode replacement = node("replacement", TaskNodeStatus.PENDING);
        TaskGraph graph = new TaskGraph(List.of(replacement));
        StateSnapshot recovery = RecoveryExecutionGuard.register(
                source.revisePlan(graph, source.goal(), "recovery"), source, graph);
        Map<?, ?> states = (Map<?, ?>) recovery.execution().get(RecoveryExecutionGuard.STATE_KEY);
        Map<?, ?> record = (Map<?, ?>) states.get(recovery.planVersion() + ":replacement");
        List<?> effects = (List<?>) record.get("sourceEffects");

        assertThat(effects).hasSize(1);
        assertThat(((Map<?, ?>) effects.get(0)).get("tool")).isEqualTo("write_file");
        assertThat(((Map<?, ?>) effects.get(0)).get("target")).isEqualTo(PATH);
    }

    @Test
    void anotherReplanCannotEraseUnresolvedPriorSideEffects() {
        TaskNode original = node("original", TaskNodeStatus.FAILED)
                .withOutput("legacy successful write")
                .withToolStatus(com.miniagent.agent.tool.ToolStatus.SUCCESS);
        StateSnapshot source = snapshot(original);
        TaskNode first = node("first", TaskNodeStatus.PENDING);
        TaskGraph firstGraph = new TaskGraph(List.of(first));
        StateSnapshot recovered = RecoveryExecutionGuard.register(
                source.revisePlan(firstGraph, source.goal(), "first-replan"), source, firstGraph);
        TaskNode second = node("second", TaskNodeStatus.PENDING);
        TaskGraph secondGraph = new TaskGraph(List.of(second));
        StateSnapshot recoveredAgain = RecoveryExecutionGuard.register(
                recovered.revisePlan(secondGraph, recovered.goal(), "second-replan"), recovered, secondGraph);

        assertThat(RecoveryExecutionGuard.check(recoveredAgain, second, write(second, PATH), null).allowed())
                .isFalse();
    }

    @Test
    void legacyNonArtifactExternalSideEffectKeepsTheGuard() {
        TaskNode original = node("post", TaskNodeStatus.FAILED).withCapability("http_post")
                .withDoneWhen(DoneWhen.note()).withOutput("posted")
                .withToolStatus(com.miniagent.agent.tool.ToolStatus.SUCCESS);
        StateSnapshot source = snapshot(original);
        TaskNode replacement = node("replacement", TaskNodeStatus.PENDING);
        TaskGraph graph = new TaskGraph(List.of(replacement));
        StateSnapshot recovery = RecoveryExecutionGuard.register(
                source.revisePlan(graph, source.goal(), "recovery"), source, graph);

        assertThat(RecoveryExecutionGuard.requiresVerification(recovery, replacement)).isTrue();
    }

    @Test
    void partialReadCannotAuthorizeWriteButContiguousPagesThroughEofCan() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);
        String first = page(1, 2, "partial=true reason=line_limit next_line_offset=3");
        String last = page(3, 2, "partial=true");

        assertThat(check(recovery, node, pages(first)).allowed()).isFalse();
        assertThat(check(recovery, node, pages(first, last)).allowed()).isTrue();
        assertThat(check(recovery, node, pages(first, page(4, 1, "partial=true"))).allowed()).isFalse();
        assertThat(check(recovery, node, pages(first, page(2, 2, "partial=true"))).allowed()).isFalse();
    }

    @Test
    void responseCapAndUnfinishedLongLineAreNotWholeFileProof() {
        TaskNode node = node("repair", TaskNodeStatus.PENDING);
        StateSnapshot recovery = register(snapshot(node), node);

        assertThat(check(recovery, node, pages(page(1, 2,
                "partial=true reason=response_char_limit next_line_offset=3"))).allowed()).isFalse();
        String truncatedLine = "[read_file path=" + PATH
                + " line_offset=1 char_offset=0 char_limit=3 lines_returned=1 partial=true truncated_lines=1:0:3]\n"
                + "1|abc [read_file 行内截断：char_offset=0，已返回=3，total_chars=unknown，next_char_offset=3]\n";
        assertThat(check(recovery, node, pages(truncatedLine)).allowed()).isFalse();
    }

    private static RecoveryExecutionGuard.Check check(StateSnapshot snapshot, TaskNode node,
                                                       ExecutionEvidence evidence) {
        return RecoveryExecutionGuard.check(snapshot, node, write(node, PATH),
                RecoveryExecutionGuard.Verification.of(snapshot, node.id(), evidence));
    }

    private static String page(int offset, int lines, String flags) {
        StringBuilder result = new StringBuilder("[read_file path=" + PATH + " line_offset=" + offset
                + " char_offset=0 char_limit=4000 lines_returned=" + lines + " " + flags + "]\n");
        for (int line = offset; line < offset + lines; line++) result.append(line).append("|line\n");
        return result.toString();
    }

    private static ExecutionEvidence pages(String... receipts) {
        List<ChatMessage> messages = new java.util.ArrayList<>();
        for (int i = 0; i < receipts.length; i++) {
            String id = "page" + i;
            messages.add(AiMessage.from(ToolExecutionRequest.builder().id(id).name("read_file")
                    .arguments("{\"path\":\"" + PATH + "\"}").build()));
            messages.add(ToolExecutionResultMessage.from(id, "read_file", receipts[i]));
        }
        return ExecutionEvidence.fromEnvelope(ExecutionEvidence.build("", messages));
    }

    private static ExecutionEvidence evidence(String tool, String arguments, boolean success) {
        String path = PATH;
        try { path = new com.fasterxml.jackson.databind.ObjectMapper().readTree(arguments).path("path").asText(PATH); }
        catch (Exception ignored) { }
        return evidence(tool, arguments, success ? ToolResult.success("[read_file path=" + path
                + " line_offset=1 char_offset=0 char_limit=4000 lines_returned=1 partial=false]\n1|read ok\n").legacyText()
                : com.miniagent.agent.tool.ToolResult.failure(
                        com.miniagent.agent.tool.ToolErrorCode.NOT_FOUND, "missing", false).legacyText());
    }

    private static ExecutionEvidence evidence(String tool, String arguments, String receipt) {
        List<ChatMessage> messages = List.of(
                AiMessage.from(ToolExecutionRequest.builder().id("read1").name(tool).arguments(arguments).build()),
                ToolExecutionResultMessage.from("read1", tool, receipt));
        return ExecutionEvidence.fromEnvelope(ExecutionEvidence.build("", messages));
    }

    private static StateSnapshot register(StateSnapshot source, TaskNode replacement) {
        // The source write succeeded but business acceptance failed. The
        // recovery must verify the world before it can mutate it again.
        TaskGraph attempted = new TaskGraph(source.graph().nodes().stream()
                .map(node -> node.withOutput("legacy write receipt")
                        .withToolStatus(com.miniagent.agent.tool.ToolStatus.SUCCESS)).toList());
        source = source.withGraph(attempted);
        TaskGraph graph = new TaskGraph(List.of(replacement));
        StateSnapshot revised = source.revisePlan(graph, source.goal(), "failure_recovery");
        return RecoveryExecutionGuard.register(revised, source, graph);
    }

    private static StateSnapshot snapshot(TaskNode node) {
        return new StateSnapshot(1, "session", "execution", new Goal("goal", "repair page", "", "code",
                Map.of(), List.of(), List.of()), new TaskGraph(List.of(node)), Map.of(), Map.of(), List.of(), 0);
    }

    private static TaskNode node(String id, TaskNodeStatus status) {
        return new TaskNode(id, "write page", "file_write", List.of(), List.of(), List.of("page"),
                status, 100, DoneWhen.file(PATH), "", "", 0, "");
    }

    private static ActionSpec write(TaskNode node, String path) {
        return action(node, "write_file", Map.of("path", path, "content", "<html></html>"));
    }

    private static ActionSpec action(TaskNode node, String tool, Map<String, Object> arguments) {
        return new ActionSpec("action", node.id(), tool, node.capability(), arguments,
                node.doneWhen(), "", "idempotency-key", 60, ActionRetryPolicy.none(), "session:" + node.id());
    }
}
