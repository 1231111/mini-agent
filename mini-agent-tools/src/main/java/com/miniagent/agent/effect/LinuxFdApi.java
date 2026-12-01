package com.miniagent.agent.effect;

import java.io.IOException;
import java.util.List;

/** Descriptor-only Linux I/O boundary; injectable so namespace races can be tested deterministically. */
interface LinuxFdApi {
    int AT_FDCWD = -100;
    int O_RDONLY = 0;
    int O_NONBLOCK = 00004000;
    int O_DIRECTORY = 00200000;
    int O_NOFOLLOW = 00400000;
    int O_CLOEXEC = 02000000;
    int O_PATH = 010000000;
    int DIRECTORY_FLAGS = O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC;
    int FILE_FLAGS = O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC;
    int INSPECT_FLAGS = O_PATH | O_NOFOLLOW | O_CLOEXEC;

    boolean available();
    int openAt(int directoryFd, String name, int flags) throws IOException;
    Metadata stat(int fd) throws IOException;
    int read(int fd, byte[] buffer) throws IOException;
    void rewind(int fd) throws IOException;
    void close(int fd) throws IOException;
    /** Lists names on the held directory descriptor; implementations without it fail closed. */
    default List<String> list(int fd, int maximumEntries) throws IOException {
        throw new Failure("NATIVE_DIRECTORY_LIST_UNAVAILABLE");
    }

    /** Values are obtained with statx(AT_EMPTY_PATH) on the same open descriptor used for reading. */
    record Metadata(int deviceMajor, int deviceMinor, long inode, int mode, long size,
                    long modifiedSeconds, int modifiedNanos, long changedSeconds, int changedNanos,
                    long mountId, long linkCount) {
        boolean regularFile() { return (mode & 0170000) == 0100000; }
        boolean directory() { return (mode & 0170000) == 0040000; }
        String objectIdentity() {
            return EffectContract.digest(List.of(Integer.toUnsignedString(deviceMajor),
                    Integer.toUnsignedString(deviceMinor), Long.toUnsignedString(inode),
                    Integer.toString(mode & 0170000), Long.toUnsignedString(mountId)));
        }
        String versionIdentity() {
            return EffectContract.digest(List.of(objectIdentity(), Integer.toString(mode), Long.toString(size),
                    Long.toString(modifiedSeconds), Integer.toString(modifiedNanos),
                    Long.toString(changedSeconds), Integer.toString(changedNanos), Long.toString(linkCount)));
        }
        boolean sameObject(Metadata other) {
            return other != null && deviceMajor == other.deviceMajor && deviceMinor == other.deviceMinor
                    && inode == other.inode && mountId == other.mountId
                    && (mode & 0170000) == (other.mode & 0170000);
        }
        boolean sameVersion(Metadata other) {
            return sameObject(other) && mode == other.mode && size == other.size && linkCount == other.linkCount
                    && modifiedSeconds == other.modifiedSeconds && modifiedNanos == other.modifiedNanos
                    && changedSeconds == other.changedSeconds && changedNanos == other.changedNanos;
        }
    }

    final class Failure extends IOException {
        private final String code;
        private final int errno;

        Failure(String code) { this(code, 0); }
        Failure(String code, int errno) {
            super(code);
            this.code = code;
            this.errno = errno;
        }
        String code() { return code; }
        boolean missing() { return errno == 2; }
    }
}
