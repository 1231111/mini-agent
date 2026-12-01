package com.miniagent.agent.song;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.tool.impl.LyriaMusicParams;
import com.miniagent.agent.tool.impl.MiniMaxMusicParams;
import com.miniagent.config.storage.MediaStorage;
import com.miniagent.config.storage.ControlledMediaPublisher;
import com.miniagent.common.context.OwnerContext;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Local protocol fixtures only. No provider calls, credentials, or paid requests. */
class MusicOutcomeContractTest {
    private HttpServer http;
    private String baseUrl;
    private final AtomicReference<String> body = new AtomicReference<>("{}");
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> requestId = new AtomicReference<>();
    private final MediaStorage storage = mock(MediaStorage.class);

    @BeforeEach void startServer() throws Exception {
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-test");
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet(); requestId.set(exchange.getRequestHeaders().getFirst("X-Request-ID"));
            byte[] payload = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("X-Request-ID", "provider-request-23");
            exchange.sendResponseHeaders(status.get(), payload.length);
            try (var output = exchange.getResponseBody()) { output.write(payload); }
        });
        http.start(); baseUrl = "http://127.0.0.1:" + http.getAddress().getPort();
    }
    @AfterEach void stopServer() { http.stop(0); }
    @AfterEach void clearOwner() { OwnerContext.clearCurrentUser(); OwnerContext.clearCurrentTenant(); }

    @Test void minimaxProcessingPreservesTaskAndRequestIdsWithoutResubmission() throws Exception {
        body.set("{\"base_resp\":{\"status_code\":0},\"data\":{\"status\":1,\"task_id\":\"music-task-9\"}}");
        JsonNode result = unknown(minimax().generate(minimaxParams(true)));
        assertThat(result.path("providerTaskId").asText()).isEqualTo("music-task-9");
        assertThat(result.path("requestId").asText()).isEqualTo(requestId.get()).isNotBlank();
        assertThat(result.path("providerRequestId").asText()).isEqualTo("provider-request-23");
        assertThat(result.path("providerState").asText()).isEqualTo("processing");
        assertThat(calls.get()).isEqualTo(1); verifyNoInteractions(storage);
    }

    @Test void missingPublisherStopsBeforeAnyPaidProviderCall() {
        MiniMaxMusicService service = minimax();
        ReflectionTestUtils.setField(service, "mediaPublisher", null);
        assertThat(ToolResult.fromLegacy(service.generate(minimaxParams(true))).errorCode())
                .isEqualTo(com.miniagent.agent.tool.ToolErrorCode.DEPENDENCY_UNAVAILABLE);
        assertThat(calls.get()).isZero();
    }

    @Test void missingOwnerStopsBeforeAnyPaidProviderCall() {
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
        assertThat(ToolResult.fromLegacy(lyria().generate(lyriaParams())).errorCode())
                .isEqualTo(com.miniagent.agent.tool.ToolErrorCode.PERMISSION_DENIED);
        assertThat(calls.get()).isZero();
    }

    @Test void ambiguousLyricsResponseStopsBeforeTheMusicPost() throws Exception {
        body.set("not-json");
        JsonNode result = unknown(minimax().generate(minimaxParams(false)));
        assertThat(result.path("operation").asText()).isEqualTo("lyrics_generation");
        assertThat(calls.get()).isEqualTo(1); verifyNoInteractions(storage);
    }

    @Test void serverFailureAndMalformedSuccessAreUnknownForBothProviders() throws Exception {
        status.set(503);
        unknown(minimax().generate(minimaxParams(true)));
        unknown(lyria().generate(lyriaParams()));
        status.set(200); body.set("not-json");
        unknown(minimax().generate(minimaxParams(true)));
        unknown(lyria().generate(lyriaParams()));
        assertThat(calls.get()).isEqualTo(4); verifyNoInteractions(storage);
    }

    @Test void explicitRejectedRequestRemainsFailedRatherThanUnknown() {
        status.set(400); body.set("{\"error\":\"invalid prompt\"}");
        assertThat(ToolResult.fromLegacy(minimax().generate(minimaxParams(true))).status()).isEqualTo(ToolStatus.FAILED);
        assertThat(ToolResult.fromLegacy(lyria().generate(lyriaParams())).status()).isEqualTo(ToolStatus.FAILED);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test void generatedAudioWithFailedLocalDeliveryCannotTriggerRegeneration() throws Exception {
        body.set("{\"id\":\"interaction-22\",\"output_audio\":{\"data\":\""
                + Base64.getEncoder().encodeToString("ID3-audio".getBytes(StandardCharsets.UTF_8)) + "\"}}");
        when(storage.saveGenerated(any(byte[].class), anyString())).thenThrow(new IllegalStateException("disk full"));
        JsonNode result = unknown(lyria().generate(lyriaParams()));
        assertThat(result.path("providerTaskId").asText()).isEqualTo("interaction-22");
        assertThat(result.path("providerState").asText()).isEqualTo("delivery_failed");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test void validRecognizedAudioStillProducesASuccessfulLocalArtifact() throws Exception {
        body.set("{\"output_audio\":{\"data\":\""
                + Base64.getEncoder().encodeToString("ID3-audio".getBytes(StandardCharsets.UTF_8)) + "\"}}");
        when(storage.saveGenerated(any(byte[].class), anyString())).thenReturn("/api/media/generated/test.mp3");
        String result = lyria().generate(lyriaParams());
        assertThat(ToolResult.fromLegacy(result).isSuccess()).isTrue();
        assertThat(result).contains("/api/media/generated/test.mp3");
        verify(storage, times(1)).saveGenerated(any(byte[].class), anyString());
    }

    private MiniMaxMusicService minimax() {
        MiniMaxMusicService service = new MiniMaxMusicService(); configure(service); return service;
    }
    private LyriaMusicService lyria() {
        LyriaMusicService service = new LyriaMusicService(); configure(service); return service;
    }
    private void configure(Object service) {
        ReflectionTestUtils.setField(service, "apiKey", "local-fixture-key");
        ReflectionTestUtils.setField(service, "baseUrl", baseUrl);
        ReflectionTestUtils.setField(service, "mediaStorage", storage);
        ReflectionTestUtils.setField(service, "mediaPublisher",
                (ControlledMediaPublisher) artifact -> storage.saveGenerated(artifact.bytes(), artifact.filename()));
    }
    private static MiniMaxMusicParams minimaxParams(boolean instrumental) {
        MiniMaxMusicParams params = new MiniMaxMusicParams(); params.setPrompt("local test");
        params.setInstrumental(instrumental); return params;
    }
    private static LyriaMusicParams lyriaParams() {
        LyriaMusicParams params = new LyriaMusicParams(); params.setPrompt("local test"); return params;
    }
    private static JsonNode unknown(String raw) throws Exception {
        ToolResult result = ToolResult.fromLegacy(raw);
        assertThat(result.status()).isEqualTo(ToolStatus.UNKNOWN);
        assertThat(result.retriable()).isFalse();
        JsonNode node = new ObjectMapper().readTree(raw);
        assertThat(node.path("reconciliationRequired").asBoolean()).isTrue();
        assertThat(node.path("requestId").asText()).isNotBlank();
        return node;
    }
}
