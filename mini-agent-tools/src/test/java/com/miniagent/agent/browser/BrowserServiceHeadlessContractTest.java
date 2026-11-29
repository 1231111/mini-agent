package com.miniagent.agent.browser;

import com.miniagent.agent.security.NetworkGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.util.ReflectionTestUtils;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real Playwright boundary test. It uses a local HTTP server and the bundled
 * headless shell; it never drives a desktop browser or a client UI.
 */
@EnabledIfSystemProperty(named = "miniagent.browser.integration", matches = "true")
class BrowserServiceHeadlessContractTest {
    private BrowserService service;
    private HttpServer http;
    private ServerSocket proxy;
    private final java.util.List<String> proxyRequestLines = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final AtomicInteger directRequests = new AtomicInteger();

    @BeforeEach
    void startLocalPage() throws Exception {
        Path root = invokeStatic("resolveBrowsersRoot");
        String directory = invokeStatic("expectedBrowserDirectory", true);
        boolean installed = Boolean.TRUE.equals(invokeStatic("isBrowserDirValid", root.resolve(directory), true));
        assertThat(installed).as("Install the exact Playwright headless shell before enabling browser integration: %s", root.resolve(directory))
                .isTrue();
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            directRequests.incrementAndGet();
            byte[] body = ("<!doctype html><html><head><title>actor-test</title></head>"
                    + "<body><main>session-boundary</main>"
                    + "<input aria-label='normal' placeholder='normal'>"
                    + "<input aria-label='truncated' placeholder='truncated' oninput='this.value=this.value.substring(0,3)'>"
                    + "<input aria-label='password' placeholder='password' type='password'>"
                    + "<div role='textbox' aria-label='editable' contenteditable='true'></div>"
                    + "</body></html>").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        http.start();
        service = new BrowserService();
        ReflectionTestUtils.setField(service, "networkGuard",
                new NetworkGuard(false, Set.of(http.getAddress().getPort()), java.net.InetAddress::getAllByName));
        ReflectionTestUtils.setField(service, "headless", true);
        ReflectionTestUtils.setField(service, "actorOperationTimeoutMillis", 15_000L);
        ReflectionTestUtils.setField(service, "maxActiveSessions", 4);
    }

    @AfterEach
    void stopLocalPage() throws Exception {
        if (service != null) service.shutdown();
        if (http != null) http.stop(0);
        if (proxy != null) proxy.close();
    }

    @Test
    void requiredEgressProxyReceivesHttpAndWebSocketAndMissingProxyNeverConnectsDirectly() throws Exception {
        AtomicInteger proxyRequests = new AtomicInteger();
        AtomicInteger socketRequests = new AtomicInteger();
        proxy = new ServerSocket();
        proxy.bind(new InetSocketAddress("127.0.0.1", 0));
        Thread.ofVirtual().start(() -> {
            while (!proxy.isClosed()) {
                try {
                    Socket socket = proxy.accept();
                    Thread.ofVirtual().start(() -> proxyResponse(socket, proxyRequests, socketRequests));
                } catch (java.io.IOException stopped) { return; }
            }
        });
        ReflectionTestUtils.setField(service, "networkGuard",
                new NetworkGuard(false, Set.of(80, http.getAddress().getPort()), java.net.InetAddress::getAllByName));
        ReflectionTestUtils.setField(service, "egressProxy", "http://127.0.0.1:" + proxy.getLocalPort());
        ReflectionTestUtils.setField(service, "egressProxyRequired", true);
        assertThat(service.navigate("proxy-session", "http://example.test/fixture")).contains("proxy-fixture", "proxy-only");
        assertThat(proxyRequests.get()).isPositive();
        assertThat(service.evaluate("proxy-session", """
                () => new Promise(resolve => {
                    const socket = new WebSocket('ws://socket.example.test/rejected');
                    socket.onerror = () => resolve('proxy-rejected-socket');
                    socket.onopen = () => { socket.close(); resolve('unexpected-open'); };
                    setTimeout(() => resolve('socket-timeout'), 3000);
                })
                """)).contains("proxy-rejected-socket");
        assertThat(socketRequests.get()).as("WebSocket handshake must pass the same egress proxy: %s", proxyRequestLines).isPositive();
        assertThat(service.navigate("proxy-local", "http://127.0.0.1:" + http.getAddress().getPort() + "/"))
                .contains("proxy-fixture");
        assertThat(directRequests.get()).as("loopback may not bypass the required proxy").isZero();

        BrowserService noProxy = new BrowserService();
        try {
            ReflectionTestUtils.setField(noProxy, "networkGuard",
                    new NetworkGuard(false, Set.of(http.getAddress().getPort()), java.net.InetAddress::getAllByName));
            ReflectionTestUtils.setField(noProxy, "headless", true);
            ReflectionTestUtils.setField(noProxy, "egressProxy", "");
            ReflectionTestUtils.setField(noProxy, "egressProxyRequired", true);
            assertThat(noProxy.navigate("must-not-direct", "http://127.0.0.1:" + http.getAddress().getPort() + "/"))
                    .contains("egress-proxy");
            assertThat(directRequests.get()).isZero();
        } finally {
            noProxy.shutdown();
        }
    }

    private void proxyResponse(Socket socket, AtomicInteger requests, AtomicInteger socketRequests) {
        try (socket) {
            socket.setSoTimeout(3000);
            BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String firstLine = input.readLine();
            if (firstLine == null) return;
            requests.incrementAndGet(); proxyRequestLines.add(firstLine);
            boolean websocket = firstLine.contains("socket.example.test");
            for (String line; (line = input.readLine()) != null && !line.isEmpty();) {
                if (line.equalsIgnoreCase("Upgrade: websocket")) websocket = true;
            }
            if (websocket) {
                socketRequests.incrementAndGet();
                socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                byte[] body = "<!doctype html><title>proxy-fixture</title><main>proxy-only</main>".getBytes(StandardCharsets.UTF_8);
                socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                        + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body);
            }
        } catch (java.io.IOException ignored) { /* Chromium may cancel background connections. */ }
    }

    @Test
    void sessionsHaveIndependentContextsAndClosingOneDoesNotBreakTheOther() {
        String url = "http://127.0.0.1:" + http.getAddress().getPort() + "/";
        assertThat(service.navigate("session-one", url)).contains("actor-test", "session-boundary");
        assertThat(service.navigate("session-two", url)).contains("actor-test", "session-boundary");

        assertThat(service.evaluate("session-one", "() => { localStorage.setItem('owner', 'one'); return localStorage.getItem('owner'); }"))
                .contains("one");
        assertThat(service.evaluate("session-two", "() => localStorage.getItem('owner')"))
                .contains("null");

        assertThat(service.close("session-one")).contains("浏览器页面已关闭");
        assertThat(service.evaluate("session-two", "() => document.body.innerText"))
                .contains("session-boundary");
        assertThat(service.hasPendingOperations("session-two")).isFalse();
    }

    @Test
    void inputMustMatchTheSameDomNodeAfterThePageHandlesItsInputEvent() {
        String session = "input-readback";
        service.navigate(session, "http://127.0.0.1:" + http.getAddress().getPort() + "/");
        assertThat(service.type(session, "normal", "exact input")).contains("\"inputVerified\":true");
        assertThat(service.type(session, "truncated", "long value")).contains("OUTCOME_UNKNOWN");
        assertThat(service.evaluate(session, "() => document.querySelector('[placeholder=truncated]').value"))
                .contains("lon").doesNotContain("long value");
        assertThat(service.type(session, "editable", "editable input")).contains("\"inputVerified\":true");
    }

    @Test
    void passwordReadbackDoesNotExposeTheSecretInEvidence() {
        String session = "password-readback";
        service.navigate(session, "http://127.0.0.1:" + http.getAddress().getPort() + "/");
        assertThat(service.type(session, "password", "secret-value-9281"))
                .contains("\"inputVerified\":true").doesNotContain("secret-value-9281");
    }

    @Test
    void aLongRunningJavascriptOperationIsBoundedAndDoesNotBlockAnotherSession() throws Exception {
        String url = "http://127.0.0.1:" + http.getAddress().getPort() + "/";
        assertThat(service.navigate("stuck-session", url)).contains("actor-test");
        assertThat(service.navigate("healthy-session", url)).contains("actor-test");
        BrowserService stuckWorker = ReflectionTestUtils.invokeMethod(service, "workerFor", "stuck-session");
        ReflectionTestUtils.setField(stuckWorker, "actorOperationTimeoutMillis", 300L);
        Object ownedProcess = ReflectionTestUtils.getField(stuckWorker, "ownedBrowserProcess");
        assertThat(ownedProcess).as("Chromium must expose a PID for deterministic timeout recovery").isNotNull();
        java.lang.reflect.Method handleAccessor = ownedProcess.getClass().getDeclaredMethod("handle");
        handleAccessor.setAccessible(true);
        ProcessHandle handle = (ProcessHandle) handleAccessor.invoke(ownedProcess);

        long started = System.nanoTime();
        String result = service.evaluate("stuck-session", "() => new Promise(() => {})");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsedMillis).isLessThan(5_000L);
        assertThat(result).containsAnyOf("OUTCOME_UNKNOWN", "TIMEOUT", "DEPENDENCY_UNAVAILABLE");
        assertThat(handle.onExit().get(5, TimeUnit.SECONDS).isAlive()).isFalse();

        // A timed-out worker is quarantined; its independent sibling remains available.
        assertThat(service.evaluate("healthy-session", "() => document.title")).contains("actor-test");
    }

    @SuppressWarnings("unchecked")
    private static <T> T invokeStatic(String name, Object... args) throws Exception {
        for (Method method : BrowserService.class.getDeclaredMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != args.length) continue;
            method.setAccessible(true);
            return (T) method.invoke(null, args);
        }
        throw new NoSuchMethodException(name);
    }

}
