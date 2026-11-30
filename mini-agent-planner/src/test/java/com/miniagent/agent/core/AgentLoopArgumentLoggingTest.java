package com.miniagent.agent.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.miniagent.agent.execution.ToolExecutionGuards;
import com.miniagent.agent.execution.ToolInvocation;
import com.miniagent.agent.execution.ToolPipeline;
import com.miniagent.agent.execution.ToolRequest;
import com.miniagent.agent.tool.ToolDescriptor;
import com.miniagent.agent.tool.ToolErrorCode;
import com.miniagent.agent.tool.ToolExecutionProfile;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolSideEffect;
import com.miniagent.agent.tool.ToolStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ChatMessage;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentLoopArgumentLoggingTest {
    @Test
    void singleToolTimeoutRetainsStructuredResultAndLogsItsStatus() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AgentLoop.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.INFO);
        try {
            AgentLoop loop = new AgentLoop();
            ToolExecutionGuards guards = mock(ToolExecutionGuards.class);
            when(guards.timeoutSeconds(anyString(), anyString())).thenReturn(10L);
            ToolPipeline pipeline = mock(ToolPipeline.class);
            ToolResult timeout = ToolResult.failure(ToolErrorCode.TIMEOUT, "controlled timeout", false);
            when(pipeline.invoke(any(ToolRequest.class))).thenReturn(ToolInvocation.executed("http_post", timeout));
            ReflectionTestUtils.setField(loop, "toolExecutionGuards", guards);
            ReflectionTestUtils.setField(loop, "toolPipeline", pipeline);
            Class<?> stateClass = Class.forName(AgentLoop.class.getName() + "$LoopState");
            var constructor = stateClass.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object state = constructor.newInstance();
            ToolExecutionRequest call = ToolExecutionRequest.builder().id("timeout").name("http_post")
                    .arguments("{} ").build();
            List<ChatMessage> messages = new ArrayList<>();
            ReflectionTestUtils.invokeMethod(loop, "executeToolCallSingle", call, messages, state, null);
            assertThat((ToolResult) ReflectionTestUtils.getField(state, "lastToolResult")).isEqualTo(timeout);
            assertThat(timeout.status()).isEqualTo(ToolStatus.TIMEOUT);
            assertThat(messages).hasSize(1);
            assertThat(messages.get(0).toString()).contains("controlled timeout");
            assertThat(captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList())
                    .anySatisfy(message -> assertThat(message).contains("http_post", "状态: TIMEOUT"));
        } finally {
            logger.detachAppender(captured);
            logger.setLevel(previous);
            captured.stop();
            AgentLoop.clearCurrentSession();
            LoopTurnContext.clear();
        }
    }

    @Test
    void singleAndParallelCachedResultsAreLoggedWithoutTheirContents() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AgentLoop.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.INFO);
        try {
            AgentLoop loop = new AgentLoop();
            ToolExecutionGuards guards = mock(ToolExecutionGuards.class);
            when(guards.descriptor("read_file")).thenReturn(new ToolDescriptor("read_file", "", Map.of(),
                    ToolSideEffect.READ_ONLY, true, false, false, ToolExecutionProfile.DEFAULT));
            ReflectionTestUtils.setField(loop, "toolExecutionGuards", guards);
            String args = "{\"path\":\"example.txt\"}";
            String result = "private patient data and arbitrary result credentials";
            ToolExecutionRequest call = ToolExecutionRequest.builder().id("cached").name("read_file").arguments(args).build();
            Class<?> stateClass = Class.forName(AgentLoop.class.getName() + "$LoopState");
            var constructor = stateClass.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object single = constructor.newInstance();
            cache(single, args, result);
            ReflectionTestUtils.invokeMethod(loop, "executeToolCallSingle", call, new ArrayList<ChatMessage>(), single, null);
            Object parallel = constructor.newInstance();
            cache(parallel, args, result);
            ReflectionTestUtils.invokeMethod(loop, "executeToolCallsParallel", List.of(call),
                    new ArrayList<ChatMessage>(), parallel, Map.of());
            List<String> messages = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).anySatisfy(message -> assertThat(message).contains("read_file", "状态: SUCCESS",
                    "结果字符数: " + result.length()).doesNotContain("[并行]"));
            assertThat(messages).anySatisfy(message -> assertThat(message).contains("[并行]", "read_file",
                    "状态: SUCCESS", "结果字符数: " + result.length()));
            assertThat(String.join("\n", messages)).doesNotContain(result, "private patient data");
        } finally {
            logger.detachAppender(captured);
            logger.setLevel(previous);
            captured.stop();
            AgentLoop.clearCurrentSession();
            LoopTurnContext.clear();
        }
    }

    @Test
    void postProgressMessageDoesNotExposeUrlOrQuery() {
        String arguments = "{\"url\":\"https://private.example.test/?token=query-secret\"}";
        String progress = ReflectionTestUtils.invokeMethod(AgentLoop.class, "formatProgressMsg", "http_post", arguments);
        assertThat(progress).contains("POST").doesNotContain("private.example.test", "query-secret", "token");
    }

    @SuppressWarnings("unchecked")
    private static void cache(Object state, String args, String result) {
        Map<String, String> cache = (Map<String, String>) ReflectionTestUtils.getField(state, "toolResultCache");
        cache.put("read_file:" + args, result);
    }

    @Test
    void singleAndParallelExecutionLogsNeverIncludeToolArguments() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AgentLoop.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.INFO);
        try {
            AgentLoop loop = new AgentLoop();
            ToolExecutionGuards guards = mock(ToolExecutionGuards.class);
            // Stop immediately after the actual logging statements; no handler
            // or model invocation is needed to exercise either execution path.
            when(guards.timeoutSeconds(anyString(), anyString())).thenThrow(new IllegalStateException("fixture stop"));
            ReflectionTestUtils.setField(loop, "toolExecutionGuards", guards);
            ObjectMapper json = new ObjectMapper();
            String arguments = json.writeValueAsString(Map.of(
                    "url", "https://private.example.test/?code=private-query",
                    "body", "{\"password\":\"nested-secret\",\"message\":\"private-record\"}"));
            ToolExecutionRequest call = ToolExecutionRequest.builder().id("call").name("http_post")
                    .arguments(arguments).build();
            Class<?> stateClass = Class.forName(AgentLoop.class.getName() + "$LoopState");
            var constructor = stateClass.getDeclaredConstructor();
            constructor.setAccessible(true);

            Object singleState = constructor.newInstance();
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(loop, "executeToolCallSingle",
                    call, new ArrayList<ChatMessage>(), singleState, null))
                    .hasStackTraceContaining("fixture stop");
            Object parallelState = constructor.newInstance();
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(loop, "executeToolCallsParallel",
                    List.of(call), new ArrayList<ChatMessage>(), parallelState, Map.of()))
                    .hasStackTraceContaining("fixture stop");

            List<String> messages = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).anySatisfy(message -> assertThat(message)
                    .contains("http_post", "参数字符数: " + arguments.length()).doesNotContain("[并行]"));
            assertThat(messages).anySatisfy(message -> assertThat(message)
                    .contains("[并行]", "http_post", "参数字符数: " + arguments.length()));
            assertThat(String.join("\n", messages)).doesNotContain("private.example.test", "private-query",
                    "nested-secret", "private-record", arguments);
        } finally {
            logger.detachAppender(captured);
            logger.setLevel(previous);
            captured.stop();
            AgentLoop.clearCurrentSession();
            LoopTurnContext.clear();
        }
    }
}
