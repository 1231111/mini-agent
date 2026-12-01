package com.miniagent.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Real pathname compatibility publication checks, not a native writer or fencing acceptance. */
class PreparedTextParentBoundaryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path root;
    private ToolRegistry registry;
    private EffectExecutionContext context;

    @BeforeEach void setUp() throws Exception {
        root = root.toRealPath();
        WorkspaceContext.setRootOverride(root);
        WorkspaceContext.setSessionOverride("text-parent-boundary");
        registry = new ToolRegistry();
        BuiltinTools tools = new BuiltinTools();
        ReflectionTestUtils.setField(tools, "registry", registry);
        ReflectionTestUtils.invokeMethod(tools, "registerFileTools");
        ReflectionTestUtils.invokeMethod(tools, "registerSearchAndEditTools");
        var workspace = EffectContract.AuthorizedWorkspace.pin("text-parent-fixture", root);
        var observer = new LocalFileEffectObserver(owner -> workspace, 8L * 1024 * 1024);
        context = new EffectExecutionContext(false, workspace, observer, "a".repeat(64), (contract, before) -> { });
    }

    @AfterEach void clear() { WorkspaceContext.clearAll(); }

    @Test void missingParentRejectsWriteBeforeCreatingAnyDirectory() throws Exception {
        var handle = prepare("write_file", Map.of("path", "missing/nested/new.txt", "content", "payload"));
        assertThat(handle.rejected()).isTrue();
        registry.discardPrepared(handle);
        assertThat(root.resolve("missing")).doesNotExist();
        try (var files = Files.list(root)) { assertThat(files.toList()).isEmpty(); }
    }

    @Test void replacedParentRejectsNewFilePublication() throws Exception {
        Path parent = Files.createDirectory(root.resolve("parent"));
        var handle = prepare("write_file", Map.of("path", "parent/new.txt", "content", "payload"));
        assertThat(handle.rejected()).isFalse();
        registry.commitPrepared(handle);
        Files.move(parent, root.resolve("original-parent"));
        Files.createDirectory(parent);
        assertThat(registry.executePrepared(handle).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(parent.resolve("new.txt")).doesNotExist();
        assertThat(root.resolve("original-parent/new.txt")).doesNotExist();
    }

    @Test void missingParentRejectsEditBeforeCreatingAnyDirectory() throws Exception {
        var handle = prepare("edit_file", Map.of("path", "workspace/missing/nested/file.txt",
                "oldString", "original", "newString", "replacement"));
        assertThat(handle.rejected()).isTrue();
        registry.discardPrepared(handle);
        assertThat(root.resolve("missing")).doesNotExist();
    }

    @Test void editRejectsReplacedParentEvenWhenReplacementContainsIdenticalSourceBytes() throws Exception {
        Path parent = Files.createDirectory(root.resolve("parent"));
        Files.writeString(parent.resolve("page.txt"), "original");
        var handle = prepare("edit_file", Map.of("path", "workspace/parent/page.txt",
                "oldString", "original", "newString", "replacement"));
        assertThat(handle.rejected()).isFalse();
        registry.commitPrepared(handle);
        Files.move(parent, root.resolve("original-parent"));
        Files.createDirectory(parent);
        Files.writeString(parent.resolve("page.txt"), "original");
        assertThat(registry.executePrepared(handle).result().status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(Files.readString(parent.resolve("page.txt"))).isEqualTo("original");
        assertThat(Files.readString(root.resolve("original-parent/page.txt"))).isEqualTo("original");
        try (var files = Files.list(parent)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactly("page.txt");
        }
    }

    private ToolRegistry.PreparedHandle prepare(String name, Map<String, String> arguments) throws Exception {
        return registry.prepareEffect(name, JSON.writeValueAsString(arguments), context);
    }
}
