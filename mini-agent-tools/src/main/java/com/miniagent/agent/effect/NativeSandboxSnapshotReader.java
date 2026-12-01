package com.miniagent.agent.effect;

import com.miniagent.agent.sandbox.artifact.SandboxBundleCodec;
import com.miniagent.agent.tool.ToolExecutionDeadline;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Linux descriptor-only workspace snapshot reader. Every byte comes from a held open file
 * descriptor; namespace and file identities are checked again before immutable entries escape.
 */
public final class NativeSandboxSnapshotReader {
    public static final long MAX_BUNDLE_BYTES = 64L * 1024 * 1024;
    public static final int MAX_FILES = 1024;
    public static final int MAX_DEPTH = 64;
    public static final int MAX_NODES = 8192;
    private static final int READ_BUFFER_BYTES = 16 * 1024;
    private static final long BUNDLE_HEADER_BYTES = 8L + Integer.BYTES;
    private static final long ENTRY_FIXED_BYTES = Integer.BYTES + Long.BYTES + 32L;
    private static final SandboxBundleCodec PORTABLE_PATH_VALIDATOR = new SandboxBundleCodec();
    private static final LinuxFdApi SYSTEM = JnaLinuxFdApi.system();

    private NativeSandboxSnapshotReader() { }

    /** True only when the Linux 64-bit native descriptor/statx implementation is available. */
    public static boolean available() { return SYSTEM.available(); }

    /**
     * Captures workspace-root-relative UTF-8 POSIX paths. The byte ceiling includes bundle framing,
     * the {@code workspace/} prefix and per-path metadata. Callers adding a reserved command file
     * must reserve its record overhead and file-count slot before invoking this method.
     */
    public static List<Entry> capture(Path canonicalRoot, long maxBytes, int maxFiles,
                                      Predicate<String> includeFile,
                                      Predicate<String> descendDirectory) throws IOException {
        return capture(canonicalRoot, maxBytes, maxFiles, includeFile, descendDirectory, SYSTEM);
    }

    /** Package-level native boundary injection for deterministic race tests. */
    static List<Entry> capture(Path canonicalRoot, long maxBytes, int maxFiles,
                               Predicate<String> includeFile, Predicate<String> descendDirectory,
                               LinuxFdApi api) throws IOException {
        Objects.requireNonNull(api, "descriptor API is required");
        Objects.requireNonNull(includeFile, "file inclusion predicate is required");
        Objects.requireNonNull(descendDirectory, "directory traversal predicate is required");
        if (!api.available()) throw new LinuxFdApi.Failure("NATIVE_FILE_OBSERVER_UNAVAILABLE");
        if (canonicalRoot == null || !canonicalRoot.isAbsolute() || !canonicalRoot.equals(canonicalRoot.normalize())
                || canonicalRoot.getRoot() == null)
            throw new LinuxFdApi.Failure("WORKSPACE_ROOT_NOT_CANONICAL");
        if (maxBytes <= 0 || maxBytes > MAX_BUNDLE_BYTES || maxFiles <= 0 || maxFiles > MAX_FILES)
            throw new IllegalArgumentException("sandbox snapshot bounds are invalid");

        try (Descriptors descriptors = new Descriptors(api)) {
            Snapshot snapshot = new Snapshot(api, descriptors, maxBytes, maxFiles, includeFile, descendDirectory);
            if (maxBytes < BUNDLE_HEADER_BYTES) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_BUNDLE_LIMIT");
            snapshot.openRoot(canonicalRoot);
            snapshot.walk();
            snapshot.finalVerify();
            return List.copyOf(snapshot.entries);
        }
    }

    /** Immutable snapshot entry. Byte input and output are defensively copied. */
    public record Entry(String relativePath, byte[] bytes) {
        public Entry {
            if (relativePath == null || bytes == null) throw new IllegalArgumentException("snapshot entry is incomplete");
            bytes = bytes.clone();
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    private static final class Snapshot {
        private final LinuxFdApi api;
        private final Descriptors descriptors;
        private final long maxBytes;
        private final int maxFiles;
        private final Predicate<String> includeFile;
        private final Predicate<String> descendDirectory;
        private final List<Directory> directories = new ArrayList<>();
        private final List<File> files = new ArrayList<>();
        private final List<Entry> entries = new ArrayList<>();
        private final Set<String> paths = new HashSet<>();
        private final Set<String> objectIds = new HashSet<>();
        private long wireBytes = BUNDLE_HEADER_BYTES;
        private int visitedNodes;
        private int directoryCount;
        private long rootMountId;

        private Snapshot(LinuxFdApi api, Descriptors descriptors, long maxBytes, int maxFiles,
                         Predicate<String> includeFile, Predicate<String> descendDirectory) {
            this.api = api;
            this.descriptors = descriptors;
            this.maxBytes = maxBytes;
            this.maxFiles = maxFiles;
            this.includeFile = includeFile;
            this.descendDirectory = descendDirectory;
        }

        private void openRoot(Path root) throws IOException {
            Directory current = openDirectory(LinuxFdApi.AT_FDCWD, "/", null);
            for (Path component : root) {
                checkWork();
                String name = component.toString();
                validateSegment(name);
                current = openDirectory(current.fd(), name, current);
            }
            rootMountId = current.metadata().mountId();
            rootDirectory = current;
        }

        private Directory rootDirectory;

        private void walk() throws IOException {
            walkDirectory(rootDirectory, "", 0);
        }

        private void walkDirectory(Directory directory, String relativeDirectory, int depth) throws IOException {
            checkWork();
            if (depth > MAX_DEPTH) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_DEPTH_EXCEEDED");
            List<String> beforeNames = list(directory.fd());
            visitedNodes = (int) checkedAdd(visitedNodes, beforeNames.size(), "SANDBOX_SNAPSHOT_NODE_LIMIT");
            if (visitedNodes > MAX_NODES) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NODE_LIMIT");
            for (String name : beforeNames) {
                checkWork();
                validateSegment(name);
                String relative = relativeDirectory.isEmpty() ? name : relativeDirectory + "/" + name;
                int pathDepth = relative.split("/", -1).length + 1; // include the workspace/ bundle root
                if (pathDepth > MAX_DEPTH) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_DEPTH_EXCEEDED");
                inspectChild(directory, name, relative, depth + 1);
            }
            List<String> afterNames = list(directory.fd());
            if (!beforeNames.equals(afterNames)) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_DIRECTORY_CHANGED");
            requireHeldDirectory(directory);
        }

        private void inspectChild(Directory parent, String name, String relative, int depth) throws IOException {
            // O_PATH inspects an entry without activating a device, FIFO, or symlink target.
            int probe = descriptors.open(parent.fd(), name, LinuxFdApi.INSPECT_FLAGS);
            LinuxFdApi.Metadata first = api.stat(probe);
            requireSameMount(first);
            if (first.directory()) {
                int fd = descriptors.open(parent.fd(), name, LinuxFdApi.DIRECTORY_FLAGS);
                LinuxFdApi.Metadata metadata = api.stat(fd);
                if (!first.sameVersion(metadata) || !metadata.directory())
                    throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_DIRECTORY_REBOUND");
                descriptors.close(probe);
                Directory directory = new Directory(fd, parent.fd(), name, metadata, relative, false);
                directories.add(directory);
                if (directories.size() > MAX_NODES) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NODE_LIMIT");
                if (descendDirectory.test(relative)) walkDirectory(directory, relative, depth);
                return;
            }
            if (!first.regularFile()) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NON_REGULAR_NODE");
            if (first.linkCount() != 1) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_HARDLINK_UNSAFE");
            if (first.size() < 0) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_LIMIT");
            if (!includeFile.test(relative)) {
                descriptors.close(probe);
                return;
            }
            if (first.size() > maxBytes) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_LIMIT");
            String bundlePath = "workspace/" + relative;
            validateBundlePath(bundlePath);
            if (!paths.add(bundlePath)) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_PATH_COLLISION");
            if (files.size() >= maxFiles || entries.size() >= maxFiles)
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_LIMIT");
            String objectId = first.objectIdentity();
            if (!objectIds.add(objectId)) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_HARDLINK_UNSAFE");
            long required = ENTRY_FIXED_BYTES + utf8Length(bundlePath) + first.size();
            if (required > maxBytes - wireBytes) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_BUNDLE_LIMIT");
            int fd = descriptors.open(parent.fd(), name, LinuxFdApi.FILE_FLAGS);
            LinuxFdApi.Metadata opened = api.stat(fd);
            if (!first.sameVersion(opened) || !opened.regularFile() || opened.linkCount() != 1)
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_REBOUND");
            descriptors.close(probe);
            CapturedFile captured = readTwice(fd, first);
            files.add(new File(parent.fd(), name, fd, first, captured.digest(), captured.bytes(), relative));
            addEntry(relative, bundlePath, captured.bytes());
        }

        private Directory openDirectory(int parentFd, String name, Directory parent) throws IOException {
            if (directoryCount++ >= MAX_NODES) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NODE_LIMIT");
            int fd = descriptors.open(parentFd, name, LinuxFdApi.DIRECTORY_FLAGS);
            LinuxFdApi.Metadata metadata = api.stat(fd);
            if (!metadata.directory()) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NOT_DIRECTORY");
            Directory directory = new Directory(fd, parentFd, name, metadata, "", true);
            directories.add(directory);
            return directory;
        }

        private CapturedFile readTwice(int fd, LinuxFdApi.Metadata expected) throws IOException {
            byte[] firstBytes = readBytes(fd, expected.size());
            LinuxFdApi.Metadata afterFirst = api.stat(fd);
            if (!expected.sameVersion(afterFirst)) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
            String firstDigest = digest(firstBytes);
            api.rewind(fd);
            String secondDigest = digestStream(fd, expected.size());
            LinuxFdApi.Metadata afterSecond = api.stat(fd);
            if (!expected.sameVersion(afterSecond) || !firstDigest.equals(secondDigest))
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
            return new CapturedFile(firstDigest, firstBytes);
        }

        private byte[] readBytes(int fd, long expectedSize) throws IOException {
            if (expectedSize > maxBytes || expectedSize > Integer.MAX_VALUE)
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_LIMIT");
            api.rewind(fd);
            ByteArrayOutputStream output = new ByteArrayOutputStream((int) Math.min(expectedSize, READ_BUFFER_BYTES));
            byte[] buffer = new byte[READ_BUFFER_BYTES];
            long total = 0;
            while (true) {
                checkWork();
                int count = api.read(fd, buffer);
                if (count == 0) break;
                if (count < 0 || count > buffer.length) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_READ_SIZE_INVALID");
                total = checkedAdd(total, count, "SANDBOX_SNAPSHOT_FILE_LIMIT");
                if (total > expectedSize || total > maxBytes) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
                output.write(buffer, 0, count);
            }
            if (total != expectedSize) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
            return output.toByteArray();
        }

        private String digestStream(int fd, long expectedSize) throws IOException {
            MessageDigest digest = sha256();
            byte[] buffer = new byte[READ_BUFFER_BYTES];
            long total = 0;
            while (true) {
                checkWork();
                int count = api.read(fd, buffer);
                if (count == 0) break;
                if (count < 0 || count > buffer.length) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_READ_SIZE_INVALID");
                total = checkedAdd(total, count, "SANDBOX_SNAPSHOT_FILE_LIMIT");
                if (total > expectedSize || total > maxBytes) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
                digest.update(buffer, 0, count);
            }
            if (total != expectedSize) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
            return java.util.HexFormat.of().formatHex(digest.digest());
        }

        private List<String> list(int fd) throws IOException {
            checkWork();
            api.rewind(fd);
            List<String> names = api.list(fd, MAX_NODES);
            if (names == null || names.size() > MAX_NODES)
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NODE_LIMIT");
            List<String> sorted = new ArrayList<>(names);
            for (String name : sorted) {
                checkWork();
                validateSegment(name);
            }
            sorted.sort(Comparator.naturalOrder());
            for (int index = 1; index < sorted.size(); index++)
                if (sorted.get(index - 1).equals(sorted.get(index)))
                    throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_DUPLICATE_NAME");
            return List.copyOf(sorted);
        }

        private void addEntry(String relativePath, String bundlePath, byte[] content) throws IOException {
            long pathLength = utf8Length(bundlePath);
            long next = checkedAdd(wireBytes, ENTRY_FIXED_BYTES + pathLength + content.length,
                    "SANDBOX_SNAPSHOT_SIZE_OVERFLOW");
            if (next > maxBytes) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_BUNDLE_LIMIT");
            wireBytes = next;
            entries.add(new Entry(relativePath, content));
        }

        private void finalVerify() throws IOException {
            // Validate cross-file and parent-path case-folding collisions as the eventual CAS codec does.
            if (!entries.isEmpty()) {
                try {
                    PORTABLE_PATH_VALIDATOR.encode(entries.stream().map(entry ->
                            new SandboxBundleCodec.Entry("workspace/" + entry.relativePath(), new byte[0])).toList());
                } catch (IllegalArgumentException invalid) {
                    throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_PATH_COLLISION");
                }
            }
            for (File file : files) {
                checkWork();
                LinuxFdApi.Metadata held = api.stat(file.fd());
                if (!file.metadata().sameVersion(held) || held.linkCount() != 1)
                    throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
                api.rewind(file.fd());
                String finalDigest = digestStream(file.fd(), file.metadata().size());
                LinuxFdApi.Metadata afterRead = api.stat(file.fd());
                if (!file.metadata().sameVersion(afterRead) || !file.digest().equals(finalDigest))
                    throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
            }
            for (Directory directory : directories) {
                checkWork();
                requireHeldDirectory(directory);
                int rebound = descriptors.open(directory.parentFd(), directory.name(), LinuxFdApi.DIRECTORY_FLAGS);
                try {
                    LinuxFdApi.Metadata metadata = api.stat(rebound);
                    if (!directory.metadata().sameVersion(metadata))
                        throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_DIRECTORY_REBOUND");
                } finally { descriptors.close(rebound); }
            }
            for (File file : files) {
                checkWork();
                int rebound = descriptors.open(file.parentFd(), file.name(), LinuxFdApi.FILE_FLAGS);
                try {
                    LinuxFdApi.Metadata metadata = api.stat(rebound);
                    if (!file.metadata().sameVersion(metadata) || metadata.linkCount() != 1)
                        throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_REBOUND");
                } finally { descriptors.close(rebound); }
            }
            // Detect mutation or rebinding while the namespace-wide verification was in progress.
            for (File file : files) {
                checkWork();
                if (!file.metadata().sameVersion(api.stat(file.fd())))
                    throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_FILE_CHANGED");
            }
            for (Directory directory : directories) {
                checkWork();
                requireHeldDirectory(directory);
            }
        }

        private void requireHeldDirectory(Directory directory) throws IOException {
            LinuxFdApi.Metadata current = api.stat(directory.fd());
            if (!directory.metadata().sameVersion(current))
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_DIRECTORY_CHANGED");
            if (!directory.rootChain() && current.mountId() != rootMountId)
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_MOUNT_CHANGED");
        }

        private void requireSameMount(LinuxFdApi.Metadata metadata) throws IOException {
            if (rootDirectory != null && metadata.mountId() != rootMountId)
                throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_MOUNT_CHANGED");
        }

        private void checkWork() throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("sandbox snapshot interrupted");
            ToolExecutionDeadline.Deadline deadline = ToolExecutionDeadline.current();
            if (deadline != null) deadline.timeoutMillis(0);
        }
    }

    private record Directory(int fd, int parentFd, String name, LinuxFdApi.Metadata metadata,
                             String relativePath, boolean rootChain) { }
    private record File(int parentFd, String name, int fd, LinuxFdApi.Metadata metadata,
                        String digest, byte[] bytes, String relativePath) { }
    private record CapturedFile(String digest, byte[] bytes) { }

    private static final class Descriptors implements AutoCloseable {
        private final LinuxFdApi api;
        private final List<Integer> open = new ArrayList<>();
        private Descriptors(LinuxFdApi api) { this.api = api; }
        int open(int parent, String name, int flags) throws IOException {
            int fd = api.openAt(parent, name, flags);
            if (fd < 0) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_OPEN_FAILED");
            open.add(fd);
            return fd;
        }
        void close(int fd) throws IOException {
            if (!open.remove(Integer.valueOf(fd))) throw new IllegalStateException("snapshot descriptor is not owned");
            api.close(fd);
        }
        @Override public void close() throws IOException {
            IOException first = null;
            for (int index = open.size() - 1; index >= 0; index--) {
                try { api.close(open.get(index)); }
                catch (IOException failure) {
                    if (first == null) first = failure;
                    else first.addSuppressed(failure);
                }
            }
            open.clear();
            if (first != null) throw first;
        }
    }

    private static void validateSegment(String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/")
                || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0 || !java.text.Normalizer.isNormalized(name, java.text.Normalizer.Form.NFC))
            throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NAME_INVALID");
        if (utf8Length(name) > 255) throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NAME_INVALID");
        try { PORTABLE_PATH_VALIDATOR.encode(List.of(new SandboxBundleCodec.Entry("workspace/" + name, new byte[0]))); }
        catch (IllegalArgumentException | IOException invalid) { throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NAME_INVALID"); }
    }

    private static void validateBundlePath(String path) throws IOException {
        try { PORTABLE_PATH_VALIDATOR.encode(List.of(new SandboxBundleCodec.Entry(path, new byte[0]))); }
        catch (IllegalArgumentException | IOException invalid) { throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NAME_INVALID"); }
    }

    private static long utf8Length(String value) throws IOException {
        try { return StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value)).remaining(); }
        catch (CharacterCodingException invalid) { throw new LinuxFdApi.Failure("SANDBOX_SNAPSHOT_NAME_INVALID"); }
    }

    private static long checkedAdd(long left, long right, String code) throws IOException {
        try { return Math.addExact(left, right); }
        catch (ArithmeticException overflow) { throw new LinuxFdApi.Failure(code); }
    }

    private static String digest(byte[] bytes) throws IOException {
        return java.util.HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 is unavailable", impossible); }
    }
}
