package com.miniagent.agent.effect;

import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Owns every directory/file descriptor until all descriptor and namespace checks finish. */
final class LinuxFileObservationBackend {
    static final String ID = "linux-statx-openat-v1";
    private static final int MAX_DIRECTORY_DEPTH = 256;
    private final LinuxFdApi api;

    LinuxFileObservationBackend(LinuxFdApi api) { this.api = java.util.Objects.requireNonNull(api, "api"); }
    boolean available() { return api.available(); }

    String pin(String owner, Path root) throws IOException {
        requireAvailable();
        try (Descriptors descriptors = new Descriptors()) {
            List<Directory> chain = openRootChain(root, descriptors);
            revalidateDirectories(chain, descriptors);
            return rootIdentity(owner, root, chain.getLast().metadata());
        }
    }

    Captured capture(EffectContract contract, long maxBytes) throws IOException {
        requireAvailable();
        try (Descriptors descriptors = new Descriptors()) {
            List<Directory> chain = openRootChain(contract.workspace().root(), descriptors);
            LinuxFdApi.Metadata root = chain.getLast().metadata();
            if (!rootIdentity(contract.workspace().ownerId(), contract.workspace().root(), root)
                    .equals(contract.workspace().rootIdentity())) throw new LinuxFdApi.Failure("WORKSPACE_ROOT_CHANGED");
            String[] segments = contract.relativeTarget().split("/");
            for (int index = 0; index < segments.length - 1; index++) {
                chain.add(openDirectory(chain.getLast().fd(), segments[index], descriptors));
            }
            Directory parent = chain.getLast();
            String name = segments[segments.length - 1];
            int file;
            try {
                file = descriptors.open(parent.fd(), name, LinuxFdApi.FILE_FLAGS);
            } catch (LinuxFdApi.Failure failure) {
                if (!failure.missing()) throw failure;
                // ENOENT is an observed absence, not evidence that an earlier action
                // was never dispatched. The classifier never treats it as retry authority.
                revalidateDirectories(chain, descriptors);
                requireStillAbsent(parent.fd(), name, descriptors);
                revalidateDirectories(chain, descriptors);
                return new Captured(false, "", 0, 0, "", pathIdentity(chain));
            }
            LinuxFdApi.Metadata before = regularMetadata(file, maxBytes);
            String firstHash = hash(file, maxBytes, before.size());
            LinuxFdApi.Metadata between = regularMetadata(file, maxBytes);
            if (!before.sameVersion(between)) throw new LinuxFdApi.Failure("TARGET_CHANGED_DURING_OBSERVATION");
            String secondHash = hash(file, maxBytes, before.size());
            LinuxFdApi.Metadata after = regularMetadata(file, maxBytes);
            if (!before.sameVersion(after) || !firstHash.equals(secondHash))
                throw new LinuxFdApi.Failure("TARGET_CHANGED_DURING_OBSERVATION");

            revalidateDirectories(chain, descriptors);
            int rebound = descriptors.open(parent.fd(), name, LinuxFdApi.FILE_FLAGS);
            try {
                LinuxFdApi.Metadata boundNow = regularMetadata(rebound, maxBytes);
                if (!before.sameVersion(boundNow)) throw new LinuxFdApi.Failure("TARGET_PATH_REBOUND");
            } finally { descriptors.close(rebound); }
            if (!before.sameVersion(regularMetadata(file, maxBytes)))
                throw new LinuxFdApi.Failure("TARGET_CHANGED_DURING_OBSERVATION");
            revalidateDirectories(chain, descriptors);
            return new Captured(true, before.versionIdentity(), before.size(),
                    Math.addExact(Math.multiplyExact(before.modifiedSeconds(), 1_000), before.modifiedNanos() / 1_000_000),
                    firstHash, pathIdentity(chain));
        }
    }

    private List<Directory> openRootChain(Path root, Descriptors descriptors) throws IOException {
        if (!root.isAbsolute() || !root.equals(root.normalize())) throw new LinuxFdApi.Failure("WORKSPACE_ROOT_NOT_CANONICAL");
        List<Directory> chain = new ArrayList<>();
        chain.add(openDirectory(LinuxFdApi.AT_FDCWD, "/", descriptors));
        for (Path segment : root) {
            String name = segment.toString();
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\"))
                throw new LinuxFdApi.Failure("WORKSPACE_ROOT_NOT_CANONICAL");
            chain.add(openDirectory(chain.getLast().fd(), name, descriptors));
        }
        return chain;
    }

    private Directory openDirectory(int parentFd, String name, Descriptors descriptors) throws IOException {
        if (descriptors.directoryCount++ >= MAX_DIRECTORY_DEPTH)
            throw new LinuxFdApi.Failure("OBSERVATION_DIRECTORY_DEPTH_EXCEEDED");
        int fd = descriptors.open(parentFd, name, LinuxFdApi.DIRECTORY_FLAGS);
        LinuxFdApi.Metadata metadata = api.stat(fd);
        if (!metadata.directory()) throw new LinuxFdApi.Failure("PATH_COMPONENT_NOT_DIRECTORY");
        return new Directory(fd, parentFd, name, metadata);
    }

    private LinuxFdApi.Metadata regularMetadata(int fd, long maxBytes) throws IOException {
        LinuxFdApi.Metadata metadata = api.stat(fd);
        if (!metadata.regularFile()) throw new LinuxFdApi.Failure("TARGET_NOT_REGULAR_FILE");
        // A workspace path claim cannot isolate aliases of one physical file.
        // Do not publish authoritative evidence for linked or unlinked objects.
        if (metadata.linkCount() != 1) throw new LinuxFdApi.Failure("TARGET_LINK_COUNT_UNSAFE");
        if (metadata.size() < 0 || metadata.size() > maxBytes)
            throw new LinuxFdApi.Failure("TARGET_EXCEEDS_OBSERVATION_LIMIT");
        return metadata;
    }

    private void requireStillAbsent(int parentFd, String name, Descriptors descriptors) throws IOException {
        try {
            descriptors.open(parentFd, name, LinuxFdApi.FILE_FLAGS);
        } catch (LinuxFdApi.Failure failure) {
            if (failure.missing()) return;
            throw failure;
        }
        throw new LinuxFdApi.Failure("TARGET_PATH_REBOUND");
    }

    private void revalidateDirectories(List<Directory> chain, Descriptors descriptors) throws IOException {
        for (Directory directory : chain) {
            LinuxFdApi.Metadata heldNow = api.stat(directory.fd());
            if (!directory.metadata().sameVersion(heldNow))
                throw new LinuxFdApi.Failure("DIRECTORY_CHANGED_DURING_OBSERVATION");
            int rebound = descriptors.open(directory.parentFd(), directory.name(), LinuxFdApi.DIRECTORY_FLAGS);
            try {
                LinuxFdApi.Metadata boundNow = api.stat(rebound);
                if (!boundNow.directory() || !directory.metadata().sameVersion(boundNow))
                    throw new LinuxFdApi.Failure("DIRECTORY_PATH_REBOUND");
            } finally { descriptors.close(rebound); }
        }
    }

    private String hash(int fd, long maxBytes, long expectedSize) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            api.rewind(fd);
            byte[] buffer = new byte[16 * 1024];
            long total = 0;
            int count;
            while ((count = api.read(fd, buffer)) != 0) {
                if (count < 0 || count > buffer.length) throw new LinuxFdApi.Failure("DESCRIPTOR_READ_SIZE_INVALID");
                total = Math.addExact(total, count);
                if (total > maxBytes || total > expectedSize)
                    throw new LinuxFdApi.Failure("TARGET_CHANGED_DURING_OBSERVATION");
                digest.update(buffer, 0, count);
            }
            if (total != expectedSize) throw new LinuxFdApi.Failure("TARGET_CHANGED_DURING_OBSERVATION");
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 is required by the Java runtime", impossible);
        }
    }

    private void requireAvailable() throws IOException {
        if (!available()) throw new LinuxFdApi.Failure("NATIVE_FILE_OBSERVER_UNAVAILABLE");
    }

    private static String rootIdentity(String owner, Path root, LinuxFdApi.Metadata metadata) {
        return EffectContract.digest(List.of(ID, owner, root.toString(), metadata.objectIdentity()));
    }

    private static String pathIdentity(List<Directory> chain) {
        return EffectContract.digest(chain.stream().map(directory -> directory.metadata().objectIdentity()).toList());
    }

    record Captured(boolean exists, String fileIdentity, long size, long modifiedMillis,
                    String digest, String pathIdentity) { }
    private record Directory(int fd, int parentFd, String name, LinuxFdApi.Metadata metadata) { }

    private final class Descriptors implements AutoCloseable {
        private final List<Integer> owned = new ArrayList<>();
        private int directoryCount;
        int open(int parentFd, String name, int flags) throws IOException {
            int fd = api.openAt(parentFd, name, flags);
            if (fd < 0) throw new LinuxFdApi.Failure("DESCRIPTOR_OPEN_FAILED");
            owned.add(fd);
            return fd;
        }
        void close(int fd) throws IOException {
            // Remove before close: Linux must not retry close(EINTR) on a reused fd.
            if (!owned.remove(Integer.valueOf(fd))) throw new IllegalStateException("descriptor is not owned");
            api.close(fd);
        }
        @Override public void close() throws IOException {
            IOException first = null;
            for (int index = owned.size() - 1; index >= 0; index--) {
                try { api.close(owned.get(index)); }
                catch (IOException failure) {
                    if (first == null) first = failure;
                    else first.addSuppressed(failure);
                }
            }
            if (first != null) throw first;
        }
    }
}
