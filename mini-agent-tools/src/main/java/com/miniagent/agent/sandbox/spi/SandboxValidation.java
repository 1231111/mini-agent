package com.miniagent.agent.sandbox.spi;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Shared structural validation. Policy values remain deployment supplied, not compiled-in allowlists. */
final class SandboxValidation {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern DOMAIN = Pattern.compile("(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)*[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");

    private SandboxValidation() { }

    static boolean identifier(String value) { return value != null && ID.matcher(value).matches(); }
    static boolean hash(String value) { return value != null && HASH.matcher(value).matches(); }
    static boolean domain(String value) { return value != null && DOMAIN.matcher(value).matches() && !value.endsWith("."); }

    static String required(String value, String field, int maxUtf8Bytes) {
        if (value == null || value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > maxUtf8Bytes)
            throw new IllegalArgumentException(field + " is required and must fit its byte limit");
        return value;
    }

    static String relativeWorkspacePath(String value, String field) {
        required(value, field, 2048);
        if (value.startsWith("/") || value.startsWith("\\") || value.matches("^[A-Za-z]:.*")
                || value.indexOf('\\') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(field + " must be a relative POSIX workspace path");
        }
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals(".."))
                throw new IllegalArgumentException(field + " must not contain empty, dot, or parent segments");
        }
        return value;
    }

}
