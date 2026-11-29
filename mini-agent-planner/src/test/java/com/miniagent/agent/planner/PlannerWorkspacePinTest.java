package com.miniagent.agent.planner;

import com.miniagent.agent.tool.WorkspaceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class PlannerWorkspacePinTest {
    @TempDir Path workspace;
    @AfterEach void clear() { WorkspaceContext.clearAll(); }
    @Test void crashRecoveryKeepsOriginalCanonicalWorkspaceThroughoutExecution() throws Exception {
        Path first = Files.createDirectories(workspace.resolve("first")).toRealPath();
        Path second = Files.createDirectories(workspace.resolve("second")).toRealPath();
        WorkspaceContext.setRootOverride(first);
        var store = new PlannerStateStore();
        var original = store.init("s", "e", new Goal("g", "read", "", Map.of(), List.of(), List.of()), new TaskGraph(List.of()));
        assertThat(original.environment()).containsEntry(PlannerStateStore.ENV_WORKSPACE_ROOT, first.toString());
        WorkspaceContext.setRootOverride(second);
        var committed = store.commit("s", original.version(), original.withExecution(Map.of("checkpoint", "saved")));
        assertThat(committed.environment()).containsEntry(PlannerStateStore.ENV_WORKSPACE_ROOT, first.toString());
        WorkspaceContext.clearAll();
        assertThat(store.get("s").orElseThrow().environment()).containsEntry(PlannerStateStore.ENV_WORKSPACE_ROOT, first.toString());
    }
}
