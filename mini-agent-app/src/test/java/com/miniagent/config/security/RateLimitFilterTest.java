package com.miniagent.config.security;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RateLimitFilterTest {
    private static RateLimitFilter filter(int backgroundLimit) {
        var sessions = mock(JwtSessionService.class);
        when(sessions.resolveUserIdAndRefresh(any(HttpServletRequest.class))).thenReturn(7L);
        var filter = new RateLimitFilter();
        ReflectionTestUtils.setField(filter, "jwtSessionService", sessions);
        ReflectionTestUtils.setField(filter, "perMinuteConfig", 60);
        ReflectionTestUtils.setField(filter, "backgroundReadPerMinuteConfig", backgroundLimit);
        ReflectionTestUtils.setField(filter, "trustedProxyCidrsConfig", "");
        ReflectionTestUtils.invokeMethod(filter, "initRate");
        return filter;
    }

    private static MockHttpServletResponse request(RateLimitFilter filter, String method, String path) throws Exception {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        request.setRemoteAddr("127.0.0.1");
        var response = new MockHttpServletResponse();
        var admitted = new AtomicBoolean();
        filter.doFilter(request, response, (req, resp) -> admitted.set(true));
        assertEquals(response.getStatus() == 200, admitted.get(), "only accepted requests may reach the controller");
        return response;
    }

    @Test
    void sixtyUiReadsDoNotConsumeTheSixtyInteractiveRequests() throws Exception {
        var filter = filter(180);
        String[] paths = {"/api/conversations", "/api/shell/status", "/api/trace-nodes",
                "/api/conversations/s_fixture/messages", "/api/model", "/api/me/token-quota"};
        for (int i = 0; i < 60; i++) assertEquals(200, request(filter, "GET", paths[i % paths.length]).getStatus());
        for (int i = 0; i < 60; i++) assertEquals(200, request(filter, "POST", "/api/conversations").getStatus());
        var rejected = request(filter, "POST", "/api/conversations");
        assertEquals(429, rejected.getStatus());
        assertEquals("miniagent-api", rejected.getHeader("X-RateLimit-Source"));
        assertTrue(Long.parseLong(rejected.getHeader("Retry-After")) > 0);
    }

    @Test
    void taskInspectorAndUiHaveIndependentBoundedBuckets() throws Exception {
        var filter = filter(2);
        String[] paths = {"/api/conversations/s_fixture/task",
                "/api/conversations/s_fixture/inspector-snapshot", "/api/conversations"};
        for (String path : paths) {
            assertEquals(200, request(filter, "GET", path).getStatus(), path);
            assertEquals(200, request(filter, "GET", path).getStatus(), path);
            assertEquals(429, request(filter, "GET", path).getStatus(), path);
        }
        assertEquals(429, request(filter, "GET", "/api/shell/status").getStatus(), "UI reads share their finite bucket");
        assertEquals(200, request(filter, "POST", "/api/conversations").getStatus());
    }

    @Test
    void sseAndUnknownGetsStillConsumeTheOrdinaryRequestBudget() throws Exception {
        var filter = filter(180);
        for (int i = 0; i < 60; i++) {
            String path = i % 2 == 0 ? "/api/conversations/s_fixture/traces"
                    : "/api/conversations/s_fixture/messages/stream";
            assertEquals(200, request(filter, "GET", path).getStatus());
        }
        assertEquals(429, request(filter, "GET", "/api/conversations/s_fixture/traces").getStatus());
        assertEquals(429, request(filter, "GET", "/api/unlisted-read").getStatus());
        assertEquals(200, request(filter, "GET", "/api/shell/status").getStatus());
    }

    @Test
    void writesToUiPathsAreNeverClassifiedAsReadRefreshes() throws Exception {
        var filter = filter(2);
        for (int i = 0; i < 60; i++) assertEquals(200, request(filter, "PUT", "/api/model").getStatus());
        assertEquals(429, request(filter, "PUT", "/api/model").getStatus());
        assertEquals(200, request(filter, "GET", "/api/model").getStatus());
        assertEquals(200, request(filter, "GET", "/api/model").getStatus());
        assertEquals(429, request(filter, "GET", "/api/model").getStatus());
    }

    @Test
    void redisUsesIndependentReadKeysAndUiExhaustionDoesNotConsumePostOrSseBudget() throws Exception {
        var filter = filter(2);
        var redis = mock(RedisRateLimiter.class);
        var counts = new HashMap<String, Long>();
        when(redis.increment(anyString(), eq(60L))).thenAnswer(invocation ->
                counts.merge(invocation.getArgument(0, String.class), 1L, Long::sum));
        ReflectionTestUtils.setField(filter, "redisRateLimiter", redis);

        assertEquals(200, request(filter, "GET", "/api/conversations").getStatus());
        assertEquals(200, request(filter, "GET", "/api/shell/status").getStatus());
        assertEquals(429, request(filter, "GET", "/api/model").getStatus());
        assertEquals(200, request(filter, "GET", "/api/conversations/s_fixture/task").getStatus());
        assertEquals(200, request(filter, "GET", "/api/conversations/s_fixture/inspector-snapshot").getStatus());
        assertEquals(200, request(filter, "POST", "/api/conversations").getStatus());
        assertEquals(200, request(filter, "GET", "/api/conversations/s_fixture/traces").getStatus());

        var keys = ArgumentCaptor.forClass(String.class);
        verify(redis, times(7)).increment(keys.capture(), eq(60L));
        String prefix = "mini-agent:rate-limit:";
        assertEquals(List.of(
                prefix + "background-read:ui-read:u:7",
                prefix + "background-read:ui-read:u:7",
                prefix + "background-read:ui-read:u:7",
                prefix + "background-read:task:u:7",
                prefix + "background-read:inspector:u:7",
                prefix + "request:u:7",
                prefix + "request:u:7"), keys.getAllValues());
        assertEquals(2L, counts.get(prefix + "request:u:7"), "only POST and SSE consume the ordinary budget");
        verifyNoMoreInteractions(redis);
    }
}
