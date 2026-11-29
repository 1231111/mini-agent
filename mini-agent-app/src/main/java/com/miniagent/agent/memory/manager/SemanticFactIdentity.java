package com.miniagent.agent.memory.manager;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Stable, case-sensitive fact identity, independent of database collation. */
public final class SemanticFactIdentity {
    private SemanticFactIdentity() {}

    // Keep this encoding compatible with migration V45; do not change existing identities.
    public static String key(String tenant, String scopeType, String scopeId, String subject, String predicate) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : new String[]{tenant, scopeType, scopeId, subject, predicate}) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
