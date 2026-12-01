package com.miniagent.config.storage;

import com.miniagent.common.context.OwnerContext;

import java.util.Objects;

/**
 * Explicit capability for publishing a model-produced media artifact.
 *
 * <p>No production bean is supplied in this module. A deployment must provide
 * an implementation that binds the artifact to the durable effect journal,
 * prepared target claim, and authoritative post-observation before returning a
 * URL. Model services must fail closed when this capability is absent.</p>
 */
@FunctionalInterface
public interface ControlledMediaPublisher {
    String publish(MediaArtifact artifact) throws Exception;

    record MediaArtifact(byte[] bytes, String filename, Long ownerId, String tenantId, String targetKind) {
        public MediaArtifact {
            bytes = Objects.requireNonNull(bytes, "bytes").clone();
            if (bytes.length == 0) throw new IllegalArgumentException("media bytes cannot be empty");
            filename = Objects.requireNonNull(filename, "filename").trim();
            if (filename.isEmpty() || !filename.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,179}"))
                throw new IllegalArgumentException("media filename is unsafe");
            ownerId = Objects.requireNonNull(ownerId, "ownerId");
            if (ownerId <= 0) throw new IllegalArgumentException("media owner is invalid");
            tenantId = Objects.requireNonNull(tenantId, "tenantId").trim();
            if (tenantId.isEmpty()) throw new IllegalArgumentException("media tenant is missing");
            targetKind = Objects.requireNonNull(targetKind, "targetKind").trim();
            if (!targetKind.matches("[a-z0-9_-]{1,64}")) throw new IllegalArgumentException("media target kind is invalid");
        }

        @Override public byte[] bytes() { return bytes.clone(); }

        public static MediaArtifact capture(byte[] bytes, String filename, String targetKind) {
            OwnerContext owner = OwnerContext.capture();
            if (owner.userId() == null || owner.userId() <= 0 || owner.tenantId() == null || owner.tenantId().isBlank())
                throw new IllegalStateException("media publication requires an authenticated owner and tenant");
            return new MediaArtifact(bytes, filename, owner.userId(), owner.tenantId(), targetKind);
        }
    }
}
