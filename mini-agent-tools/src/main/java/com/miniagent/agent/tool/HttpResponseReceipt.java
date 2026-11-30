package com.miniagent.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.security.GuardedHttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Transport status and origin must survive even when the response is only a bounded preview. */
public final class HttpResponseReceipt {
    public static final String GET_KIND = "HTTP_GET_RECEIPT";
    public static final String POST_KIND = "HTTP_POST_RECEIPT";
    public static final int MAX_RECEIPT_CHARS = 7_800;
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpResponseReceipt() { }

    public static String from(String requestedUrl, GuardedHttpClient.Response response) {
        return from("GET", requestedUrl, response);
    }

    public static String from(String method, String requestedUrl, GuardedHttpClient.Response response) {
        String content = response.bodyText();
        int status = response.statusCode();
        if ("POST".equals(method)) {
            // A transport response, including 2xx or a business-error body,
            // cannot establish the resulting state of an arbitrary endpoint.
            // Do not expose URLs, query credentials or response bodies to the
            // model: retain bounded fingerprints for independent correlation.
            ObjectNode diagnostic = JSON.createObjectNode();
            diagnostic.put("kind", POST_KIND);
            diagnostic.put("schemaVersion", 1);
            diagnostic.put("dispatchAttempted", true);
            diagnostic.put("statusCode", status);
            diagnostic.put("requestedUrlSha256", sha256(requestedUrl));
            diagnostic.put("finalUrlSha256", sha256(response.finalUri() == null ? "" : response.finalUri().toString()));
            diagnostic.put("contentCharacters", content.length());
            diagnostic.put("contentSha256", sha256(content));
            diagnostic.put("originMetadataOmitted", true);
            diagnostic.put("contentOmitted", true);
            return ToolResult.unknown("HTTP POST was dispatched; the transport response does not verify "
                    + "the business outcome. Verify the remote state before any retry.", diagnostic.toString()).legacyText();
        }
        boolean success = status >= 200 && status < 300;
        ObjectNode result = JSON.createObjectNode();
        result.put("kind", GET_KIND);
        result.put("schemaVersion", 1);
        result.put("success", success);
        result.put("statusCode", status);
        result.put("requestedUrl", requestedUrl);
        result.put("finalUrl", response.finalUri() == null ? "" : response.finalUri().toString());
        result.put("contentCharacters", content.length());
        result.put("contentSha256", sha256(content));
        if (!success) {
            ToolErrorCode code = switch (status) {
                case 401, 403 -> ToolErrorCode.PERMISSION_DENIED;
                case 404, 410 -> ToolErrorCode.NOT_FOUND;
                case 408, 504 -> ToolErrorCode.TIMEOUT;
                case 409 -> ToolErrorCode.CONFLICT;
                case 429 -> ToolErrorCode.RATE_LIMITED;
                default -> status >= 500 ? ToolErrorCode.DEPENDENCY_UNAVAILABLE : ToolErrorCode.EXECUTION_FAILED;
            };
            result.put("errorCode", code.name());
            result.put("status", "failed");
            result.put("error", "HTTP " + method + " returned status " + status);
            result.put("retriable", status == 408 || status == 429 || status >= 500);
        }
        int length = Math.min(6_000, content.length());
        while (true) {
            if (length > 0 && length < content.length() && Character.isHighSurrogate(content.charAt(length - 1))) length--;
            String returned = content.substring(0, length);
            result.put("content", returned);
            result.put("contentStart", 0);
            result.put("contentEnd", length);
            result.put("contentTruncated", length < content.length());
            result.put("returnedContentSha256", sha256(returned));
            String encoded = result.toString();
            if (encoded.length() <= MAX_RECEIPT_CHARS) return encoded;
            if (length == 0) {
                // Do not clip an origin into a different URL to force a receipt to fit.
                return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                        "HTTP " + method + " origin metadata exceeds the bounded receipt size", false).legacyText();
            }
            length /= 2;
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
