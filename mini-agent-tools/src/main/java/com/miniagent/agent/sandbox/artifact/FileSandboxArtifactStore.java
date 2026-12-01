package com.miniagent.agent.sandbox.artifact;

import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.sandbox.spi.SandboxCanonicalizer;
import com.miniagent.common.io.AtomicFiles;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Bounded content-addressed storage under an existing, operator-protected root.
 *
 * <p>This class is deliberately not a Spring bean or production provider. Its
 * Java pathname checks do not provide native handle fencing, owner authorization,
 * crash-durable publication, or protection against a privileged host writer.
 * Root ACLs must exclude candidate processes and other untrusted identities.</p>
 */
public final class FileSandboxArtifactStore {
    private static final String SUFFIX = ".bundle";
    private final Path root;
    private final SandboxBundleCodec codec;
    private final List<DirectoryPin> directoryPins;

    /** The root is deployment configuration, never a task-supplied workspace path. */
    public FileSandboxArtifactStore(Path existingRoot) throws IOException {
        this(existingRoot, new SandboxBundleCodec());
    }

    public FileSandboxArtifactStore(Path existingRoot, SandboxBundleCodec codec) throws IOException {
        if (existingRoot == null || !existingRoot.isAbsolute())
            throw new IllegalArgumentException("artifact root must be an existing absolute deployment path");
        this.root = existingRoot.normalize();
        if (!this.root.equals(existingRoot)) throw new IOException("artifact root must already be normalized");
        this.codec = Objects.requireNonNull(codec, "bundle codec is required");
        this.directoryPins = pinDirectoryChain(this.root);
        requireProtectedPosixRoot(this.root);
    }

    /** Publishes canonical input bytes by their full digest; no caller filename is used. */
    public SandboxInputArtifact putInput(List<SandboxBundleCodec.Entry> entries) throws IOException {
        byte[] encoded = codec.encode(entries);
        SandboxInputArtifact artifact = codec.validate(new ByteArrayInputStream(encoded));
        requireUnchangedDirectories();
        Path target = pathFor(artifact);
        try {
            AtomicFiles.writeNewExistingParent(target, output -> {
                requireUnchangedDirectories();
                output.write(encoded);
                requireUnchangedDirectories();
            });
        } catch (FileAlreadyExistsException alreadyPresent) {
            // Reuse only identical, fully revalidated content. Never repair or overwrite.
            try (InputStream ignored = openVerified(artifact)) { return artifact; }
        } catch (IOException | RuntimeException publicationFailure) {
            throw new IOException("ARTIFACT_OUTCOME_UNKNOWN: publication was not confirmed; reconcile the same digest", publicationFailure);
        }
        try (InputStream ignored = openVerified(artifact)) {
            return artifact;
        } catch (IOException unconfirmed) {
            throw new IOException("ARTIFACT_OUTCOME_UNKNOWN: published artifact could not be confirmed", unconfirmed);
        }
    }

    /**
     * Returns a frozen in-memory stream only after bounded reading and full
     * revalidation. Later host pathname replacement cannot change returned bytes.
     * The artifact ID is never interpreted as a local path or authorization grant.
     */
    public InputStream openVerified(SandboxInputArtifact artifact) throws IOException {
        if (artifact == null) throw new IllegalArgumentException("artifact reference is required");
        if (artifact.byteCount() > codec.maximumBundleBytes()) throw new IOException("artifact reference exceeds its byte limit");
        requireUnchangedDirectories();
        Path target = pathFor(artifact);
        BasicFileAttributes before = requireRegularFile(target);
        if (before.size() != artifact.byteCount()) throw new IOException("artifact byte count does not match its reference");
        byte[] bytes;
        try (InputStream input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(Math.toIntExact(codec.maximumBundleBytes() + 1));
        }
        BasicFileAttributes after = requireRegularFile(target);
        requireUnchangedDirectories();
        if (bytes.length > codec.maximumBundleBytes() || bytes.length != artifact.byteCount()
                || !sameVersion(before, after)) throw new IOException("artifact changed while being read");
        SandboxInputArtifact actual = codec.validate(new ByteArrayInputStream(bytes));
        if (!actual.sha256().equals(artifact.sha256()) || actual.byteCount() != artifact.byteCount()
                || actual.fileCount() != artifact.fileCount()) throw new IOException("artifact content does not match its reference");
        return new ByteArrayInputStream(bytes);
    }

    /** Opens an owner-scoped receipt blob after bounded size and content-address verification. */
    String putReceiptBlob(byte[] content, long maximumBytes) throws IOException {
        if (content == null || maximumBytes <= 0 || maximumBytes > SandboxBundleCodec.DEFAULT_MAX_BUNDLE_BYTES
                || content.length > maximumBytes) throw new IOException("sandbox output exceeds its byte limit");
        byte[] frozen = content.clone();
        String digest = SandboxCanonicalizer.sha256(frozen);
        requireUnchangedDirectories();
        Path target = root.resolve(digest + ".blob");
        try {
            AtomicFiles.writeNewExistingParent(target, output -> {
                requireUnchangedDirectories(); output.write(frozen); requireUnchangedDirectories();
            });
        } catch (FileAlreadyExistsException existing) {
            // A content address is reusable only after re-reading the exact bytes.
        }
        try (InputStream verified = openReceiptBlob(digest, maximumBytes)) {
            if (!java.util.Arrays.equals(frozen, verified.readAllBytes()))
                throw new IOException("sandbox output publication differs");
        }
        return digest;
    }

    InputStream openReceiptBlob(String sha256, long maximumBytes) throws IOException {
        if (sha256 == null || !sha256.matches("[a-f0-9]{64}") || maximumBytes <= 0
                || maximumBytes > SandboxBundleCodec.DEFAULT_MAX_BUNDLE_BYTES)
            throw new IOException("sandbox output reference is invalid");
        requireUnchangedDirectories();
        Path target = root.resolve(sha256 + ".blob");
        BasicFileAttributes before = requireRegularFile(target);
        if (before.size() > maximumBytes) throw new IOException("sandbox output exceeds its byte limit");
        byte[] bytes;
        try (InputStream input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(Math.toIntExact(maximumBytes + 1));
        }
        BasicFileAttributes after = requireRegularFile(target);
        requireUnchangedDirectories();
        if (bytes.length > maximumBytes || !sameVersion(before, after)
                || !SandboxCanonicalizer.sha256(bytes).equals(sha256))
            throw new IOException("sandbox output blob differs from its digest or changed while opening");
        return new ByteArrayInputStream(bytes);
    }

    private Path pathFor(SandboxInputArtifact artifact) throws IOException {
        // SandboxInputArtifact validates lowercase full SHA-256. Validate again at
        // the path boundary; artifactId is deliberately neither resolved nor split.
        if (artifact.sha256() == null || !artifact.sha256().matches("[a-f0-9]{64}"))
            throw new IOException("artifact digest is invalid");
        Path target = root.resolve(artifact.sha256() + SUFFIX);
        if (!target.getParent().equals(root)) throw new IOException("artifact target is outside its configured root");
        return target;
    }

    private void requireUnchangedDirectories() throws IOException {
        for (DirectoryPin pin : directoryPins) {
            BasicFileAttributes current = requireCanonicalDirectory(pin.path());
            if (!Objects.equals(pin.fileKey(), current.fileKey()) || !pin.createdAt().equals(current.creationTime()))
                throw new IOException("artifact root or an ancestor changed");
        }
        requireProtectedPosixRoot(root);
    }

    private static List<DirectoryPin> pinDirectoryChain(Path directory) throws IOException {
        List<Path> paths = new ArrayList<>();
        for (Path current = directory; current != null; current = current.getParent()) paths.add(current);
        java.util.Collections.reverse(paths);
        List<DirectoryPin> pins = new ArrayList<>(paths.size());
        for (Path path : paths) {
            BasicFileAttributes attributes = requireCanonicalDirectory(path);
            pins.add(new DirectoryPin(path, attributes.fileKey(), attributes.creationTime()));
        }
        return List.copyOf(pins);
    }

    private static BasicFileAttributes requireCanonicalDirectory(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || attributes.isOther()
                || !path.toRealPath().equals(path)) throw new IOException("artifact directory must be a canonical non-link directory");
        return attributes;
    }

    private static BasicFileAttributes requireRegularFile(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()
                || !path.toRealPath().equals(path)) throw new IOException("artifact must be a canonical regular file");
        return attributes;
    }

    private static void requireProtectedPosixRoot(Path path) throws IOException {
        if (!Files.getFileStore(path).supportsFileAttributeView("posix")) return;
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (permissions.stream().anyMatch(permission -> switch (permission) {
            case GROUP_READ, GROUP_WRITE, GROUP_EXECUTE, OTHERS_READ, OTHERS_WRITE, OTHERS_EXECUTE -> true;
            default -> false;
        })) throw new IOException("artifact root must be private to the service identity");
    }

    private static boolean sameVersion(BasicFileAttributes before, BasicFileAttributes after) {
        return before.size() == after.size() && Objects.equals(before.fileKey(), after.fileKey())
                && before.creationTime().equals(after.creationTime()) && before.lastModifiedTime().equals(after.lastModifiedTime());
    }

    private record DirectoryPin(Path path, Object fileKey, FileTime createdAt) { }
}
