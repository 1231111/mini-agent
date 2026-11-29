package com.miniagent.agent.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DesktopObservationContractTest {
    @TempDir Path workspace;
    private final FakeBackend backend = new FakeBackend();
    private final DesktopInteractionService service = new DesktopInteractionService(backend, Clock.systemUTC(), true);

    @AfterEach void cleanup() { service.close(); WorkspaceContext.clearAll(); }

    @Test void changedContentWithTheSameWindowBoundsNeverReceivesNativeInput() throws Exception {
        try (var ignored = OwnerContext.bind(new OwnerContext(1L, "tenant"))) {
            prepareWorkspace();
            String id = observationId(service.observe());
            backend.image.setRGB(1, 1, 0xff123456);
            ToolResult result = service.act(id, click());
            assertThat(result.errorCode()).isEqualTo(ToolErrorCode.CONFLICT);
            assertThat(backend.inputs).isZero();
            assertThat(service.act(id, click()).errorCode()).isEqualTo(ToolErrorCode.CONFLICT);
        }
    }

    @Test void unchangedObservationCanBeConsumedOnceAndProducesFreshEvidence() throws Exception {
        try (var ignored = OwnerContext.bind(new OwnerContext(1L, "tenant"))) {
            prepareWorkspace();
            String id = observationId(service.observe());
            ToolResult result = service.act(id, click());
            assertThat(result.isSuccess()).isTrue();
            assertThat(result.legacyText()).contains("\"inputAccepted\":true", "\"verificationRequired\":true");
            assertThat(backend.inputs).isEqualTo(1);
            assertThat(service.act(id, click()).errorCode()).isEqualTo(ToolErrorCode.CONFLICT);
            assertThat(backend.inputs).isEqualTo(1);
        }
    }

    @Test void anotherOwnerCannotConsumeTheObservation() throws Exception {
        String id;
        try (var ignored = OwnerContext.bind(new OwnerContext(1L, "tenant"))) {
            prepareWorkspace(); id = observationId(service.observe());
        }
        try (var ignored = OwnerContext.bind(new OwnerContext(2L, "tenant"))) {
            assertThat(service.act(id, click()).errorCode()).isEqualTo(ToolErrorCode.CONFLICT);
            assertThat(backend.inputs).isZero();
        }
    }

    private void prepareWorkspace() {
        WorkspaceContext.setRootOverride(workspace);
        WorkspaceContext.setSessionOverride("desktop-test");
    }
    private static String observationId(ToolResult result) throws Exception {
        assertThat(result.isSuccess()).isTrue();
        return new ObjectMapper().readTree(result.legacyText()).path("observationId").asText();
    }
    private static DesktopBackend.Action click() { return new DesktopBackend.Action("click", 2, 2, null, null, null, null); }

    private static final class FakeBackend implements DesktopBackend {
        final Window window = new Window("w1", 100, "title", 0, 0, 10, 10);
        final BufferedImage image = new BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB);
        int inputs;
        public boolean available() { return true; }
        public String unavailableReason() { return ""; }
        public List<Window> windows() { return List.of(window); }
        public Window foreground() { return window; }
        public Capture capture(Window target) { return new Capture(window, image); }
        public void activate(Window target) {}
        public void execute(Window target, Action action) { inputs++; }
        public void releaseInputs() {}
    }
}
