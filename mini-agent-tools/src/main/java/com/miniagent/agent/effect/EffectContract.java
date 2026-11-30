package com.miniagent.agent.effect;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * A trusted caller's desired local-file postcondition. This object must be built
 * from the authenticated owner and pinned workspace, never directly from model
 * arguments. It describes an observation target; it grants no execution or retry
 * permission.
 */
public record EffectContract(AuthorizedWorkspace workspace, String relativeTarget,
                             boolean expectedPostExists, String expectedPostSha256,
                             String observationNonce) {
    public EffectContract {
        workspace = Objects.requireNonNull(workspace, "workspace");
        relativeTarget = normalizeRelativeTarget(relativeTarget);
        observationNonce = Objects.requireNonNullElse(observationNonce, "").trim();
        if (!observationNonce.matches("[A-Za-z0-9_-]{16,128}")) {
            throw new IllegalArgumentException("trusted observation nonce must be 16-128 safe characters");
        }
        expectedPostSha256 = Objects.requireNonNullElse(expectedPostSha256, "").toLowerCase(java.util.Locale.ROOT);
        if (expectedPostExists && !expectedPostSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("existing file postcondition requires a SHA-256 digest");
        }
        if (!expectedPostExists && !expectedPostSha256.isEmpty()) {
            throw new IllegalArgumentException("absent file postcondition cannot include a digest");
        }
    }

    /** Digest binds owner, pinned root, relative target and desired state without storing file contents. */
    public String intentDigest() {
        return digest(List.of(workspace.ownerId(), workspace.rootIdentity(), relativeTarget,
                Boolean.toString(expectedPostExists), expectedPostSha256));
    }

    /** Generate a per-attempt nonce in trusted application code, never from model output. */
    public static String newObservationNonce() {
        return java.util.UUID.randomUUID().toString();
    }

    private static String normalizeRelativeTarget(String value) {
        if (value == null || value.isBlank() || value.length() > 4096) {
            throw new IllegalArgumentException("relative target is required");
        }
        String normalizedSeparators = value.replace('\\', '/');
        if (normalizedSeparators.startsWith("/") || normalizedSeparators.startsWith("//")
                || normalizedSeparators.matches("^[A-Za-z]:.*") || normalizedSeparators.indexOf(':') >= 0
                || normalizedSeparators.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("target must be a safe workspace-relative path");
        }
        String[] parts = normalizedSeparators.split("/", -1);
        if (parts.length == 0) throw new IllegalArgumentException("relative target is required");
        for (String part : parts) {
            if (part.isBlank() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("target contains an unsafe path segment");
            }
        }
        return String.join("/", parts);
    }

    /** Immutable authority pin created by a trusted workspace/session service. */
    public record AuthorizedWorkspace(String ownerId, Path root, String rootIdentity) {
        public AuthorizedWorkspace {
            ownerId = Objects.requireNonNullElse(ownerId, "").trim();
            if (ownerId.isEmpty() || ownerId.length() > 256) {
                throw new IllegalArgumentException("authenticated owner id is required");
            }
            root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
            rootIdentity = Objects.requireNonNullElse(rootIdentity, "").toLowerCase(java.util.Locale.ROOT);
            if (!rootIdentity.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("trusted root identity must be a SHA-256 digest");
            }
        }

        /**
         * Pin a real existing directory for a trusted authenticated owner. Call this
         * from the workspace authorization boundary after resolving the owner's binding.
         */
        public static AuthorizedWorkspace pin(String authenticatedOwnerId, Path trustedRoot) throws IOException {
            return pin(authenticatedOwnerId, trustedRoot, JnaLinuxFdApi.system());
        }

        static AuthorizedWorkspace pin(String authenticatedOwnerId, Path trustedRoot, LinuxFdApi api) throws IOException {
            String owner = Objects.requireNonNullElse(authenticatedOwnerId, "").trim();
            if (owner.isEmpty()) throw new IllegalArgumentException("authenticated owner id is required");
            Path normalized = Objects.requireNonNull(trustedRoot, "trustedRoot").toAbsolutePath().normalize();
            LinuxFileObservationBackend backend = new LinuxFileObservationBackend(api);
            if (backend.available()) return new AuthorizedWorkspace(owner, normalized, backend.pin(owner, normalized));
            // Unsupported platforms keep a DTO with a clearly non-authoritative pin;
            // there is no Java path-stat/hash fallback that can assert authority.
            Path real = normalized.toRealPath();
            if (!real.equals(normalized) || Files.isSymbolicLink(normalized)
                    || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("workspace root is not a canonical directory");
            }
            String identity = digest(List.of("NON_AUTHORITATIVE_WORKSPACE", owner, real.toString()));
            return new AuthorizedWorkspace(owner, real, identity);
        }
    }

    static String digest(List<String> fields) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] bytes = field.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", impossible);
        }
    }
}
