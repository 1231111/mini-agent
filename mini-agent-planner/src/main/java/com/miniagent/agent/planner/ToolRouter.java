package com.miniagent.agent.planner;

import com.miniagent.agent.tool.CapabilityRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Executor 调工具前按 capability 展开工具面。不锁定单工具。
 */
@Component
public class ToolRouter {

    private final CapabilityRegistry capabilityRegistry;

    public ToolRouter(CapabilityRegistry capabilityRegistry) {
        this.capabilityRegistry = capabilityRegistry;
    }

    /**
     * 按节点 capability 展开同族工具；遗留 toolHint 若已注册则排在前面，不锁死单工具。
     */
    public List<String> allowedFor(ActionProposal proposal, TaskGraph graph, boolean hardGate) {
        Set<String> set = new LinkedHashSet<>();
        boolean computeOnly = !proposal.actions().isEmpty();
        for (ActionSpec a : proposal.actions()) {
            TaskNode node = graph == null ? null : graph.byId(a.taskId());
            String cap = node != null ? node.capability()
                    : (a.capability() == null || a.capability().isBlank()
                    ? a.tool() : a.capability());
            String hint = node != null ? node.toolHint() : "";
            List<String> blocked = node == null ? List.of() : node.blockedTools();
            boolean compute = "compute".equalsIgnoreCase(cap == null ? "" : cap.trim());
            computeOnly &= compute;
            List<String> family = capabilityRegistry.toolsFor(cap);
            if (!blocked.contains(hint) && capabilityRegistry.containsTool(hint)
                    && (!compute || family.contains(hint))) {
                set.add(hint);
            }
            set.addAll(family);
            if (node != null) {
                for (String required : node.requiredTools()) {
                    if (capabilityRegistry.containsTool(required)
                            && (family.contains(required)
                                || (!compute && capabilityRegistry.isRegisteredReadOnlyTool(required)))) {
                        set.add(required);
                    }
                }
            }
            // A bounded observation can be negotiated without changing the node's
            // write/command scope. Compute remains an explicit-input-only surface.
            if (!compute && capabilityRegistry.containsTool("capability_discover")) {
                set.add("capability_discover");
            }
            set.removeAll(blocked);
        }
        set.add(CapabilityRegistry.FALLBACK_TOOL);
        if (!hardGate && !computeOnly) {
            set.add("memory");
        }
        return new ArrayList<>(set);
    }

    public List<String> requiredFor(ActionProposal proposal, TaskGraph graph) {
        Set<String> required = new LinkedHashSet<>();
        for (ActionSpec action : proposal.actions()) {
            TaskNode node = graph == null ? null : graph.byId(action.taskId());
            if (node != null) required.addAll(node.requiredTools());
        }
        return List.copyOf(required);
    }

    public Set<String> discoverableFor(ActionProposal proposal, TaskGraph graph) {
        return discoverableFor(proposal, graph, null);
    }

    public Set<String> discoverableFor(ActionProposal proposal, TaskGraph graph, Set<String> ceiling) {
        Set<String> candidates = new LinkedHashSet<>(capabilityRegistry.registeredReadOnlyTools());
        if (ceiling != null) candidates.retainAll(ceiling);
        for (ActionSpec action : proposal.actions()) {
            TaskNode node = graph == null ? null : graph.byId(action.taskId());
            String cap = node == null ? action.capability() : node.capability();
            if ("compute".equalsIgnoreCase(cap)) return Set.of();
            if (node != null) candidates.removeAll(node.blockedTools());
        }
        candidates.remove("capability_discover");
        return Set.copyOf(candidates);
    }

    public boolean isRegisteredReadOnlyTool(String tool) {
        return capabilityRegistry.isRegisteredReadOnlyTool(tool);
    }

    public Set<String> supplementalRequirementsFor(ActionProposal proposal, TaskGraph graph) {
        Set<String> supplemental = new LinkedHashSet<>();
        for (ActionSpec action : proposal.actions()) {
            TaskNode node = graph == null ? null : graph.byId(action.taskId());
            if (node != null) node.requiredTools().stream()
                    .filter(tool -> !capabilityRegistry.belongsToCapability(node.capability(), tool))
                    .forEach(supplemental::add);
        }
        return Set.copyOf(supplemental);
    }

    public String requirementsFailureForNode(TaskNode node) {
        List<String> family = capabilityRegistry.toolsFor(node.capability());
        List<String> missing = node.requiredTools().stream().filter(tool ->
                node.blockedTools().contains(tool) || !capabilityRegistry.containsTool(tool)
                        || (!family.contains(tool) && ("compute".equals(node.capability())
                            || !capabilityRegistry.isRegisteredReadOnlyTool(tool)))).toList();
        return missing.isEmpty() ? "" : "TOOL_REQUIREMENTS_UNSATISFIED: 节点 " + node.id()
                + " 的必需工具未注册、被屏蔽或超出能力范围：" + missing;
    }

    /** Called before dispatch, including direct bound actions, against the live registry. */
    public String requirementsFailure(ActionProposal proposal, TaskGraph graph, List<String> allowed) {
        for (ActionSpec action : proposal.actions()) {
            TaskNode node = graph == null ? null : graph.byId(action.taskId());
            if (node != null) {
                String failure = requirementsFailureForNode(node);
                if (!failure.isBlank()) return failure;
            }
        }
        List<String> missing = requiredFor(proposal, graph).stream()
                .filter(tool -> !capabilityRegistry.containsTool(tool) || !allowed.contains(tool)).toList();
        return missing.isEmpty() ? "" : "TOOL_REQUIREMENTS_UNSATISFIED: 节点必需工具未注册、被屏蔽或超出当前能力范围："
                + missing + "；实际工具=" + allowed + "。应调整工具能力或重规划后再执行，不能以其它操作冒充。";
    }
}
