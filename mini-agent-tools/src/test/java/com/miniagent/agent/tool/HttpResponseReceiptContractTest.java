package com.miniagent.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.security.GuardedHttpClient;
import com.miniagent.agent.security.NetworkGuard;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HttpResponseReceiptContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REQUEST = "https://example.org/report";

    @Test void preservesTransportStatusAndRedirectOriginWithoutInterpretingBusinessJson() throws Exception {
        String body = "{\"success\":false,\"error\":\"business validation failed\"}";
        String raw = get(200, "https://example.org/final", body);
        var result = ToolResult.fromLegacy(raw);
        assertThat(result.isSuccess()).isTrue();
        var receipt = JSON.readTree(raw);
        assertThat(receipt.path("kind").asText()).isEqualTo(HttpResponseReceipt.GET_KIND);
        assertThat(receipt.path("statusCode").asInt()).isEqualTo(200);
        assertThat(receipt.path("requestedUrl").asText()).isEqualTo(REQUEST);
        assertThat(receipt.path("finalUrl").asText()).isEqualTo("https://example.org/final");
        assertThat(receipt.path("content").asText()).isEqualTo(body);
        assertThat(receipt.path("contentTruncated").asBoolean()).isFalse();
    }

    @Test void non2xxHtmlCannotBeMarkedSuccessfulAndKeepsDiagnosticBody() throws Exception {
        for (int status : new int[]{301, 403, 404, 408, 429, 500, 503}) {
            var result = ToolResult.fromLegacy(get(status, REQUEST, "<html>error page</html>"));
            assertThat(result.isSuccess()).as("HTTP %s", status).isFalse();
            assertThat(result.data().path("statusCode").asInt()).isEqualTo(status);
            assertThat(result.data().path("content").asText()).contains("error page");
            assertThat(result.retriable()).isEqualTo(status == 408 || status == 429 || status >= 500);
        }
    }

    @Test void longAndEscapedContentStaysValidJsonBelowLoopClampWithExactPreviewHash() throws Exception {
        String content = "中文\"\\\n\u0001😀".repeat(3000);
        String raw = get(200, REQUEST, content);
        assertThat(raw.length()).isLessThanOrEqualTo(HttpResponseReceipt.MAX_RECEIPT_CHARS);
        var receipt = JSON.readTree(raw);
        String returned = receipt.path("content").asText();
        assertThat(content).startsWith(returned);
        assertThat(receipt.path("contentTruncated").asBoolean()).isTrue();
        assertThat(receipt.path("contentCharacters").asInt()).isEqualTo(content.length());
        assertThat(receipt.path("contentEnd").asInt()).isEqualTo(returned.length());
        assertThat(receipt.path("contentSha256").asText()).isEqualTo(hash(content));
        assertThat(receipt.path("returnedContentSha256").asText()).isEqualTo(hash(returned));
    }

    @Test void rejectedNetworkDestinationDoesNotMakeARequest() {
        BuiltinTools tools = new BuiltinTools();
        NetworkGuard guard = mock(NetworkGuard.class);
        GuardedHttpClient client = mock(GuardedHttpClient.class);
        when(guard.validateUrl(REQUEST)).thenReturn("destination blocked");
        ReflectionTestUtils.setField(tools, "networkGuard", guard);
        ReflectionTestUtils.setField(tools, "guardedHttpClient", client);
        for (String method : new String[]{"GET", "POST"}) {
            String raw = ReflectionTestUtils.invokeMethod(tools, "httpSend", method, REQUEST, null, null);
            assertThat(ToolResult.fromLegacy(raw).status()).isEqualTo(ToolStatus.FAILED);
        }
        verifyNoInteractions(client);
    }

    @Test void oversizedPostOriginMetadataAfterDispatchCannotBeReportedAsAnUnexecutedInvalidArgument() {
        String longUrl = REQUEST + "?value=" + "x".repeat(10_000);
        String raw = HttpResponseReceipt.from("POST", longUrl, new GuardedHttpClient.Response(200, URI.create(longUrl),
                HttpHeaders.of(Map.of(), (a, b) -> true), "accepted".getBytes(StandardCharsets.UTF_8)));
        var result = ToolResult.fromLegacy(raw);
        assertThat(result.status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(result.retriable()).isFalse();
        assertThat(raw.length()).isLessThanOrEqualTo(HttpResponseReceipt.MAX_RECEIPT_CHARS);
        assertThat(result.data().path("statusCode").asInt()).isEqualTo(200);
        assertThat(result.data().path("originMetadataOmitted").asBoolean()).isTrue();
    }

    private String get(int status, String finalUrl, String body) throws Exception {
        return request("GET", status, finalUrl, body);
    }

    @Test void postExplicitRejectionsCannotTriggerAutomaticReplayAndServerFailuresRemainUnknown() throws Exception {
        for (int status : new int[]{302, 403, 404, 408, 429, 500, 503}) {
            var result = ToolResult.fromLegacy(request("POST", status, REQUEST, "diagnostic body"));
            assertThat(result.isSuccess()).as("HTTP POST %s", status).isFalse();
            assertThat(result.status()).isEqualTo(status < 400 || status == 408 || status >= 500 ? ToolStatus.UNKNOWN : ToolStatus.FAILED);
            assertThat(result.retriable()).isFalse();
            assertThat(result.data().path("statusCode").asInt()).isEqualTo(status);
            assertThat(result.data().path("content").asText()).isEqualTo("diagnostic body");
        }
        var success = ToolResult.fromLegacy(request("POST", 201, "https://example.org/created", "{\"success\":false}"));
        assertThat(success.isSuccess()).isTrue();
        assertThat(success.data().path("content").asText()).isEqualTo("{\"success\":false}");
    }

    @Test void postTimeoutAfterDispatchAttemptIsUnknownAndMustBeReconciledBeforeRetry() throws Exception {
        BuiltinTools tools = new BuiltinTools();
        NetworkGuard guard = mock(NetworkGuard.class);
        GuardedHttpClient client = mock(GuardedHttpClient.class);
        when(client.send(eq("POST"), eq(REQUEST), isNull(), anyMap(), any(Duration.class), anyInt()))
                .thenThrow(new java.net.http.HttpTimeoutException("response timed out"));
        ReflectionTestUtils.setField(tools, "networkGuard", guard);
        ReflectionTestUtils.setField(tools, "guardedHttpClient", client);
        String raw = ReflectionTestUtils.invokeMethod(tools, "httpSend", "POST", REQUEST, null, null);
        var result = ToolResult.fromLegacy(raw);
        assertThat(result.status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(result.errorCode()).isEqualTo(ToolErrorCode.OUTCOME_UNKNOWN);
        assertThat(result.retriable()).isFalse();
        assertThat(result.data().path("dispatchAttempted").asBoolean()).isTrue();
    }

    private String request(String method, int status, String finalUrl, String body) throws Exception {
        BuiltinTools tools = new BuiltinTools();
        NetworkGuard guard = mock(NetworkGuard.class);
        GuardedHttpClient client = mock(GuardedHttpClient.class);
        when(client.send(eq(method), eq(REQUEST), isNull(), anyMap(), any(Duration.class), anyInt()))
                .thenReturn(new GuardedHttpClient.Response(status, URI.create(finalUrl),
                        HttpHeaders.of(Map.of("Content-Type", java.util.List.of("text/plain; charset=utf-8")), (a, b) -> true),
                        body.getBytes(StandardCharsets.UTF_8)));
        ReflectionTestUtils.setField(tools, "networkGuard", guard);
        ReflectionTestUtils.setField(tools, "guardedHttpClient", client);
        return ReflectionTestUtils.invokeMethod(tools, "httpSend", method, REQUEST, null, null);
    }

    private static String hash(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
