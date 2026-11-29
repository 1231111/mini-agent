package com.miniagent.agent.planner;

import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.PathGuard;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.WorkspaceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StepEvaluatorFileDeliverablePathTest {
    @TempDir Path directory;
    private Path workspace;
    private Path previousRoot;
    private String previousTask;

    @BeforeEach
    void useWorkspace() throws Exception {
        previousRoot = WorkspaceContext.getRootOverride();
        previousTask = WorkspaceContext.getTaskOverride();
        workspace = Files.createDirectory(directory.resolve("active")).toRealPath();
        WorkspaceContext.setRootOverride(workspace);
        WorkspaceContext.clearTaskOverride();
    }

    @AfterEach
    void restoreWorkspace() {
        WorkspaceContext.setRootOverride(previousRoot);
        WorkspaceContext.setTaskOverride(previousTask);
    }

    @Test
    void planValidatorRejectsSameFileNameInDifferentDirectory() {
        TaskGraph archived = graph("archive/report.txt");
        PlanValidator validator = new PlanValidator();
        assertThat(validator.validate(archived, null, null).valid()).isTrue();

        PlanValidationReport rejected = validator.validate(archived, null, goal("delivery/report.txt"));

        assertThat(rejected.valid()).isFalse();
        assertThat(rejected.errors()).anySatisfy(error -> {
            assertThat(error.type()).isEqualTo(PlanValidationReport.ValidationError.Type.UNDER_DECOMPOSED);
            assertThat(error.message()).contains("delivery/report.txt");
        });
    }

    @Test
    void finalGraphCannotDeliverRealArchivedFileAsRequestedDelivery() throws Exception {
        TaskGraph archived = completedGraph("archive/report.txt");
        StepEvaluator evaluator = evaluator();
        assertThat(evaluator.evaluateGraph(null, archived).ok()).isTrue();

        StepEvaluator.GraphEval rejected = evaluator.evaluateGraph(goal("delivery/report.txt"), archived);

        assertThat(rejected.ok()).isFalse();
        assertThat(rejected.reason()).contains("successCriteria", "delivery/report.txt");
    }

    @Test
    void completeNormalizedWorkspacePathMatchesBeforeFileExists() {
        TaskGraph delivery = graph("delivery/report.txt");
        assertThat(workspace.resolve("delivery/report.txt")).doesNotExist();
        for (String required : List.of("delivery/report.txt", "./delivery/report.txt",
                "delivery/../delivery/report.txt", "workspace/delivery/report.txt",
                "delivery\\report.txt", workspace.resolve("delivery/report.txt").toString())) {
            assertThat(StepEvaluator.hasFileDeliverable(delivery, required)).as(required).isTrue();
        }
        assertThat(StepEvaluator.hasFileDeliverable(delivery, "archive/report.txt")).isFalse();
        assertThat(StepEvaluator.hasFileDeliverable(delivery, "report.txt")).isFalse();
    }

    @Test
    void finalGraphSupportsAbsoluteWorkspaceDeclarationForRelativeGoal() throws Exception {
        TaskGraph relative = completedGraph("delivery/report.txt");
        String absolute = workspace.resolve("delivery/report.txt").toString();
        TaskGraph absoluteGraph = new TaskGraph(List.of(relative.nodes().getFirst()
                .withDoneWhen(DoneWhen.file(absolute))));
        assertThat(evaluator().evaluateGraph(goal("delivery/report.txt"), relative).ok()).isTrue();
        assertThat(evaluator().evaluateGraph(goal("delivery/report.txt"), absoluteGraph).ok()).isTrue();
    }

    @Test
    void leafNameUsesCurrentTaskDirectoryWithoutChangingExplicitRootRelativePath() {
        WorkspaceContext.setTaskOverride("task-7");
        TaskGraph taskFile = graph("report.txt");
        assertThat(StepEvaluator.hasFileDeliverable(taskFile, "task-7/report.txt")).isTrue();
        assertThat(StepEvaluator.hasFileDeliverable(taskFile,
                workspace.resolve("task-7/report.txt").toString())).isTrue();
        assertThat(StepEvaluator.hasFileDeliverable(taskFile, "workspace/report.txt")).isFalse();
        assertThat(StepEvaluator.hasFileDeliverable(graph("workspace/report.txt"), "report.txt")).isFalse();
    }

    @Test
    void traversalAndDriveRelativePathsCannotCertifyEvenIdenticalDeclaration() {
        for (String escaped : List.of("../outside/report.txt", "workspace/../outside/report.txt",
                "../workspace/delivery/report.txt", "workspace//outside/workspace/delivery/report.txt",
                "workspace/C:report.txt", "C:report.txt")) {
            assertThat(StepEvaluator.hasFileDeliverable(graph(escaped), escaped)).as(escaped).isFalse();
            assertThat(new PlanValidator().validate(graph(escaped), null, goal(escaped)).valid())
                    .as(escaped).isFalse();
        }
    }

    @Test
    void externalWorkspaceAliasCannotBeRebasedIntoAnAcceptanceMatch() throws Exception {
        TaskGraph delivery = completedGraph("delivery/report.txt");
        String outside = directory.resolve("legacy/workspace/delivery/report.txt").toString();
        assertThat(BuiltinTools.resolveOutputPath(outside)).isEqualTo(workspace.resolve("delivery/report.txt"));

        assertThat(StepEvaluator.hasFileDeliverable(delivery, outside)).isFalse();
        assertThat(new PlanValidator().validate(delivery, null, goal(outside)).valid()).isFalse();
        assertThat(evaluator().evaluateGraph(goal(outside), delivery).ok()).isFalse();
    }

    @Test
    void broaderHostPermissionCannotMakeExternalFileAWorkspaceDeliverable() throws Exception {
        boolean previousLocal = PathGuard.isLocalFilesystemAccess();
        String previousData = System.getProperty("miniagent.data.dir");
        try {
            PathGuard.setLocalFilesystemAccess(true);
            System.setProperty("miniagent.data.dir", directory.toRealPath().toString());
            Path external = directory.resolve("outside/report.txt");
            Files.createDirectories(external.getParent());
            Files.writeString(external, "an unrelated report");
            assertThat(PathGuard.isAllowed(external)).isTrue();

            assertThat(StepEvaluator.hasFileDeliverable(graph(external.toString()), external.toString())).isFalse();
            assertThat(new PlanValidator().validate(graph(external.toString()), null, goal(external.toString())).valid())
                    .isFalse();
        } finally {
            PathGuard.setLocalFilesystemAccess(previousLocal);
            if (previousData == null) System.clearProperty("miniagent.data.dir");
            else System.setProperty("miniagent.data.dir", previousData);
        }
    }

    private TaskGraph completedGraph(String path) throws Exception {
        Path file = BuiltinTools.resolveOutputPath(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "Verified report content with actual task results.\n");
        TaskNode completed = graph(path).nodes().getFirst().withStatus(TaskNodeStatus.SUCCESS)
                .withToolStatus(ToolStatus.SUCCESS).withOutput("Report written to " + path, Map.of(path, path));
        return new TaskGraph(List.of(completed));
    }

    private static TaskGraph graph(String path) {
        return new TaskGraph(List.of(new TaskNode("report", "Deliver the requested report", "file_write",
                List.of(), List.of(), List.of(path), TaskNodeStatus.PENDING, 90,
                DoneWhen.file(path), "", "", 0, "")));
    }

    private static Goal goal(String path) {
        return new Goal("goal", "Deliver the requested report", "", "file", Map.of(), List.of(), List.of(path));
    }

    private static StepEvaluator evaluator() {
        return new StepEvaluator(new PlannerProperties(), new PlannerMetrics(), null);
    }
}
