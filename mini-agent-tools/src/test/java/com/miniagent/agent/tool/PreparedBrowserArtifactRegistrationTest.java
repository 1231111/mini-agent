package com.miniagent.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.browser.BrowserService;
import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.agent.web.WebSearchService;
import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Prepared browser artifact contracts; browser fixtures never launch a real browser. */
class PreparedBrowserArtifactRegistrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path workspace;
    private ToolRegistry registry;
    private BrowserService browser;
    private EffectExecutionContext context;
    private final AtomicInteger externalPreparations = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-3");
        WorkspaceContext.setRootOverride(workspace);
        WorkspaceContext.setSessionOverride("browser-prepared-test");
        registry = new ToolRegistry();
        browser = Mockito.mock(BrowserService.class);
        BuiltinTools tools = new BuiltinTools();
        ReflectionTestUtils.setField(tools, "registry", registry);
        ReflectionTestUtils.setField(tools, "browserService", browser);
        ReflectionTestUtils.invokeMethod(tools, "registerBrowserTools");
        var pin = EffectContract.AuthorizedWorkspace.pin(
                LocalFileEffectObserver.currentOwnerIdentity(), workspace);
        context = new EffectExecutionContext(false, pin,
                new LocalFileEffectObserver(owner -> pin, 8 * 1024 * 1024),
                "a".repeat(64), (contract, before) -> { }, externalPreparations::incrementAndGet);
    }

    @AfterEach
    void tearDown() {
        WorkspaceContext.clearAll();
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test
    void directRegistryExecutionIsDeniedAndScreenshotPublishesFrozenBytesWithImageDescriptor() throws Exception {
        byte[] screenshot = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jS1sAAAAASUVORK5CYII=");
        byte[] expected = screenshot.clone();
        when(browser.screenshotArtifact(anyString())).thenAnswer(invocation -> {
            assertThat(externalPreparations).hasValue(1);
            return new BrowserService.ScreenshotArtifact(screenshot, "https://example.test/page");
        });

        assertThat(registry.hasPreparedEffect("browser_screenshot")).isTrue();
        assertThat(registry.executeResult("browser_screenshot", "{}").errorCode())
                .isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        var handle = registry.prepareEffect("browser_screenshot", "{}", context);
        assertThat(handle.rejected()).isFalse();
        assertThat(externalPreparations).hasValue(1);
        try (var files = Files.list(workspace)) { assertThat(files.toList()).isEmpty(); }
        verify(browser).screenshotArtifact(Mockito.anyString());
        screenshot[0] = 0; // A caller-held source array cannot alter the prepared publication.

        registry.commitPrepared(handle);
        var execution = registry.executePrepared(handle);
        assertThat(execution.result().isSuccess()).isTrue();
        Path target = workspace.resolve(handle.contract().relativeTarget());
        assertThat(Files.readAllBytes(target)).containsExactly(expected);
        JsonNode result = JSON.readTree(execution.result().legacyText());
        assertThat(result.path("tool_images").size()).isEqualTo(1);
        assertThat(result.path("tool_images").get(0).path("path").asText()).isEqualTo(target.toString().replace('\\', '/'));
        assertThat(result.path("tool_images").get(0).path("mimeType").asText()).isEqualTo("image/png");
        assertThat(result.path("pageUrl").asText()).isEqualTo("https://example.test/page");
        try (var files = Files.list(workspace)) { assertThat(files.toList()).hasSize(1); }
    }

    @Test
    void extractPreservesSourceMetadataSupportsAppendAndCreatesNoSiblingArtifacts() throws Exception {
        var source = new WebSearchService.PageMetadata(
                "Example article", "2026-12-01", "https://cdn.test/cover.jpg", "https://example.test/article");
        when(browser.extractArticleWithMetadata(anyString())).thenReturn(
                new BrowserService.ArticleExtractionResult(true, "# extracted\n\nbody", List.of(source)));
        Files.writeString(workspace.resolve("article.md"), "base", StandardCharsets.UTF_8);

        var overwrite = registry.prepareEffect("browser_extract_text",
                "{\"path\":\"article.md\",\"mode\":\"overwrite\"}", context);
        assertThat(overwrite.rejected()).isFalse();
        registry.commitPrepared(overwrite);
        var first = registry.executePrepared(overwrite);
        assertThat(first.result().isSuccess()).isTrue();
        assertThat(Files.readString(workspace.resolve("article.md"))).isEqualTo("# extracted\n\nbody");
        JsonNode firstResult = JSON.readTree(first.result().legacyText());
        assertThat(firstResult.path("source_page_metadata").get(0).path("thumbnail_url").asText())
                .isEqualTo("https://cdn.test/cover.jpg");
        assertThat(firstResult.path("source_page_metadata").get(0).path("source_url").asText())
                .isEqualTo("https://example.test/article");
        assertThat(firstResult.path("source_page_metadata").get(0).path("url").asText())
                .isEqualTo("https://example.test/article");
        assertThat(firstResult.path("source_page_metadata").get(0).path("thumbnail_source_url").asText())
                .isEqualTo("https://example.test/article");
        assertThat(firstResult.path("source_page_metadata").get(0).path("publication_date").asText())
                .isEqualTo("2026-12-01");
        assertThat(firstResult.path("source_page_metadata").get(0).path("title").asText())
                .isEqualTo("Example article");

        var append = registry.prepareEffect("browser_extract_text",
                "{\"path\":\"article.md\",\"mode\":\"append\"}", context);
        assertThat(append.rejected()).isFalse();
        registry.commitPrepared(append);
        registry.executePrepared(append);
        assertThat(Files.readString(workspace.resolve("article.md")))
                .isEqualTo("# extracted\n\nbody\n\n# extracted\n\nbody");
        try (var files = Files.list(workspace)) {
            assertThat(files.map(Path::getFileName).map(Path::toString).toList()).containsExactly("article.md");
        }
        verify(browser, Mockito.times(2)).extractArticleWithMetadata(Mockito.anyString());
        assertThat(externalPreparations).hasValue(2);
    }

    @Test
    void strictOwnerAndExpiredPreparationRejectBeforeBrowserAndNeverPublish() throws Exception {
        when(browser.screenshotArtifact(anyString()))
                .thenReturn(new BrowserService.ScreenshotArtifact(new byte[]{1, 2}, "https://example.test"));
        var strict = new EffectExecutionContext(true, context.workspace(), context.observer(),
                context.scopeDigest(), context.preObservationCommitter(), externalPreparations::incrementAndGet);
        var strictHandle = registry.prepareEffect("browser_screenshot", "{}", strict);
        assertThat(strictHandle.rejectedBeforeDispatch().errorCode()).isEqualTo(ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        registry.discardPrepared(strictHandle);
        verifyNoInteractions(browser);
        assertThat(externalPreparations).hasValue(0);

        OwnerContext.setCurrentUser(99L);
        var foreign = registry.prepareEffect("browser_screenshot", "{}", context);
        assertThat(foreign.rejectedBeforeDispatch().errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
        registry.discardPrepared(foreign);
        verifyNoInteractions(browser);
        OwnerContext.setCurrentUser(7L);

        try (var deadline = ToolExecutionDeadline.bind(
                ToolExecutionDeadline.after(1, TimeUnit.NANOSECONDS))) {
            var expired = registry.prepareEffect("browser_screenshot", "{}", context);
            assertThat(expired.rejectedBeforeDispatch().errorCode()).isEqualTo(ToolErrorCode.TIMEOUT);
            registry.discardPrepared(expired);
        }
        verifyNoInteractions(browser);
        try (var files = Files.list(workspace)) { assertThat(files.toList()).isEmpty(); }
    }

    @Test
    void failedExtractionDoesNotCreateFileAndExternalChangeAfterPreparationIsUnknown() throws Exception {
        var failedExtraction = new BrowserService.ArticleExtractionResult(false,
                "{\"success\":false,\"errorCode\":\"EMPTY_RESULT\",\"error\":\"empty\"}", List.of());
        when(browser.extractArticleWithMetadata(anyString())).thenReturn(failedExtraction);
        var failed = registry.prepareEffect("browser_extract_text", "{}", context);
        assertThat(failed.rejected()).isTrue();
        registry.discardPrepared(failed);
        try (var files = Files.list(workspace)) { assertThat(files.toList()).isEmpty(); }

        var freshExtraction = new BrowserService.ArticleExtractionResult(true, "fresh", List.of());
        when(browser.extractArticleWithMetadata(anyString())).thenReturn(freshExtraction);
        Files.writeString(workspace.resolve("_source.md"), "old", StandardCharsets.UTF_8);
        var prepared = registry.prepareEffect("browser_extract_text", "{}", context);
        assertThat(prepared.rejected()).isFalse();
        registry.commitPrepared(prepared);
        Files.writeString(workspace.resolve("_source.md"), "external", StandardCharsets.UTF_8);
        assertThat(registry.executePrepared(prepared).result().errorCode())
                .isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(Files.readString(workspace.resolve("_source.md"))).isEqualTo("external");
    }

    @Test
    void unauthorizedTargetAndMissingExternalBoundaryRejectBeforeBrowserOrAnyArtifact() throws Exception {
        var missingParent = registry.prepareEffect("browser_extract_text",
                "{\"path\":\"missing/article.md\"}", context);
        assertThat(missingParent.rejected()).isTrue();
        registry.discardPrepared(missingParent);
        verifyNoInteractions(browser);
        assertThat(externalPreparations).hasValue(0);
        assertThat(workspace.resolve("missing")).doesNotExist();

        var noBoundary = new EffectExecutionContext(false, context.workspace(), context.observer(),
                context.scopeDigest(), context.preObservationCommitter());
        var blocked = registry.prepareEffect("browser_extract_text", "{}", noBoundary);
        assertThat(blocked.rejected()).isTrue();
        registry.discardPrepared(blocked);
        verifyNoInteractions(browser);
        try (var files = Files.list(workspace)) { assertThat(files.toList()).isEmpty(); }
    }
}
