package com.miniagent.agent.effect;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Linux 64-bit libc bridge. statx uses Linux's architecture-independent 256-byte UAPI layout. */
final class JnaLinuxFdApi implements LinuxFdApi {
    private static final int AT_EMPTY_PATH = 0x1000;
    private static final int STATX_BASIC_STATS = 0x7ff;
    private static final int STATX_MNT_ID = 0x1000;
    private static final int REQUIRED_MASK = 0x13c7; // TYPE, MODE, NLINK, MTIME, CTIME, INO, SIZE, MNT_ID
    private static final int EINTR = 4;
    private final LibC libc;

    interface LibC extends Library {
        int openat(int directoryFd, String pathname, int flags, int mode);
        int statx(int directoryFd, String pathname, int flags, int mask, Pointer statxBuffer);
        NativeLong read(int fd, byte[] buffer, NativeLong count);
        NativeLong lseek(int fd, NativeLong offset, int whence);
        int close(int fd);
        int fcntl(int fd, int command, int argument);
        Pointer fdopendir(int fd);
        Pointer readdir(Pointer directory);
        void rewinddir(Pointer directory);
        int closedir(Pointer directory);
    }

    static LinuxFdApi system() { return Holder.INSTANCE; }

    private static final class Holder {
        private static final LinuxFdApi INSTANCE = load();
        private static LinuxFdApi load() {
            try {
                if (!Platform.isLinux() || Native.POINTER_SIZE != Long.BYTES || NativeLong.SIZE != Long.BYTES)
                    return new Unavailable();
                return new JnaLinuxFdApi(Native.load(Platform.C_LIBRARY_NAME, LibC.class));
            } catch (LinkageError | RuntimeException unavailable) {
                return new Unavailable();
            }
        }
    }

    private JnaLinuxFdApi(LibC libc) { this.libc = libc; }
    @Override public boolean available() { return true; }

    @Override public int openAt(int directoryFd, String name, int flags) throws IOException {
        if (name == null || name.indexOf('\0') >= 0 || !(name.equals("/") || safeSegment(name)))
            throw new Failure("UNSAFE_DESCRIPTOR_PATH");
        int fd;
        do { fd = libc.openat(directoryFd, name, flags, 0); }
        while (fd < 0 && Native.getLastError() == EINTR);
        if (fd < 0) throw new Failure("DESCRIPTOR_OPEN_FAILED", Native.getLastError());
        return fd;
    }

    @Override public Metadata stat(int fd) throws IOException {
        try (Memory result = new Memory(256)) {
            result.clear();
            int status;
            do { status = libc.statx(fd, "", AT_EMPTY_PATH, STATX_BASIC_STATS | STATX_MNT_ID, result); }
            while (status < 0 && Native.getLastError() == EINTR);
            if (status < 0) throw new Failure("DESCRIPTOR_STAT_FAILED", Native.getLastError());
            int mask = result.getInt(0);
            if ((mask & REQUIRED_MASK) != REQUIRED_MASK) throw new Failure("DESCRIPTOR_STAT_FIELDS_UNAVAILABLE");
            long size = result.getLong(40);
            int changedNanos = result.getInt(104), modifiedNanos = result.getInt(120);
            if (size < 0 || changedNanos < 0 || changedNanos >= 1_000_000_000
                    || modifiedNanos < 0 || modifiedNanos >= 1_000_000_000)
                throw new Failure("DESCRIPTOR_STAT_FIELDS_INVALID");
            return new Metadata(result.getInt(136), result.getInt(140), result.getLong(32),
                    Short.toUnsignedInt(result.getShort(28)), size,
                    result.getLong(112), modifiedNanos, result.getLong(96), changedNanos,
                    result.getLong(144), Integer.toUnsignedLong(result.getInt(16)));
        } catch (UnsatisfiedLinkError unavailable) {
            throw new Failure("NATIVE_STATX_UNAVAILABLE");
        }
    }

    @Override public int read(int fd, byte[] buffer) throws IOException {
        if (buffer == null || buffer.length == 0) throw new IllegalArgumentException("read buffer is required");
        long count;
        do { count = libc.read(fd, buffer, new NativeLong(buffer.length)).longValue(); }
        while (count < 0 && Native.getLastError() == EINTR);
        if (count < 0) throw new Failure("DESCRIPTOR_READ_FAILED", Native.getLastError());
        if (count > buffer.length) throw new Failure("DESCRIPTOR_READ_SIZE_INVALID");
        return (int) count;
    }

    @Override public void rewind(int fd) throws IOException {
        long position;
        do { position = libc.lseek(fd, new NativeLong(0), 0).longValue(); }
        while (position < 0 && Native.getLastError() == EINTR);
        if (position != 0) throw new Failure("DESCRIPTOR_REWIND_FAILED", Native.getLastError());
    }

    @Override public void close(int fd) throws IOException {
        // Linux releases the descriptor even when close reports EINTR. Retrying
        // could close an unrelated fd allocated by another thread in the meantime.
        if (libc.close(fd) < 0) throw new Failure("DESCRIPTOR_CLOSE_FAILED", Native.getLastError());
    }

    @Override public List<String> list(int fd, int maximumEntries) throws IOException {
        if (maximumEntries < 1 || maximumEntries > 8192)
            throw new IllegalArgumentException("native directory entry budget is invalid");
        int duplicate = libc.fcntl(fd, 1030, 0); // F_DUPFD_CLOEXEC on Linux.
        if (duplicate < 0) throw new Failure("DESCRIPTOR_DUP_FAILED", Native.getLastError());
        Pointer directory = libc.fdopendir(duplicate);
        if (directory == null) {
            int errno = Native.getLastError();
            libc.close(duplicate);
            throw new Failure("DESCRIPTOR_DIRECTORY_OPEN_FAILED", errno);
        }
        IOException failure = null;
        try {
            libc.rewinddir(directory);
            List<String> names = new ArrayList<>();
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new Failure("DIRECTORY_LIST_CANCELLED");
                var deadline = com.miniagent.agent.tool.ToolExecutionDeadline.current();
                if (deadline != null) deadline.timeoutMillis(0L);
                Native.setLastError(0);
                Pointer entry = libc.readdir(directory);
                if (entry == null) {
                    if (Native.getLastError() != 0) throw new Failure("DIRECTORY_LIST_FAILED", Native.getLastError());
                    break;
                }
                // Linux 64-bit struct dirent: ino64, off64, reclen16, type8, name[].
                int recordLength = Short.toUnsignedInt(entry.getShort(16));
                if (recordLength < 20 || recordLength > 4096) throw new Failure("DIRECTORY_ENTRY_INVALID");
                byte[] encoded = entry.getByteArray(19, recordLength - 19);
                int end = 0;
                while (end < encoded.length && encoded[end] != 0) end++;
                if (end == 0 || end == encoded.length || end > 255) throw new Failure("DIRECTORY_ENTRY_INVALID");
                String name;
                try {
                    name = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(encoded, 0, end)).toString();
                } catch (java.nio.charset.CharacterCodingException invalid) {
                    throw new Failure("DIRECTORY_ENTRY_ENCODING_INVALID");
                }
                if (name.equals(".") || name.equals("..")) continue;
                if (!safeSegment(name) || name.contains("\\")) throw new Failure("DIRECTORY_ENTRY_INVALID");
                if (names.size() == maximumEntries) throw new Failure("DIRECTORY_ENTRY_LIMIT_EXCEEDED");
                names.add(name);
            }
            names.sort(Comparator.naturalOrder());
            if (names.stream().distinct().count() != names.size()) throw new Failure("DIRECTORY_ENTRY_DUPLICATE");
            return List.copyOf(names);
        } catch (IOException invalid) {
            failure = invalid;
            throw invalid;
        } finally {
            if (libc.closedir(directory) != 0) {
                Failure close = new Failure("DIRECTORY_CLOSE_FAILED", Native.getLastError());
                if (failure == null) throw close;
                failure.addSuppressed(close);
            }
        }
    }

    private static boolean safeSegment(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..") && !name.contains("/");
    }

    private static final class Unavailable implements LinuxFdApi {
        @Override public boolean available() { return false; }
        @Override public int openAt(int fd, String name, int flags) throws IOException { throw failure(); }
        @Override public Metadata stat(int fd) throws IOException { throw failure(); }
        @Override public int read(int fd, byte[] buffer) throws IOException { throw failure(); }
        @Override public void rewind(int fd) throws IOException { throw failure(); }
        @Override public void close(int fd) throws IOException { throw failure(); }
        private Failure failure() { return new Failure("NATIVE_FILE_OBSERVER_UNAVAILABLE"); }
    }
}
