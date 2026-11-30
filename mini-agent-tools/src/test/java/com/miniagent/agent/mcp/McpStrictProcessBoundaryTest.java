package com.miniagent.agent.mcp;

import com.miniagent.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs a real, bounded Java MCP fixture; no shell, external binary or network is required. */
class McpStrictProcessBoundaryTest {
    @TempDir Path temp;

    @Test
    void strictConnectAllNeverStartsTheConfiguredProcess() throws Exception {
        verifyStrict(Entry.CONNECT);
    }

    @Test
    void strictReconnectNeverStartsTheConfiguredProcess() throws Exception {
        verifyStrict(Entry.RECONNECT);
    }

    @Test
    void strictRefreshNeverStartsTheConfiguredProcess() throws Exception {
        verifyStrict(Entry.REFRESH);
    }

    @Test
    void compatibilityConnectAllCanStartTheSameControlledFixture() throws Exception {
        verifyCompatibility(Entry.CONNECT);
    }

    @Test
    void compatibilityReconnectCanStartTheSameControlledFixture() throws Exception {
        verifyCompatibility(Entry.RECONNECT);
    }

    @Test
    void compatibilityRefreshCanStartTheSameControlledFixture() throws Exception {
        verifyCompatibility(Entry.REFRESH);
    }

    private void verifyStrict(Entry entry) throws Exception {
        Path marker = temp.resolve("strict-" + entry + ".pid");
        ToolRegistry registry = new ToolRegistry(true);
        McpToolBridge bridge = bridge(registry, marker);
        try {
            switch (entry) {
                case CONNECT -> bridge.connectAll();
                case RECONNECT -> bridge.recoverUnhealthyServers();
                case REFRESH -> {
                    assertThatThrownBy(() -> bridge.refreshServer("fixture"))
                            .isInstanceOf(SecurityException.class);
                    assertThat(bridge.refreshAll()).containsEntry("success", false);
                }
            }
            assertThat(Files.exists(marker)).as("strict entry %s must not launch the fixture", entry).isFalse();
            assertThat(registry.hasTool("mcp__fixture__ping")).isFalse();
        } finally {
            shutdownBridgeAndWait(bridge);
        }
    }

    private void verifyCompatibility(Entry entry) throws Exception {
        Path marker = temp.resolve("compatible-" + entry + ".pid");
        ToolRegistry registry = new ToolRegistry(false);
        McpToolBridge bridge = bridge(registry, marker);
        try {
            switch (entry) {
                case CONNECT -> bridge.connectAll();
                case RECONNECT -> bridge.recoverUnhealthyServers();
                case REFRESH -> assertThat(bridge.refreshServer("fixture")).containsEntry("success", true);
            }
            // Registration follows the fixture's initialize and tools/list replies,
            // so this is a deterministic readiness signal rather than a sleep.
            assertThat(registry.hasTool("mcp__fixture__ping")).isTrue();
            assertThat(Files.isRegularFile(marker)).isTrue();
            List<Process> processes = trackedProcesses(bridge);
            assertThat(processes).hasSize(1);
            assertThat(processes.get(0).pid()).isEqualTo(readPid(marker));
            assertThat(processes.get(0).isAlive()).isTrue();
        } finally {
            shutdownBridgeAndWait(bridge);
        }
    }

    private static McpToolBridge bridge(ToolRegistry registry, Path marker) throws Exception {
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")
                ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable).toRealPath();
        Path testClasses = Path.of(MarkerServer.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toRealPath();
        McpProperties.Server server = new McpProperties.Server();
        server.setId("fixture");
        server.setOwnerTenantId("fixture-tenant");
        server.setOwnerUserId(1L);
        server.setCommand(java.toString());
        server.setAllowedExecutable(java.toString());
        server.setArgs(List.of("-cp", testClasses.toString(), MarkerServer.class.getName(), marker.toString()));
        server.setAllowedTools(List.of("ping"));
        server.setRequestTimeoutSeconds(10);
        McpProperties properties = new McpProperties();
        properties.setEnabled(true);
        properties.setAutoReconnectEnabled(true);
        properties.setServers(List.of(server));
        McpToolBridge bridge = new McpToolBridge();
        ReflectionTestUtils.setField(bridge, "properties", properties);
        ReflectionTestUtils.setField(bridge, "toolRegistry", registry);
        return bridge;
    }

    private static long readPid(Path marker) throws Exception {
        return Long.parseLong(Files.readString(marker, StandardCharsets.UTF_8));
    }

    private static List<Process> trackedProcesses(McpToolBridge bridge) {
        Object value = ReflectionTestUtils.getField(bridge, "clients");
        if (!(value instanceof Map<?, ?> clients)) throw new IllegalStateException("MCP client map missing");
        return clients.values().stream().map(client -> {
            Object process = ReflectionTestUtils.getField(client, "process");
            if (!(process instanceof Process tracked)) throw new IllegalStateException("MCP process missing");
            return tracked;
        }).toList();
    }

    private static void shutdownBridgeAndWait(McpToolBridge bridge) throws Exception {
        List<Process> processes = trackedProcesses(bridge);
        bridge.shutdown();
        for (Process process : processes) {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                // Only use the Process object owned by this bridge, never a PID
                // read from the marker which may have been reused by the OS.
                process.destroyForcibly();
                if (!process.waitFor(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("Fixture process did not stop");
            }
        }
    }

    private enum Entry { CONNECT, RECONNECT, REFRESH }

    /** A deliberately minimal JSON-RPC server executed in a separate JVM. */
    public static final class MarkerServer {
        private static final Pattern ID = Pattern.compile("\\\"id\\\"\\s*:\\s*(\\d+)");

        public static void main(String[] args) throws Exception {
            Files.writeString(Path.of(args[0]), Long.toString(ProcessHandle.current().pid()), StandardCharsets.UTF_8);
            try (BufferedInputStream input = new BufferedInputStream(System.in)) {
                while (true) {
                    String header = line(input);
                    if (header == null) return;
                    if (!header.regionMatches(true, 0, "Content-Length:", 0, 15)) continue;
                    int length = Integer.parseInt(header.substring(15).trim());
                    if (!"".equals(line(input))) throw new IllegalStateException("invalid frame header");
                    byte[] body = input.readNBytes(length);
                    if (body.length != length) return;
                    String request = new String(body, StandardCharsets.UTF_8);
                    Matcher id = ID.matcher(request);
                    if (!id.find()) continue; // initialized notification
                    String result = request.contains("\"tools/list\"")
                            ? "{\"tools\":[{\"name\":\"ping\",\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}]}"
                            : "{}";
                    System.out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
                    System.out.flush();
                }
            }
        }

        private static String line(BufferedInputStream input) throws Exception {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int b;
            while ((b = input.read()) != -1) {
                if (b == '\n') return bytes.toString(StandardCharsets.UTF_8).replace("\r", "");
                if (bytes.size() >= 4096) throw new IllegalStateException("fixture header too large");
                bytes.write(b);
            }
            return bytes.size() == 0 ? null : bytes.toString(StandardCharsets.UTF_8);
        }
    }
}
