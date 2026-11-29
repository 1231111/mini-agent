package com.miniagent.agent.sandbox;

import com.miniagent.agent.tool.PathGuard;
import com.miniagent.common.context.OwnerContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounded copy of one authenticated owner's workspace; links, credentials and host mounts are not inputs. */
public final class WorkspaceSandbox implements AutoCloseable {
    private static final Set<String> OMIT_DIRS = Set.of(".git", ".ssh", ".aws", ".azure", ".kube", ".docker", ".gnupg", ".codex");
    private final Path staging;
    private final Path runRoot;
    private final Snapshot source;
    private final String stagingHash;
    private WorkspaceSandbox(Path staging, Path runRoot, Snapshot source, String stagingHash) {
        this.staging = staging; this.runRoot = runRoot; this.source = source; this.stagingHash = stagingHash;
    }
    public Path staging() { return staging; }
    public Snapshot source() { return source; }
    public String stagingHash() { return stagingHash; }
    public Path runRoot() { return runRoot; }
    public Path controlDirectory() { return runRoot.resolve("control"); }
    public void writeControlScripts(String command) throws IOException {
        Path control = SandboxFilesystemPermissions.createOwnerOnlyDirectory(controlDirectory());
        setPermissions(control, true, false);
        Path entry = control.resolve("entrypoint.sh"), script = control.resolve("command.sh");
        Files.writeString(entry, "mkdir -p /tmp/home || exit 125\ncp -R /input/. /workspace/ || exit 125\nexec /bin/sh /control/command.sh\n");
        Files.writeString(script, command + "\n");
        setPermissions(entry, false, false); setPermissions(script, false, false);
    }
    public record Snapshot(long ownerId, String sessionId, String workspace, String sha256,
                           long bytes, int files, List<String> omittedPaths) { }
    private record FileEntry(Path source, String relative, long bytes, String sha256) { }
    private record Scan(Snapshot snapshot, List<FileEntry> files) { }

    public static Snapshot snapshotCurrent(long owner, String session, Path workspace, SandboxProperties properties) throws IOException {
        return scan(owner, session, workspace, properties).snapshot();
    }

    public static WorkspaceSandbox prepare(long owner, String session, Path workspace, SandboxProperties properties) throws IOException {
        return prepare(owner, session, workspace, properties, UUID.randomUUID().toString());
    }
    public static WorkspaceSandbox prepare(long owner, String session, Path workspace, SandboxProperties properties, String executionId) throws IOException {
        if (!executionId.matches("[a-f0-9-]{36}")) throw new SecurityException("invalid sandbox execution id");
        Scan before = scan(owner, session, workspace, properties);
        Path data = dataRoot();
        Path base = data.resolve("sandbox-staging");
        SandboxFilesystemPermissions.ensureOwnerOnlyDirectory(base);
        if (!base.equals(base.toRealPath())) throw new SecurityException("sandbox staging cannot be a symlink or junction");
        Path runRoot = SandboxFilesystemPermissions.createOwnerOnlyDirectory(base.resolve("run-" + executionId));
        Path staging = SandboxFilesystemPermissions.createOwnerOnlyDirectory(runRoot.resolve("input"));
        boolean complete = false;
        try {
            // POSIX worker reads the mounted input; the Windows ACL stays private to the
            // authenticated service owner; any future isolated backend must consume this private copy.
            setPermissions(staging, true, false);
            for (FileEntry file : before.files()) {
                checkInterrupted();
                Path target = staging.resolve(file.relative()).normalize();
                if (!target.startsWith(staging)) throw new SecurityException("invalid staging path");
                Files.createDirectories(target.getParent());
                Path cursor = target.getParent();
                while (cursor.startsWith(staging)) { setPermissions(cursor, true, false); if (cursor.equals(staging)) break; cursor = cursor.getParent(); }
                SandboxFileLinks.requireSingleLink(file.source());
                Files.copy(file.source(), target, LinkOption.NOFOLLOW_LINKS);
                if (!hashFile(target, properties.getMaxInputBytes()).equals(file.sha256()))
                    throw new IOException("workspace changed while copying; collect a fresh snapshot");
                setPermissions(target, false, Files.isExecutable(file.source()));
            }
            Snapshot after = snapshotCurrent(owner, session, workspace, properties);
            if (!before.snapshot().sha256().equals(after.sha256())) throw new IOException("workspace changed while staging");
            String stagedHash = hashManifest(before.files().stream().map(file -> {
                try { return new FileEntry(staging.resolve(file.relative()), file.relative(), Files.size(staging.resolve(file.relative())),
                        hashFile(staging.resolve(file.relative()), properties.getMaxInputBytes())); }
                catch (IOException failed) { throw new java.io.UncheckedIOException(failed); }
            }).toList());
            if (!before.snapshot().sha256().equals(stagedHash)) throw new IOException("staging snapshot mismatch");
            complete = true;
            return new WorkspaceSandbox(staging, runRoot, before.snapshot(), stagedHash);
        } finally { if (!complete) deleteTree(runRoot); }
    }

    private static Scan scan(long owner, String session, Path workspace, SandboxProperties properties) throws IOException {
        if (owner <= 0 || !Objects.equals(OwnerContext.currentUserId(), owner)) throw new SecurityException("sandbox requires the current authenticated owner");
        if (session == null || !session.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,199}")) throw new SecurityException("sandbox requires a bound session");
        Path data = dataRoot();
        Path ownerRoot = data.resolve("workspace").resolve(Long.toString(owner));
        if (!Files.isDirectory(ownerRoot) || !ownerRoot.equals(ownerRoot.toRealPath()))
            throw new SecurityException("owner workspace is absent or linked");
        Path root = workspace.toAbsolutePath().normalize();
        if (root.toString().length() > 1000 || !Files.isDirectory(root) || !root.equals(root.toRealPath()) || !root.startsWith(ownerRoot))
            throw new SecurityException("sandbox workspace must stay inside the current owner's real workspace");
        List<FileEntry> files = new ArrayList<>();
        List<String> omitted = new ArrayList<>();
        long[] total = {0};
        int[] entries = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                checkInterrupted();
                if (++entries[0] > properties.getMaxInputFiles() * 2L) throw new IOException("workspace entry count exceeds sandbox limit");
                if (!dir.equals(root) && OMIT_DIRS.contains(dir.getFileName().toString().toLowerCase(Locale.ROOT))) {
                    if (omitted.size() < 128) omitted.add(root.relativize(dir).toString().replace('\\', '/') + "/");
                    return FileVisitResult.SKIP_SUBTREE;
                }
                requirePlainPath(dir, root);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                checkInterrupted();
                if (++entries[0] > properties.getMaxInputFiles() * 2L) throw new IOException("workspace entry count exceeds sandbox limit");
                requirePlainPath(file, root);
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (!PathGuard.isAllowed(file) || isSensitiveName(file.getFileName().toString())) {
                    if (omitted.size() < 128) omitted.add(relative);
                    return FileVisitResult.CONTINUE;
                }
                if (!attrs.isRegularFile()) throw new SecurityException("sandbox inputs must be regular files");
                SandboxFileLinks.requireSingleLink(file);
                total[0] += attrs.size();
                if (files.size() >= properties.getMaxInputFiles() || total[0] > properties.getMaxInputBytes())
                    throw new IOException("workspace input exceeds sandbox file/byte limit");
                files.add(new FileEntry(file, relative, attrs.size(), hashFile(file, properties.getMaxInputBytes())));
                return FileVisitResult.CONTINUE;
            }
        });
        files.sort(Comparator.comparing(FileEntry::relative));
        return new Scan(new Snapshot(owner, session, root.toString(), hashManifest(files), total[0], files.size(), List.copyOf(omitted)), List.copyOf(files));
    }

    private static boolean isSensitiveName(String value) {
        String name = value.toLowerCase(Locale.ROOT);
        return name.equals(".env") || name.startsWith(".env.") || name.equals(".npmrc") || name.equals(".netrc")
                || name.equals(".pypirc") || name.equals("settings.xml") || name.endsWith(".pem") || name.endsWith(".key")
                || name.endsWith(".p12") || name.endsWith(".pfx") || name.endsWith(".jks") || name.endsWith(".keystore");
    }
    private static Path dataRoot() throws IOException {
        String configured = System.getProperty("miniagent.data.dir", "");
        if (configured.isBlank()) throw new SecurityException("sandbox requires an explicit application data directory");
        Path data = Path.of(configured).toAbsolutePath().normalize();
        if (!Files.isDirectory(data) || !data.equals(data.toRealPath())) throw new SecurityException("sandbox data root is absent or linked");
        return data;
    }
    private static void requirePlainPath(Path path, Path root) throws IOException {
        if (Files.isSymbolicLink(path) || !path.toAbsolutePath().normalize().equals(path.toRealPath()) || !path.toRealPath().startsWith(root))
            throw new SecurityException("sandbox rejects symbolic links, junctions and paths outside the workspace");
    }
    private static String hashManifest(List<FileEntry> entries) {
        StringBuilder manifest = new StringBuilder("sandbox-input-v1\n");
        for (FileEntry file : entries) manifest.append(file.relative().length()).append(':').append(file.relative())
                .append(':').append(file.bytes()).append(':').append(file.sha256()).append('\n');
        return sha256(manifest.toString());
    }
    static String hashFile(Path file, long maxBytes) throws IOException {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            long count = 0;
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[8192]; int n;
                while ((n = input.read(buffer)) >= 0) {
                    checkInterrupted(); count += n;
                    if (count > maxBytes) throw new IOException("sandbox input grew beyond its byte limit");
                    hash.update(buffer, 0, n);
                }
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    public static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
    private static void checkInterrupted() throws java.io.InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("sandbox preparation cancelled");
    }
    private static void setPermissions(Path path, boolean directory, boolean executable) throws IOException {
        try { Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(directory || executable ? "rwxr-xr-x" : "rw-r--r--")); }
        catch (UnsupportedOperationException windows) { /* Platform staging remains private; execution is disabled. */ }
    }
    @Override public void close() throws IOException { deleteTree(runRoot); }
    static void deleteTree(Path root) throws IOException {
        if (root == null || !root.getFileName().toString().startsWith("run-")) throw new SecurityException("invalid sandbox staging cleanup target");
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException { Files.delete(file); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException { if (failure != null) throw failure; Files.delete(dir); return FileVisitResult.CONTINUE; }
        });
    }
}
