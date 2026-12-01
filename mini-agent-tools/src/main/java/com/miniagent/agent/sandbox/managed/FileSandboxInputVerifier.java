package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.artifact.FileSandboxArtifactStore;
import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.agent.tool.WorkspaceContext;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Reads and hashes the actual frozen CAS bundle before any durable dispatch intent. */
public final class FileSandboxInputVerifier implements SandboxInputVerifier {
    private final FileSandboxArtifactStore store;
    private final OwnerScopedSandboxArtifactStore ownerStore;
    public FileSandboxInputVerifier(FileSandboxArtifactStore store) {
        this.store = Objects.requireNonNull(store, "artifact store"); this.ownerStore = null;
    }
    public FileSandboxInputVerifier(OwnerScopedSandboxArtifactStore store) {
        this.store = null; this.ownerStore = Objects.requireNonNull(store, "owner-scoped artifact store");
    }

    @Override public void verify(SandboxExecutionRequest request) throws IOException {
        if (request == null) throw new IOException("sandbox request is missing");
        Long user = OwnerContext.currentUserId();
        if (user == null || !user.toString().equals(request.identity().ownerId())
                || !Objects.equals(OwnerContext.currentTenantId(), request.identity().tenantId())
                || !Objects.equals(WorkspaceContext.getSessionOverride(), request.identity().sessionId()))
            throw new IOException("sandbox input requires the exact authenticated tenant, owner and session");
        long maximum = request.requestedLimits().scope() == com.miniagent.agent.sandbox.spi.SandboxResourceLimits.Scope.WASM_STORE
                ? request.policy().maximumInputBytes()
                : Math.min(request.policy().maximumInputBytes(), request.requestedLimits().scratchBytes());
        if (request.input().byteCount() > maximum || request.input().fileCount() > request.policy().maximumInputFiles())
            throw new IOException("sandbox input reference exceeds its authorized budget");
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        byte[] buffer = new byte[8192];
        long count = 0;
        try (InputStream input = ownerStore == null ? store.openVerified(request.input()) : ownerStore.openVerified(request)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("sandbox input verification cancelled");
                if (read == 0) continue;
                if (read > maximum - count) throw new IOException("sandbox input bundle exceeds its byte budget");
                count += read;
                digest.update(buffer, 0, read);
            }
        }
        if (count != request.input().byteCount() || !HexFormat.of().formatHex(digest.digest()).equals(request.input().sha256()))
            throw new IOException("sandbox input bytes differ from the immutable request");
    }
}
