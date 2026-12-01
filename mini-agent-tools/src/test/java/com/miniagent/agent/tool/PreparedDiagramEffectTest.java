package com.miniagent.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pathname compatibility tests; not native writer or isolated renderer acceptance. */
class PreparedDiagramEffectTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100%\" viewBox=\"0 0 640 480\">"
            + "<style>.node { fill: rgb(20,40,60); font-family: Arial; }</style>"
            + "<rect class=\"node\" x=\"1\" y=\"2\" width=\"30\" height=\"40\"/>"
            + "<text x=\"10\" y=\"20\" style=\"fill:#fff;font-size:16px\">图表</text></svg>";
    @TempDir Path workspace;
    private ToolRegistry registry;
    private EffectExecutionContext context;
    private final AtomicInteger commits = new AtomicInteger();

    @BeforeEach void setup() throws Exception {
        OwnerContext.setCurrentUser(7L); OwnerContext.setCurrentTenant("3");
        WorkspaceContext.setRootOverride(workspace); WorkspaceContext.setSessionOverride("diagram-test");
        var pin = EffectContract.AuthorizedWorkspace.pin(LocalFileEffectObserver.currentOwnerIdentity(), workspace);
        context = new EffectExecutionContext(false, pin, new LocalFileEffectObserver(owner -> pin, 8 * 1024 * 1024),
                "a".repeat(64), (contract, before) -> commits.incrementAndGet());
        registry = new ToolRegistry(); new RenderDiagramTool(registry).register();
    }

    @AfterEach void cleanup() {
        WorkspaceContext.clearAll(); OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant();
    }

    @Test void svgPublishesOnlyAfterAdmissionAndOnlyTheFinalArtifactExists() throws Exception {
        assertThat(registry.hasPreparedEffect("render_diagram")).isTrue();
        assertThat(registry.executeResult("render_diagram", request(SVG, "graph.svg")).errorCode())
                .isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        var handle = prepare(SVG, "graph.svg");
        assertThat(handle.rejected()).isFalse();
        assertThat(Files.exists(workspace.resolve("graph.svg"))).isFalse();
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
        registry.commitPrepared(handle);
        assertThat(registry.executePrepared(handle).result().isSuccess()).isTrue();
        assertThat(Files.readString(workspace.resolve("graph.svg")))
                .contains("width=\"640\" height=\"480\"", "图表", "font-family: Arial");
        try (var files = Files.list(workspace)) { assertThat(files.map(Path::getFileName).map(Path::toString).toList()).containsExactly("graph.svg"); }
        assertThat(commits).hasValue(1);
        assertThatThrownBy(() -> registry.executePrepared(handle)).isInstanceOf(IllegalStateException.class);
    }

    @Test void svgIsTheDefaultOutputAndExplicitFixedSizesArePreserved() throws Exception {
        var handle = registry.prepareEffect("render_diagram", JSON.writeValueAsString(Map.of("source", SVG)), context);
        assertThat(handle.rejected()).isFalse(); registry.commitPrepared(handle); registry.executePrepared(handle);
        assertThat(Files.exists(workspace.resolve("diagram.svg"))).isTrue();
        String fixed = "<svg width='320' height='200' viewBox='0 0 640 480'><rect width='5' height='5'/></svg>";
        assertThat(new String(RenderDiagramTool.renderStaticSvg(fixed), StandardCharsets.UTF_8)).isEqualTo(fixed);
        String percent = "<svg width='100%' viewBox='0 0 100 80'/>";
        assertThat(new String(RenderDiagramTool.renderStaticSvg(percent), StandardCharsets.UTF_8))
                .contains("width=\"100\" height=\"80\"");
    }

    @Test void missingRendererAndSourcePathsAreRejectedWithoutIntermediateWrites() throws Exception {
        Files.writeString(workspace.resolve("source.svg"), SVG);
        reject("flowchart TD\n A --> B", "nested/graph.svg", ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        reject("sequenceDiagram\n Alice->>Bob: hello", "graph.png", ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        reject(SVG, "nested/graph.png", ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        reject("source.svg", "graph.svg", ToolErrorCode.INVALID_ARGUMENT);
        reject(workspace.resolve("source.svg").toString(), "graph.svg", ToolErrorCode.INVALID_ARGUMENT);
        assertThat(Files.readString(workspace.resolve("source.svg"))).isEqualTo(SVG);
        assertThat(Files.exists(workspace.resolve("nested"))).isFalse();
        try (var files = Files.list(workspace)) { assertThat(files.map(Path::getFileName).map(Path::toString).toList()).containsExactly("source.svg"); }
        assertThat(commits).hasValue(0);
    }

    @Test void activeContentExternalResourcesAndCssEscapesNeverOverwriteTheTarget() throws Exception {
        Path target = workspace.resolve("graph.svg"); Files.writeString(target, "original");
        for (String unsafe : new String[]{
                "<!DOCTYPE svg [<!ENTITY remote SYSTEM 'file:///nonexistent'>]><svg><text>&remote;</text></svg>",
                "<?xml-stylesheet href='https://example.invalid/x.css'?><svg/>",
                "<svg><script>alert(1)</script></svg>",
                "<svg><foreignObject><div>html</div></foreignObject></svg>",
                "<svg onload='alert(1)'/>",
                "<svg><animate attributeName='fill'/></svg>",
                "<svg><use href='#shape'/></svg>",
                "<svg><use href='https://example.invalid/x.svg#id'/></svg>",
                "<svg xmlns:xlink='http://www.w3.org/1999/xlink'><use xlink:href='data:image/svg+xml,bad'/></svg>",
                "<svg><rect fill='url(https://example.invalid/x.svg)'/></svg>",
                "<svg><style>.x{fill:url(#local)}</style></svg>",
                "<svg><style>@import 'https://example.invalid/x.css';</style></svg>",
                "<svg><rect style='fill:var(--resource)'/></svg>",
                "<svg><rect style='fill:u\\72l(https://example.invalid/x.svg)'/></svg>",
                "<svg><rect fill='u\\72l(https://example.invalid/x.svg)'/></svg>",
                "<svg><rect style='fill:u/**/rl(https://example.invalid/x.svg)'/></svg>",
                "<svg xml:base='https://example.invalid/'><use href='#id'/></svg>"}) {
            var rejected = prepare(unsafe, "graph.svg");
            assertThat(rejected.rejected()).as(unsafe).isTrue(); registry.discardPrepared(rejected);
            assertThat(Files.readString(target)).isEqualTo("original");
        }
        assertThat(commits).hasValue(0);
    }

    @Test void staticInternalReferencesAndOrdinaryStylesRemainSupported() throws Exception {
        String svg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 80'>"
                + "<defs><linearGradient id='paint'><stop offset='0' stop-color='#fff'/></linearGradient>"
                + "<path id='shape' d='M0 0 L10 10'/></defs><rect width='30' height='20' fill='url(#paint)'/>"
                + "</svg>";
        assertThat(new String(RenderDiagramTool.renderStaticSvg(svg), StandardCharsets.UTF_8))
                .contains("fill='url(#paint)'", "width=\"100\" height=\"80\"");
    }

    @Test void budgetCancellationAndStrictModeStopBeforeAnyPublication() throws Exception {
        reject("<svg><text>" + "a".repeat(RenderDiagramTool.MAX_SOURCE_CHARS) + "</text></svg>", "graph.svg", ToolErrorCode.INVALID_ARGUMENT);
        reject("<svg>" + "<g>".repeat(70) + "</g>".repeat(70) + "</svg>", "graph.svg", ToolErrorCode.INVALID_ARGUMENT);
        var strict = new EffectExecutionContext(true, context.workspace(), context.observer(), context.scopeDigest(), context.preObservationCommitter());
        var denied = registry.prepareEffect("render_diagram", request(SVG, "graph.svg"), strict);
        assertThat(denied.rejected()).isTrue(); assertThat(denied.rejectedBeforeDispatch().errorCode()).isEqualTo(ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        registry.discardPrepared(denied);
        try (var binding = ToolExecutionDeadline.bind(ToolExecutionDeadline.after(1, TimeUnit.NANOSECONDS))) {
            var expired = prepare(SVG, "graph.svg"); assertThat(expired.rejected()).isTrue(); registry.discardPrepared(expired);
        }
        Thread.currentThread().interrupt();
        try { var cancelled = prepare(SVG, "graph.svg"); assertThat(cancelled.rejected()).isTrue(); registry.discardPrepared(cancelled); }
        finally { Thread.interrupted(); }
        try (var files = Files.list(workspace)) { assertThat(files.toList()).isEmpty(); }
        assertThat(commits).hasValue(0);
    }

    @Test void postPreparationExternalChangeIsPreservedAndReportedUnknown() throws Exception {
        Path target = workspace.resolve("graph.svg"); Files.writeString(target, "original");
        var handle = prepare(SVG, "graph.svg"); assertThat(handle.rejected()).isFalse(); registry.commitPrepared(handle);
        Files.writeString(target, "external");
        assertThat(registry.executePrepared(handle).result().errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.readString(target)).isEqualTo("external");
    }

    @Test void dimensionsAndResourceReuseStayWithinTheNarrowStaticProfile() throws Exception {
        for (String unsafe : new String[]{
                "<svg viewBox='0 0 100001 10'/>",
                "<svg viewBox='0 0 10000 10001'/>",
                "<svg viewBox='10000001 0 10 10'/>",
                "<svg width='100001px' height='10px'/>",
                "<svg width='9000px' height='9000px'/>",
                "<svg width='900in' height='1in'/>",
                "<svg width='101%' height='100%'/>",
                "<svg width='0px' height='10px'/>",
                "<svg width='10em' height='10px'/>",
                "<svg width='NaN' height='10px'/>",
                "<svg viewBox='0 0 Infinity 10'/>",
                "<svg><rect width='1000000000' height='10'/></svg>",
                "<svg><use href='#shape'/></svg>",
                "<svg xmlns:xlink='http://www.w3.org/1999/xlink'><use xlink:href='#shape'/></svg>",
                "<svg><defs><linearGradient id='a' href='#a'/></defs><rect fill='url(#a)'/></svg>",
                "<svg><defs><linearGradient id='a' href='#b'/><linearGradient id='b' href='#a'/></defs></svg>",
                "<svg><defs><pattern id='a'><rect fill='url(#a)'/></pattern></defs></svg>",
                "<svg><rect id='a' fill='url(#a)'/></svg>",
                "<svg><rect fill='url(#missing)'/></svg>",
                "<svg><linearGradient id='a'><stop fill='url(#a)'/></linearGradient></svg>",
                "<svg><linearGradient id='a'/><linearGradient id='a'/><rect fill='url(#a)'/></svg>"}) {
            assertThatThrownBy(() -> RenderDiagramTool.renderStaticSvg(unsafe))
                    .as(unsafe).isInstanceOf(Exception.class);
        }
        String ordinary = "<svg width='10cm' height='20mm' viewBox='-20 -10 100 80'><rect width='10' height='10'/></svg>";
        assertThat(RenderDiagramTool.renderStaticSvg(ordinary)).isNotEmpty();
        assertThat(RenderDiagramTool.renderStaticSvg("<svg width='1560' height='9003' viewBox='0 0 1560 9003'/>"))
                .isNotEmpty();
    }

    private ToolRegistry.PreparedHandle prepare(String source, String path) throws Exception {
        return registry.prepareEffect("render_diagram", request(source, path), context);
    }
    private String request(String source, String path) throws Exception { return JSON.writeValueAsString(Map.of("source", source, "path", path)); }
    private void reject(String source, String path, ToolErrorCode expected) throws Exception {
        var rejected = prepare(source, path);
        assertThat(rejected.rejected()).as(source).isTrue();
        assertThat(rejected.rejectedBeforeDispatch().errorCode()).isEqualTo(expected);
        registry.discardPrepared(rejected);
    }
}
