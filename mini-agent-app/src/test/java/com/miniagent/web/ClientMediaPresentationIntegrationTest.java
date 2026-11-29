package com.miniagent.web;

import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Real Chromium runs the shipped UI scripts against local owner-authenticated media fixtures. */
@EnabledIfSystemProperty(named = "miniagent.browser.integration", matches = "true")
class ClientMediaPresentationIntegrationTest {
    private static final String TOKEN = "fixture-only-token";
    private static final byte[] FILE = "name,total\nfixture,42\n".getBytes(StandardCharsets.UTF_8);
    private static final Set<String> SCRIPTS = Set.of("security.js", "chat/04-media.js", "chat/12-message.js",
            "chat/13-markdown.js", "chat/14-media-src.js");
    private final AtomicInteger audioRequests = new AtomicInteger();
    private final List<String> unauthorized = new CopyOnWriteArrayList<>();
    private final List<String> pageErrors = new CopyOnWriteArrayList<>();
    private HttpServer http;
    private Playwright playwright;
    private Browser browser;
    private Page page;
    private String testName;

    @BeforeEach void start(TestInfo info) throws Exception {
        testName = info.getTestMethod().orElseThrow().getName();
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", this::serve);
        http.start();
        playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(java.util.Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                .setArgs(List.of("--autoplay-policy=no-user-gesture-required")));
        page = browser.newPage(new Browser.NewPageOptions().setAcceptDownloads(true));
        page.onPageError(pageErrors::add);
        page.navigate("http://127.0.0.1:" + http.getAddress().getPort() + "/");
        assertThat(page.evaluate("() => typeof hydrateProtectedMedia")).isEqualTo("function");
    }

    @AfterEach void stop() throws Exception {
        try {
            String evidence = System.getProperty("miniagent.ui.evidence");
            if (page != null && evidence != null && !evidence.isBlank()) {
                Path root = Path.of(evidence).resolve("client-media");
                Files.createDirectories(root);
                page.screenshot(new Page.ScreenshotOptions().setPath(root.resolve(testName + ".png")));
                Files.writeString(root.resolve(testName + ".html"), page.content());
                Files.writeString(root.resolve(testName + ".errors.txt"), String.join("\n", pageErrors));
            }
        } finally {
            if (browser != null) browser.close();
            if (playwright != null) playwright.close();
            if (http != null) http.stop(0);
        }
    }

    @Test void protectedAudioPlaysAndKeepsItsNodeAndPositionAcrossStreamedRenders() {
        page.evaluate("""
                () => {
                  const root = document.querySelector('#result');
                  window.markup = renderNativeMedia('/api/generated-media/1/tone.wav', 'audio', 'fixture tone', '');
                  setMarkdownContent(root, window.markup);
                  hydrateProtectedMedia(root);
                }
                """);
        page.waitForFunction("() => document.querySelector('audio')?.readyState >= 1");
        page.evaluate("""
                async () => {
                  window.originalPlayer = document.querySelector('audio');
                  originalPlayer.currentTime = 1;
                  await originalPlayer.play();
                  setMarkdownContent(document.querySelector('#result'), markup + '<p>streamed update</p>');
                  hydrateProtectedMedia(document.querySelector('#result'));
                }
                """);
        assertThat(page.evaluate("() => originalPlayer === document.querySelector('audio') && !originalPlayer.paused && originalPlayer.currentTime >= 1"))
                .isEqualTo(true);
        assertThat(page.locator("audio").getAttribute("src")).startsWith("blob:");
        assertThat(audioRequests.get()).isEqualTo(1);
        assertCleanBrowserAndAuth();
    }

    @Test void workspaceDownloadRequiresVerifiedFileExistenceAndDeliversActualBytes() throws Exception {
        page.evaluate("""
                () => {
                  const root = document.querySelector('#result');
                  root.innerHTML = workspaceFileDownloadLink('present.csv', 'present.csv')
                    + workspaceFileDownloadLink('missing.csv', 'missing.csv');
                  hydrateProtectedMedia(root);
                }
                """);
        Locator present = page.locator("[data-download-name='present.csv']");
        Locator missing = page.locator("[data-download-name='missing.csv']");
        page.waitForFunction("() => document.querySelector('[data-download-name=\"present.csv\"]')?.hasAttribute('data-auth-download')");
        page.waitForFunction("() => document.querySelector('[data-download-name=\"missing.csv\"] small')?.textContent.includes('未提供下载')");
        assertThat(missing.getAttribute("aria-disabled")).isEqualTo("true");
        assertThat(missing.getAttribute("data-auth-download")).isNull();
        Download download = page.waitForDownload(present::click);
        assertThat(download.suggestedFilename()).isEqualTo("present.csv");
        assertThat(Files.readAllBytes(download.path())).isEqualTo(FILE);
        assertCleanBrowserAndAuth();
    }

    @Test void missingProtectedAudioShowsDownloadRecoveryInsteadOfSilentSuccess() {
        page.evaluate("""
                () => {
                  const root = document.querySelector('#result');
                  root.innerHTML = renderNativeMedia('/api/conversation-media/fixture-session/missing.wav', 'audio', 'missing', '');
                  hydrateProtectedMedia(root);
                }
                """);
        page.waitForFunction("() => !!document.querySelector('.media-preview-error a[data-auth-download]')");
        assertThat(page.locator("audio").getAttribute("data-media-error")).isEqualTo("1");
        assertThat(page.locator(".media-preview-error").textContent()).contains("媒体加载失败");
        assertThat(page.locator(".media-preview-error a").getAttribute("data-auth-download"))
                .isEqualTo("/api/conversation-download/fixture-session/missing.wav");
        assertCleanBrowserAndAuth();
    }

    private void assertCleanBrowserAndAuth() {
        assertThat(pageErrors).isEmpty();
        assertThat(unauthorized).as("protected resource requests must carry the bearer header").isEmpty();
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.startsWith("/js/") && SCRIPTS.contains(path.substring(4))) {
            try (var input = getClass().getResourceAsStream("/static" + path)) {
                if (input == null) { respond(exchange, 404, "text/plain", new byte[0]); return; }
                respond(exchange, 200, "application/javascript; charset=utf-8", input.readAllBytes());
            }
            return;
        }
        if (path.startsWith("/api/")) {
            if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                unauthorized.add(path); respond(exchange, 403, "text/plain", new byte[0]); return;
            }
            if (path.equals("/api/generated-media/1/tone.wav")) {
                audioRequests.incrementAndGet(); respond(exchange, 200, "audio/wav", wav()); return;
            }
            if (path.equals("/api/workspace-download/present.csv")) {
                respond(exchange, 200, "text/csv", FILE); return;
            }
            respond(exchange, 404, "text/plain", new byte[0]); return;
        }
        String html = "<!doctype html><html><head><meta charset='utf-8'><title>media fixture</title></head><body>"
                + "<main id='result'></main><div id='dragOverlay'></div><div id='lightbox'><div id='lightboxStage'></div></div>"
                + "<script>let currentId='fixture-session';</script>"
                + "<script src='/js/security.js'></script><script src='/js/chat/04-media.js'></script>"
                + "<script src='/js/chat/12-message.js'></script><script src='/js/chat/13-markdown.js'></script>"
                + "<script src='/js/chat/14-media-src.js'></script>"
                + "<script>MiniAuth.setToken('" + TOKEN + "');</script></body></html>";
        respond(exchange, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1); exchange.close(); return;
        }
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (var output = exchange.getResponseBody()) { if (body.length > 0) output.write(body); }
    }

    private static byte[] wav() {
        int samples = 8_000 * 4, length = samples * 2;
        ByteBuffer out = ByteBuffer.allocate(44 + length).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + length);
        out.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
        out.putInt(8_000).putInt(16_000).putShort((short) 2).putShort((short) 16);
        out.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(length);
        for (int i = 0; i < samples; i++) out.putShort((short) (Math.sin(2 * Math.PI * 440 * i / 8_000) * 500));
        return out.array();
    }
}
