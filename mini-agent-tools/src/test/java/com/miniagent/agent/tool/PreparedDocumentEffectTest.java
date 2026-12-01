package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.agent.tool.impl.WriteDocumentParams;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real pathname compatibility publication; does not certify a native production writer. */
class PreparedDocumentEffectTest {
    @TempDir Path workspace;
    private ToolRegistry registry;
    private EffectExecutionContext context;
    private final AtomicInteger commits = new AtomicInteger();

    @BeforeEach void setup() throws Exception {
        OwnerContext.setCurrentUser(7L); OwnerContext.setCurrentTenant("3");
        WorkspaceContext.setRootOverride(workspace); WorkspaceContext.setSessionOverride("document-test");
        var pin = EffectContract.AuthorizedWorkspace.pin(LocalFileEffectObserver.currentOwnerIdentity(), workspace);
        context = new EffectExecutionContext(false, pin, new LocalFileEffectObserver(owner -> pin, 8 * 1024 * 1024),
                "a".repeat(64), (contract, before) -> commits.incrementAndGet());
        registry = new ToolRegistry();
    }

    @AfterEach void cleanup() {
        WorkspaceContext.clearAll(); OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant();
    }

    @Test void everyProductionDocumentRouteRequiresPreparedAdmission() throws Exception {
        for (Object tool : new Object[]{new WriteDocumentTool(), new WriteDocxTool(), new WriteXlsxTool(), new EditDocumentTool()}) {
            ReflectionTestUtils.setField(tool, "toolRegistry", registry);
            ReflectionTestUtils.invokeMethod(tool, "register");
            assertThat(java.util.Arrays.stream(tool.getClass().getDeclaredMethods()).map(java.lang.reflect.Method::getName))
                    .doesNotContain("handle");
        }
        for (String name : new String[]{"write_document", "write_docx", "write_xlsx", "edit_document"}) {
            assertThat(registry.hasPreparedEffect(name)).isTrue();
            assertThat(registry.executeResult(name, "{}").errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        }
        try (var files = Files.list(workspace)) {
            assertThat(files.toList()).isEmpty();
        }
    }

    @Test void preparationNeverPublishesAndDispatchWritesTheFrozenBytesOnlyOnce() throws Exception {
        byte[] rendered = "frozen output".getBytes(StandardCharsets.UTF_8);
        var calls = new AtomicInteger();
        register("report.txt", false, original -> { calls.incrementAndGet(); return rendered; });
        var handle = prepare();
        assertThat(handle.rejected()).isFalse();
        assertThat(Files.exists(workspace.resolve("report.txt"))).isFalse();
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        rendered[0] = 'X';
        registry.commitPrepared(handle);
        var execution = registry.executePrepared(handle);
        assertThat(execution.result().isSuccess()).isTrue();
        assertThat(Files.readString(workspace.resolve("report.txt"))).isEqualTo("frozen output");
        assertThat(calls).hasValue(1); assertThat(commits).hasValue(1);
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
    }

    @Test void missingParentAndRendererFailureLeaveTargetsAndDirectoriesUnchanged() throws Exception {
        register("missing/report.txt", false, original -> "output".getBytes(StandardCharsets.UTF_8));
        var missing = prepare();
        assertThat(missing.rejected()).isTrue(); registry.discardPrepared(missing);
        assertThat(Files.exists(workspace.resolve("missing"))).isFalse();
        registry.unregister("fixture");
        Files.writeString(workspace.resolve("report.txt"), "original");
        register("report.txt", true, original -> { throw new java.io.IOException("render failed"); });
        var failed = prepare();
        assertThat(failed.rejected()).isTrue(); registry.discardPrepared(failed);
        assertThat(Files.readString(workspace.resolve("report.txt"))).isEqualTo("original");
        assertThat(commits).hasValue(0);
    }

    @Test void externalEditAfterPreparationCannotBeOverwritten() throws Exception {
        Files.writeString(workspace.resolve("report.txt"), "original");
        register("report.txt", true, original -> "replacement".getBytes(StandardCharsets.UTF_8));
        var handle = prepare(); registry.commitPrepared(handle);
        Files.writeString(workspace.resolve("report.txt"), "external");
        assertThat(registry.executePrepared(handle).result().errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.readString(workspace.resolve("report.txt"))).isEqualTo("external");
    }

    @Test void changedParentAndChangedSessionNeverPublishThePreparedDocument() throws Exception {
        Path parent = Files.createDirectory(workspace.resolve("parent"));
        register("parent/report.txt", false, original -> "replacement".getBytes(StandardCharsets.UTF_8));
        var handle = prepare(); registry.commitPrepared(handle);
        Files.move(parent, workspace.resolve("original-parent")); Files.createDirectory(parent);
        assertThat(registry.executePrepared(handle).result().errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.exists(parent.resolve("report.txt"))).isFalse();
        var second = prepare(); registry.commitPrepared(second);
        WorkspaceContext.setSessionOverride("other-session");
        assertThat(registry.executePrepared(second).result().errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.exists(parent.resolve("report.txt"))).isFalse();
    }

    @Test void strictAndExpiredPreparationNeverRenderOrCommit() throws Exception {
        AtomicInteger renders = new AtomicInteger();
        register("report.txt", false, original -> { renders.incrementAndGet(); return new byte[]{1}; });
        var strict = new EffectExecutionContext(true, context.workspace(), context.observer(), context.scopeDigest(),
                context.preObservationCommitter());
        var strictHandle = registry.prepareEffect("fixture", "{\"path\":\"x\",\"content\":\"x\"}", strict);
        assertThat(strictHandle.rejected()).isTrue(); registry.discardPrepared(strictHandle);
        try (var deadline = ToolExecutionDeadline.bind(ToolExecutionDeadline.after(1, TimeUnit.NANOSECONDS))) {
            var expired = prepare(); assertThat(expired.rejected()).isTrue();
            assertThat(expired.rejectedBeforeDispatch().errorCode()).isEqualTo(ToolErrorCode.TIMEOUT);
            registry.discardPrepared(expired);
        }
        assertThat(renders).hasValue(0); assertThat(commits).hasValue(0);
        assertThat(Files.exists(workspace.resolve("report.txt"))).isFalse();
    }

    @Test void noOpAndPreparationTimeExternalEditAreRejectedBeforeAdmission() throws Exception {
        Files.writeString(workspace.resolve("report.txt"), "original");
        register("report.txt", true, original -> original);
        var same = prepare(); assertThat(same.rejected()).isTrue(); registry.discardPrepared(same);
        registry.unregister("fixture");
        register("report.txt", true, original -> {
            Files.writeString(workspace.resolve("report.txt"), "external");
            return "replacement".getBytes(StandardCharsets.UTF_8);
        });
        var changed = prepare(); assertThat(changed.rejected()).isTrue(); registry.discardPrepared(changed);
        assertThat(Files.readString(workspace.resolve("report.txt"))).isEqualTo("external");
        assertThat(commits).hasValue(0);
    }

    private void register(String path, boolean mustExist, PreparedDocumentEffectSupport.Renderer renderer) {
        registry.registerPreparedEffect("fixture", "fixture", WriteDocumentParams.class,
                (params, ctx) -> PreparedDocumentEffectSupport.prepare(ctx, path, mustExist, renderer));
    }
    private ToolRegistry.PreparedHandle prepare() throws Exception {
        return registry.prepareEffect("fixture", "{\"path\":\"fixture\",\"content\":\"fixture\"}", context);
    }
}
