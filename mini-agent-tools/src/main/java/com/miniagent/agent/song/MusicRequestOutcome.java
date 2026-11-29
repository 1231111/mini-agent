package com.miniagent.agent.song;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.tool.ToolResult;

import java.util.UUID;

/** Correlation evidence, not a claim that a provider implements idempotency or a query API. */
final class MusicRequestOutcome {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String requestId = UUID.randomUUID().toString();
    private final String provider;
    private final String operation;
    private String providerTaskId;
    private String providerRequestId;

    MusicRequestOutcome(String provider, String operation) {
        this.provider = provider;
        this.operation = operation;
    }

    String requestId() { return requestId; }

    void observe(JsonNode response) {
        if (response == null) return;
        String task = first(response.at("/task_id"), response.at("/data/task_id"),
                response.at("/id"), response.at("/interaction/id"));
        String request = first(response.at("/request_id"), response.at("/trace_id"),
                response.at("/base_resp/trace_id"));
        if (task != null) providerTaskId = task;
        if (request != null) providerRequestId = request;
    }

    void observeRequestId(String value) {
        if (value != null && !value.isBlank() && value.length() <= 512) providerRequestId = value;
    }

    String unknown(String state, String message) {
        ObjectNode data = JSON.createObjectNode();
        data.put("provider", provider);
        data.put("operation", operation);
        data.put("requestId", requestId);
        data.put("providerState", state);
        if (providerTaskId != null) data.put("providerTaskId", providerTaskId);
        if (providerRequestId != null) data.put("providerRequestId", providerRequestId);
        data.put("reconciliationRequired", true);
        data.put("hint", "请按 requestId 和供应商标识核对原请求；不要重新提交生成请求。没有可用查询接口时需人工核对供应商记录。");
        return ToolResult.unknown(message, data.toString()).legacyText();
    }

    private static String first(JsonNode... candidates) {
        for (JsonNode candidate : candidates) {
            if (candidate != null && candidate.isValueNode() && !candidate.isNull()) {
                String value = candidate.asText("");
                if (!value.isBlank() && value.length() <= 512) return value;
            }
        }
        return null;
    }
}
