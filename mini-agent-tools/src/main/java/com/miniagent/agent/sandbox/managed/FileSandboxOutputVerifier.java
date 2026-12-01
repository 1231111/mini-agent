package com.miniagent.agent.sandbox.managed;

import com.miniagent.agent.sandbox.artifact.OwnerScopedSandboxArtifactStore;
import com.miniagent.agent.sandbox.spi.SandboxExecutionReceipt;
import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.agent.tool.WorkspaceContext;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads provider outputs from an operator-provisioned, content-addressed local
 * spool. Only signed receipt digests determine names; artifact IDs are never
 * paths. The coordinator independently hashes every returned byte stream.
 *
 * <p>This Java pathname channel requires a protected install/spool ACL. It is
 * compatibility infrastructure, not a native file capability or platform proof.
 * The VM supervisor must publish immutable, single-link files as sha256.blob.</p>
 */
public final class FileSandboxOutputVerifier implements SandboxOutputVerifier {
    private final Path root;
    private final List<DirectoryPin> pins;
    private final OwnerScopedSandboxArtifactStore ownerStore;

    public FileSandboxOutputVerifier(Path existingRoot) throws IOException {
        Objects.requireNonNull(existingRoot, "output root");
        if (!existingRoot.isAbsolute()) throw new IOException("sandbox output root must be absolute");
        root = existingRoot.normalize();
        pins = pinChain(root);
        ownerStore = null;
    }

    /** Production composition: receipt outputs stay in the same owner-isolated CAS as inputs. */
    public FileSandboxOutputVerifier(OwnerScopedSandboxArtifactStore ownerStore) {
        this.root = null;
        this.pins = List.of();
        this.ownerStore = Objects.requireNonNull(ownerStore, "owner-scoped output store");
    }

    @Override public OutputSnapshot open(SandboxExecutionRequest request, SandboxExecutionReceipt receipt) throws IOException {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(receipt, "receipt");
        requireScope(request);
        if (!request.identity().equals(receipt.identity()) || !request.requestDigest().equals(receipt.requestDigest()))
            throw new IOException("sandbox output receipt differs from request");
        if (ownerStore == null) requirePins();
        Map<String, String> artifacts = Map.copyOf(receipt.artifactSha256ById());
        return new OutputSnapshot() {
            private final List<InputStream> opened = new ArrayList<>();
            private boolean closed;
            @Override public InputStream openOutput() throws IOException {
                return open(receipt.outputSha256(), request.requestedLimits().outputBytes());
            }
            @Override public Set<String> artifactIds() throws IOException { requireOpen(); return artifacts.keySet(); }
            @Override public InputStream openArtifact(String id) throws IOException {
                requireOpen();
                String digest = artifacts.get(id);
                if (digest == null) throw new IOException("artifact is not in the signed receipt");
                return open(digest, request.requestedLimits().scratchBytes());
            }
            private InputStream open(String digest, long maximum) throws IOException {
                requireOpen(); requireScope(request);
                if (ownerStore != null) {
                    InputStream verified = ownerStore.openReceiptBlob(request, digest, maximum);
                    opened.add(verified);
                    return verified;
                }
                InputStream input = openPinned(digest, maximum);
                opened.add(input);
                return input;
            }
            private void requireOpen() throws IOException { if (closed) throw new IOException("sandbox output snapshot closed"); }
            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                IOException failure = null;
                for (InputStream stream : opened) try { stream.close(); }
                catch (IOException invalid) { if (failure == null) failure = invalid; else failure.addSuppressed(invalid); }
                if (ownerStore == null) requirePins();
                if (failure != null) throw failure;
            }
        };
    }

    private InputStream openPinned(String digest, long maximum) throws IOException {
        if (digest == null || !digest.matches("[a-f0-9]{64}") || maximum < 0)
            throw new IOException("sandbox output digest or byte budget is invalid");
        requirePins();
        Path target = root.resolve(digest + ".blob");
        BasicFileAttributes before = attributes(target, maximum);
        InputStream input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS);
        try {
            requireVersion(before, attributes(target, maximum));
            requirePins();
        } catch (IOException failed) { input.close(); throw failed; }
        return new java.io.FilterInputStream(input) {
            private boolean closed;
            private long count;
            @Override public int read() throws IOException {
                byte[] single = new byte[1];
                int n = read(single, 0, 1);
                return n < 0 ? -1 : single[0] & 255;
            }
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, bytes.length);
                if (closed) throw new IOException("sandbox output stream closed");
                if (Thread.currentThread().isInterrupted()) throw new IOException("sandbox output read cancelled");
                if (length == 0) return 0;
                int allowance = (int) Math.min(length, maximum - count == Long.MAX_VALUE ? Long.MAX_VALUE : maximum - count + 1);
                int read = in.read(bytes, offset, allowance);
                if (read < 0) { requireVersion(before, attributes(target, maximum)); requirePins(); return -1; }
                if (read > maximum - count) throw new IOException("sandbox output exceeded its byte limit");
                count += read;
                return read;
            }
            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                try { in.close(); }
                finally { requireVersion(before, attributes(target, maximum)); requirePins(); }
            }
        };
    }

    private static BasicFileAttributes attributes(Path path, long maximum) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.size() > maximum
                || !path.toRealPath().equals(path)) throw new IOException("sandbox output must be a bounded canonical regular file");
        try {
            if (((Number) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() != 1)
                throw new IOException("sandbox output cannot have hard-link aliases");
        } catch (UnsupportedOperationException ignored) { /* compatibility channel, no native authority */ }
        return attributes;
    }

    private static void requireVersion(BasicFileAttributes expected, BasicFileAttributes actual) throws IOException {
        if (!Objects.equals(expected.fileKey(), actual.fileKey()) || expected.size() != actual.size()
                || !expected.creationTime().equals(actual.creationTime())
                || !expected.lastModifiedTime().equals(actual.lastModifiedTime()))
            throw new IOException("sandbox output version changed");
    }
    private void requirePins() throws IOException {
        if (!pins.equals(pinChain(root))) throw new IOException("sandbox output directory identity changed");
    }
    private static List<DirectoryPin> pinChain(Path path) throws IOException {
        List<DirectoryPin> pins = new ArrayList<>();
        Path cursor = path.getRoot();
        pins.add(pin(cursor));
        for (Path part : cursor.relativize(path)) { cursor = cursor.resolve(part); pins.add(pin(cursor)); }
        return List.copyOf(pins);
    }
    private static DirectoryPin pin(Path directory) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || !directory.toRealPath().equals(directory))
            throw new IOException("sandbox output directory must be existing and non-linked");
        return new DirectoryPin(directory, attributes.fileKey(), attributes.creationTime());
    }
    private static void requireScope(SandboxExecutionRequest request) throws IOException {
        Long user = OwnerContext.currentUserId();
        if (user == null || !user.toString().equals(request.identity().ownerId())
                || !Objects.equals(OwnerContext.currentTenantId(), request.identity().tenantId())
                || !Objects.equals(WorkspaceContext.getSessionOverride(), request.identity().sessionId()))
            throw new IOException("sandbox output needs the exact authenticated tenant, owner and session");
    }
    private record DirectoryPin(Path path, Object key, java.nio.file.attribute.FileTime createdAt) { }
}
