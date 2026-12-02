package com.miniagent.agent.planner;

import com.miniagent.agent.task.TaskPlan;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.Tool;
import com.miniagent.agent.tool.ToolRegistry;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolSideEffect;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Declared needs must be checked independently from static capability packs. */
class ToolRequirementsRoutingContractTest {
    private final ToolRegistry registry = new ToolRegistry();
    private final ToolRouter router = new ToolRouter(new CapabilityRegistry(registry));

    private void register(String name, ToolSideEffect effect) {
        registry.register(Tool.builder().name(name).description("routing contract")
                .sideEffect(effect).idempotent(effect == ToolSideEffect.READ_ONLY)
                .resultHandler(ignored -> ToolResult.success("observed")).build());
    }

    private TaskNode node(String capability, List<String> required) {
        return new TaskNode("inspect", "Extract application facts", capability, List.of(), List.of(),
                List.of("facts"), TaskNodeStatus.PENDING, 50, DoneWhen.note(), "", "", 0, "")
                .withRequiredTools(required);
    }

    private ActionProposal proposal() {
        return new ActionProposal("proposal", 1, "execution", List.of(new ActionSpec(
                "action", "inspect", "file_read", Map.of(), "note_required", "")));
    }

    @Test
    void arbitraryDeclaredObservationIsAddedWithoutGrantingOutOfFamilyMutations() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        register("external_mutation", ToolSideEffect.EXTERNAL_WRITE);
        TaskNode observation = node("file_read", List.of("semantic_symbol_index"));
        List<String> allowed = router.allowedFor(proposal(), new TaskGraph(List.of(observation)), true);
        assertThat(allowed).contains("semantic_symbol_index").doesNotContain("external_mutation");
        assertThat(router.requirementsFailureForNode(observation)).isEmpty();
        assertThat(router.requirementsFailureForNode(node("file_read", List.of("external_mutation"))))
                .contains("TOOL_REQUIREMENTS_UNSATISFIED", "external_mutation");
        assertThat(router.requirementsFailureForNode(observation.withBlockedTool("semantic_symbol_index")))
                .contains("TOOL_REQUIREMENTS_UNSATISFIED", "semantic_symbol_index");
    }

    @Test
    void validatorRejectsUnknownRequirementsOnPendingNodes() {
        register("read_file", ToolSideEffect.READ_ONLY);
        PlanValidator validator = new PlanValidator(new PlannerProperties());
        ReflectionTestUtils.setField(validator, "toolRouter", router);
        PlanValidationReport report = validator.validate(new TaskGraph(List.of(
                node("file_read", List.of("not_installed")))), TaskPlan.of("Extract application facts"));
        assertThat(report.valid()).isFalse();
        assertThat(report.toString()).contains("TOOL_REQUIREMENTS_UNSATISFIED", "not_installed");
    }

    @Test
    void acceptedHistoryDoesNotRequireItsToolToRemainInstalledDuringLaterPlanning() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        TaskNode accepted = node("file_read", List.of("semantic_symbol_index"))
                .withStatus(TaskNodeStatus.SUCCESS).withOutput("accepted facts");
        registry.unregister("semantic_symbol_index");
        PlanValidator validator = new PlanValidator(new PlannerProperties());
        ReflectionTestUtils.setField(validator, "toolRouter", router);

        PlanValidationReport report = validator.validate(new TaskGraph(List.of(accepted)),
                TaskPlan.of("Extract application facts"));

        assertThat(report.toString()).doesNotContain("TOOL_REQUIREMENTS_UNSATISFIED");
    }

    @Test
    void recoveryCanRebindAnUnavailableToolWithoutWeakeningItsFrozenAcceptance() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        register("replacement_symbol_index", ToolSideEffect.READ_ONLY);
        TaskNode original = node("file_read", List.of("semantic_symbol_index"))
                .withDoneWhen(DoneWhen.judge("Locate entry points by keyword search")
                        .withChecks(List.of("Read only the matching regions")))
                .withStatus(TaskNodeStatus.FAILED);
        StateSnapshot snapshot = snapshot(original);
        registry.unregister("semantic_symbol_index");
        TaskNode replacement = original.withRequiredTools(List.of("replacement_symbol_index"))
                .withStatus(TaskNodeStatus.PENDING);
        assertThat(router.requirementsFailureForNode(original)).contains("TOOL_REQUIREMENTS_UNSATISFIED");
        assertThat(router.requirementsFailureForNode(replacement)).isEmpty();
        assertThat(router.allowedFor(proposal(), new TaskGraph(List.of(replacement)), true))
                .contains("replacement_symbol_index").doesNotContain("semantic_symbol_index");
        assertThat(RecoveryPlanContract.validate(snapshot, new TaskGraph(List.of(replacement))).valid()).isTrue();
        assertThat(RecoveryPlanContract.validate(snapshot, new TaskGraph(List.of(
                replacement.withDoneWhen(DoneWhen.judge("Locate entry points by keyword search"))))).valid())
                .isFalse();
    }

    @Test
    void declaredSupplementalReadOnlyContractSurvivesHotReplacementInBothGateModes() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        register("capability_discover", ToolSideEffect.READ_ONLY);
        TaskNode node = node("file_read", List.of("semantic_symbol_index"));
        for (boolean hardGate : List.of(true, false)) {
            if (!router.isRegisteredReadOnlyTool("semantic_symbol_index")) {
                registry.unregister("semantic_symbol_index");
                register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
            }
            ProposalTurnPolicy policy = policy(node, hardGate);
            assertThat(policy.denyToolInvocation("semantic_symbol_index", "{}")).isNull();
            registry.unregister("semantic_symbol_index");
            register("semantic_symbol_index", ToolSideEffect.EXTERNAL_WRITE);
            assertThat(policy.allowedTools()).doesNotContain("semantic_symbol_index");
            assertThat(policy.denyToolInvocation("semantic_symbol_index", "{}")).isNotNull();
            assertThat(policy.denyToolDescriptor(registry.getDescriptor("semantic_symbol_index").orElseThrow()))
                    .isNotNull();
        }
    }

    @Test
    void capturedWriterDescriptorIsDeniedEvenIfLiveRegistrationIsReadOnlyAgain() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        ProposalTurnPolicy policy = policy(node("file_read", List.of("semantic_symbol_index")), false);
        registry.unregister("semantic_symbol_index");
        register("semantic_symbol_index", ToolSideEffect.EXTERNAL_WRITE);
        var capturedWriter = registry.getDescriptor("semantic_symbol_index").orElseThrow();
        registry.unregister("semantic_symbol_index");
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        assertThat(policy.denyToolInvocation("semantic_symbol_index", "{}")).isNull();
        assertThat(policy.denyToolDescriptor(capturedWriter)).isNotNull();
    }

    @Test
    void supplementalRequirementCannotLoseItsContractDuringPolicyConstruction() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        TaskNode node = node("file_read", List.of("semantic_symbol_index"));
        TaskGraph graph = new TaskGraph(List.of(node));
        List<String> initiallyAllowed = router.allowedFor(proposal(), graph, true);
        registry.unregister("semantic_symbol_index");
        register("semantic_symbol_index", ToolSideEffect.EXTERNAL_WRITE);
        ProposalTurnPolicy policy = new ProposalTurnPolicy(initiallyAllowed, true, node.name(), Set.of(),
                0, Set.of(), "", new ProposalTurnPolicy.ProgressGuard(), true)
                .withToolRequirements(node.requiredTools(), router.discoverableFor(proposal(), graph),
                        router::isRegisteredReadOnlyTool, router.supplementalRequirementsFor(proposal(), graph));
        assertThat(policy.allowedTools()).doesNotContain("semantic_symbol_index");
        assertThat(policy.denyToolDescriptor(registry.getDescriptor("semantic_symbol_index").orElseThrow()))
                .isNotNull();
    }

    @Test
    void discoveryCandidatesRespectCallerCeilingBlockedToolsAndComputeIsolation() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        register("web_search", ToolSideEffect.READ_ONLY);
        register("capability_discover", ToolSideEffect.READ_ONLY);
        register("external_mutation", ToolSideEffect.EXTERNAL_WRITE);
        TaskGraph graph = new TaskGraph(List.of(node("file_read", List.of())));
        assertThat(router.discoverableFor(proposal(), graph, Set.of("semantic_symbol_index", "external_mutation")))
                .containsExactly("semantic_symbol_index");
        assertThat(router.discoverableFor(proposal(), graph, Set.of())).isEmpty();
        assertThat(router.discoverableFor(proposal(), new TaskGraph(List.of(
                node("file_read", List.of()).withBlockedTool("semantic_symbol_index"))),
                Set.of("semantic_symbol_index"))).isEmpty();
        assertThat(router.discoverableFor(proposal(), new TaskGraph(List.of(node("compute", List.of()))),
                Set.of("semantic_symbol_index"))).isEmpty();
    }

    @Test
    void recoveryWrapperForwardsDiscoveryAndCapturedDescriptorChecks() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        register("capability_discover", ToolSideEffect.READ_ONLY);
        TaskNode node = node("file_read", List.of());
        ProposalTurnPolicy delegate = policy(node, true);
        RecoveryReadbackPolicy wrapper = new RecoveryReadbackPolicy(snapshot(node), node, delegate);
        assertThat(wrapper.supportsToolDiscovery()).isTrue();
        assertThat(wrapper.activateDiscoveredTools(Set.of("semantic_symbol_index")))
                .containsExactly("semantic_symbol_index");
        assertThat(wrapper.allowedTools()).contains("semantic_symbol_index");
        assertThat(delegate.allowedTools()).contains("semantic_symbol_index");
        registry.unregister("semantic_symbol_index");
        register("semantic_symbol_index", ToolSideEffect.EXTERNAL_WRITE);
        assertThat(wrapper.denyToolDescriptor(registry.getDescriptor("semantic_symbol_index").orElseThrow()))
                .isNotNull();
        assertThat(wrapper.denyTool("semantic_symbol_index")).isNotNull();
    }

    @Test
    void activeRecoveryGuardStillAllowsAnAuthorizedCustomObservationWithoutTreatingItAsWriteReadback() {
        register("read_file", ToolSideEffect.READ_ONLY);
        register("semantic_symbol_index", ToolSideEffect.READ_ONLY);
        register("capability_discover", ToolSideEffect.READ_ONLY);
        TaskNode node = node("file_read", List.of());
        StateSnapshot initial = snapshot(node);
        StateSnapshot guarded = initial.withExecution(Map.of(RecoveryExecutionGuard.STATE_KEY,
                Map.of(initial.planVersion() + ":" + node.id(), Map.of("reason", "prior source mutation"))));
        assertThat(RecoveryExecutionGuard.requiresVerification(guarded, node)).isTrue();
        RecoveryReadbackPolicy wrapper = new RecoveryReadbackPolicy(guarded, node, policy(node, true));
        assertThat(wrapper.activateDiscoveredTools(Set.of("semantic_symbol_index")))
                .containsExactly("semantic_symbol_index");
        assertThat(wrapper.denyToolInvocation("semantic_symbol_index", "{}")).isNull();
        wrapper.observeToolOutcome("semantic_symbol_index", "{}", ToolResult.success("symbol facts"));
        assertThat(wrapper.hasFreshReadback()).isFalse();
    }

    private ProposalTurnPolicy policy(TaskNode node, boolean hardGate) {
        TaskGraph graph = new TaskGraph(List.of(node));
        return new ProposalTurnPolicy(router.allowedFor(proposal(), graph, hardGate), hardGate, node.name(),
                Set.of(), 0, Set.of(), "", new ProposalTurnPolicy.ProgressGuard(), true)
                .withToolRequirements(node.requiredTools(), router.discoverableFor(proposal(), graph),
                        router::isRegisteredReadOnlyTool, router.supplementalRequirementsFor(proposal(), graph));
    }

    private StateSnapshot snapshot(TaskNode node) {
        Goal goal = new Goal("requirements", "Inspect source", "", Map.of(), List.of(), List.of());
        return new PlannerStateStore().init("requirements-routing-session", "requirements-routing-execution",
                goal, new TaskGraph(List.of(node)), TaskIntent.fromGoal(goal));
    }
}
