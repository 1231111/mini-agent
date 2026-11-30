package com.miniagent.agent.tool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolRegistryArgumentLoggingTest {
    @Test
    void actualRegistryLogsOnlyArgumentLengthForPostAndNestedInputs() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ToolRegistry.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.INFO);
        try {
            ToolRegistry registry = new ToolRegistry(false);
            registry.register("http_post", "fixture", Map.of("type", "object"), ignored -> "ok");
            registry.register("nested_fixture", "fixture", Map.of("type", "object"), ignored -> "ok");
            ObjectMapper json = new ObjectMapper();
            String post = json.writeValueAsString(Map.of(
                    "url", "https://private.example.test/path?code=query-private-value",
                    "body", "{\"password\":\"nested-password\",\"message\":\"patient-private-value\"}"));
            String nested = json.writeValueAsString(Map.of("items", java.util.List.of(
                    Map.of("unusualKey", "nested-private-value")), "encoded", "encoded-private-value"));
            assertThat(registry.executeResult("http_post", post).isSuccess()).isTrue();
            assertThat(registry.executeResult("nested_fixture", nested).isSuccess()).isTrue();

            var messages = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).anySatisfy(message -> assertThat(message)
                    .contains("http_post", "参数字符数: " + post.length()));
            assertThat(messages).anySatisfy(message -> assertThat(message)
                    .contains("nested_fixture", "参数字符数: " + nested.length()));
            assertThat(String.join("\n", messages)).doesNotContain("private.example.test", "query-private-value",
                    "nested-password", "patient-private-value", "nested-private-value", "encoded-private-value", post, nested);
        } finally {
            logger.detachAppender(captured);
            logger.setLevel(previous);
            captured.stop();
        }
    }
}
