package com.miniagent.agent.tool;

import com.miniagent.agent.security.GuardedHttpClient;
import com.miniagent.agent.security.NetworkGuard;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the real HTTP transport against a test-owned loopback server. */
class HttpPostControlledEndpointTest {
    @Test
    void postResponsesAndLostResponseStayUnknownWithoutRevealingCredentialsOrBody() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        AtomicInteger received = new AtomicInteger();
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            received.incrementAndGet();
            if (exchange.getRequestURI().getPath().equals("/disconnect")) {
                // Simulate a server committing an action and dropping the response.
                exchange.close();
                return;
            }
            if (exchange.getRequestURI().getPath().equals("/redirect")) {
                exchange.getResponseHeaders().set("Location", "/redirect-target");
                exchange.sendResponseHeaders(307, -1);
                exchange.close();
                return;
            }
            if (exchange.getRequestURI().getPath().equals("/unavailable")) {
                exchange.getResponseHeaders().set("Retry-After", "0");
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            int status = switch (exchange.getRequestURI().getPath()) {
                case "/accepted" -> 202;
                case "/rejected" -> 403;
                default -> 200;
            };
            byte[] response = "{\"errcode\":123,\"detail\":\"private-response-secret\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            NetworkGuard guard = new NetworkGuard(false, Set.of(port), InetAddress::getAllByName);
            BuiltinTools tools = tools(guard);
            String base = "http://127.0.0.1:" + port;
            for (String path : new String[]{"/ok", "/accepted", "/rejected", "/disconnect", "/redirect", "/unavailable"}) {
                int before = received.get();
                String raw = send(tools, "POST", base + path + "?token=private-query-secret",
                        "private-request-secret");
                ToolResult result = ToolResult.fromLegacy(raw);
                assertThat(result.status()).as(path).isEqualTo(ToolStatus.UNKNOWN);
                assertThat(result.retriable()).isFalse();
                assertThat(received.get()).as("endpoint received %s", path).isGreaterThan(before);
                assertThat(raw).doesNotContain("private-query-secret", "private-request-secret",
                        "private-response-secret", base, path);
                if (path.equals("/redirect") || path.equals("/disconnect")) {
                    assertThat(received.get()).isEqualTo(before + 1);
                } else {
                    if (path.equals("/unavailable")) assertThat(received.get()).isEqualTo(before + 1);
                    int expected = path.equals("/accepted") ? 202 : path.equals("/rejected") ? 403
                            : path.equals("/unavailable") ? 503 : 200;
                    assertThat(result.data().path("statusCode").asInt()).isEqualTo(expected);
                    assertThat(result.data().path("contentOmitted").asBoolean()).isTrue();
                }
            }
            // Preserve the existing GET result contract.
            ToolResult get = ToolResult.fromLegacy(send(tools, "GET", base + "/ok", null));
            assertThat(get.status()).isEqualTo(ToolStatus.SUCCESS);
            assertThat(get.data().path("content").asText()).contains("private-response-secret");

            int before = received.get();
            ToolResult invalid = ToolResult.fromLegacy(send(tools, "POST", "not-a-url", "ignored"));
            assertThat(invalid.status()).isEqualTo(ToolStatus.FAILED);
            assertThat(invalid.errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
            int disallowedPort = port == 1 ? 2 : 1;
            BuiltinTools denied = tools(new NetworkGuard(false, Set.of(disallowedPort), InetAddress::getAllByName));
            ToolResult blocked = ToolResult.fromLegacy(send(denied, "POST", base + "/ok?token=private-query-secret", "ignored"));
            assertThat(blocked.status()).isEqualTo(ToolStatus.FAILED);
            assertThat(blocked.errorCode()).isEqualTo(ToolErrorCode.PERMISSION_DENIED);
            assertThat(blocked.legacyText()).doesNotContain("private-query-secret");
            assertThat(received.get()).isEqualTo(before);
        } finally {
            server.stop(0);
        }
    }

    private static BuiltinTools tools(NetworkGuard guard) {
        BuiltinTools tools = new BuiltinTools();
        ReflectionTestUtils.setField(tools, "networkGuard", guard);
        ReflectionTestUtils.setField(tools, "guardedHttpClient", new GuardedHttpClient(guard, 0));
        return tools;
    }

    private static String send(BuiltinTools tools, String method, String url, String body) {
        return ReflectionTestUtils.invokeMethod(tools, "httpSend", method, url, body, "application/json");
    }
}
