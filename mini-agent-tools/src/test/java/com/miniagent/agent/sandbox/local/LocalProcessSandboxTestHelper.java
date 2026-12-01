package com.miniagent.agent.sandbox.local;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;

/** Test-only subprocess fixture used to exercise the real no-shell transport on the current OS. */
public final class LocalProcessSandboxTestHelper {
    private static final ObjectMapper JSON = new ObjectMapper();

    private LocalProcessSandboxTestHelper() { }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "normal";
        String action = args.length > 1 ? args[1] : "";
        byte[] request = System.in.readAllBytes();
        if ("sleep".equals(mode)) {
            Thread.sleep(10_000);
            return;
        }
        if ("child-holds-pipe".equals(mode)) {
            String executable = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")
                            ? "java.exe" : "java").toString();
            new ProcessBuilder(executable, "-cp", System.getProperty("java.class.path"),
                    LocalProcessSandboxPipeHolder.class.getName()).inheritIO().start();
            Thread.sleep(10_000);
            return;
        }
        if ("flood".equals(mode)) {
            System.out.write(new byte[128 * 1024]);
            System.out.flush();
            return;
        }
        JsonNode body = JSON.readTree(request);
        String protocol = body.path("protocol").asText("");
        String requestDigest = body.path("requestDigest").asText("");
        JsonNode identity = body.path("identity");
        var response = JSON.createObjectNode().put("protocol", protocol);
        response.set("identity", identity.deepCopy());
        String responseDigest = requestDigest;
        if ("bad-binding".equals(mode)) {
            ((ObjectNode) response.get("identity")).put("ownerId", "other-owner");
            responseDigest = "0".repeat(64);
        }
        if ("malformed".equals(mode)) {
            System.out.print("not-json");
            return;
        }
        if ("duplicate".equals(mode)) {
            System.out.printf("{\"protocol\":\"%s\",\"protocol\":\"%s\"}", protocol, protocol);
            return;
        }
        if ("trailing".equals(mode)) {
            System.out.print(JSON.writeValueAsString(response) + " {} ");
            return;
        }
        if ("wrong-protocol".equals(mode)) response.put("protocol", "other-version");
        if ("terminal-no-receipt".equals(mode) && "status".equals(action)) {
            response.put("state", "SUCCEEDED").put("operationId", body.path("operationId").asText(""))
                    .put("requestDigest", requestDigest);
            System.out.write(JSON.writeValueAsBytes(response));
            return;
        }
        if ("submit".equals(action)) {
            if ("claims-rejected".equals(mode)) {
                response.put("disposition", "REJECTED_BEFORE_DISPATCH").put("rejectionCode", "HELPER_REJECTED");
            } else if (System.getenv("PATH") != null) {
                response.put("disposition", "REJECTED_BEFORE_DISPATCH").put("rejectionCode", "ENV_NOT_CLEAN");
            } else {
                response.put("disposition", "ACCEPTED").put("operationId", "op-test-1")
                        .put("requestDigest", responseDigest);
            }
        } else if ("status".equals(action) || "cancel".equals(action)) {
            response.put("state", "RUNNING").put("operationId", body.path("operationId").asText(""))
                    .put("requestDigest", requestDigest);
        } else {
            response.put("state", "UNKNOWN");
        }
        System.out.write(JSON.writeValueAsBytes(response));
        if ("nonzero".equals(mode)) System.exit(7);
    }
}
