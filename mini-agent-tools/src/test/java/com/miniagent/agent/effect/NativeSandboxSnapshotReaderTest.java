package com.miniagent.agent.effect;

import com.miniagent.agent.tool.ToolExecutionDeadline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Deterministic descriptor and namespace race tests; no Linux host APIs or filesystem timing are used. */
class NativeSandboxSnapshotReaderTest {
    @TempDir Path temporary;

    @Test void capturesDeterministicRootRelativeBytesAndClosesAllDescriptors() throws Exception {
        FakeFdApi api = new FakeFdApi(root());
        Node src = api.directory();
        Node ignored = api.directory();
        api.workspace.children.put("src", src);
        api.workspace.children.put("target", ignored);
        src.children.put("main.py", api.file("print('ok')\n"));
        src.children.put("metadata.json", api.file("exclude"));
        ignored.children.put("generated.bin", api.file("ignored"));

        List<NativeSandboxSnapshotReader.Entry> entries = NativeSandboxSnapshotReader.capture(
                root(), NativeSandboxSnapshotReader.MAX_BUNDLE_BYTES, 10,
                name -> !name.endsWith("metadata.json"), name -> !name.equals("target"), api);

        assertThat(entries).extracting(NativeSandboxSnapshotReader.Entry::relativePath)
                .containsExactly("src/main.py");
        assertThat(entries.getFirst().bytes()).isEqualTo("print('ok')\n".getBytes(StandardCharsets.UTF_8));
        assertThat(api.readNodes).containsOnly(src.children.get("main.py"));
        assertThat(api.live).isEmpty();
        assertThat(api.openedCount).isEqualTo(api.closedCount);
    }

    @Test void rejectsAFileMutatedAfterItsOwnTwoReadsButBeforeTheWholeWalkCompletes() {
        FakeFdApi api = new FakeFdApi(root());
        Node first = api.file("first-version");
        api.workspace.children.put("a.txt", first);
        api.workspace.children.put("b.txt", api.file("second"));
        AtomicBoolean changed = new AtomicBoolean();
        api.beforeOpen = call -> {
            if (call.name().equals("b.txt") && changed.compareAndSet(false, true)) api.write(first, "late mutation");
        };

        assertThatThrownBy(() -> capture(api)).isInstanceOf(IOException.class)
                .hasMessage("SANDBOX_SNAPSHOT_FILE_CHANGED");
        assertThat(changed).isTrue();
        assertThat(api.live).isEmpty();
    }

    @Test void detectsFilePathAbaEvenWhenTheOriginalNameIsRestoredBeforeFinalCheck() {
        FakeFdApi api = new FakeFdApi(root());
        Node original = api.file("original");
        Node replacement = api.file("replacement");
        api.workspace.children.put("file.txt", original);
        AtomicBoolean replaced = new AtomicBoolean();
        api.beforeOpen = call -> {
            if (call.name().equals("file.txt") && (call.flags() & LinuxFdApi.O_DIRECTORY) == 0
                    && replaced.compareAndSet(false, true)) api.workspace.children.put("file.txt", replacement);
        };
        api.afterOpen = call -> {
            if (call.name().equals("file.txt") && call.selected() == replacement)
                api.workspace.children.put("file.txt", original);
        };

        assertThatThrownBy(() -> capture(api)).isInstanceOf(IOException.class);
        assertThat(replaced).isTrue();
        assertThat(api.live).isEmpty();
    }

    @Test void rejectsHardlinksAndMountCrossingsBeforeReadingContents() {
        FakeFdApi linked = new FakeFdApi(root());
        Node hard = linked.file("shared"); hard.links = 2;
        linked.workspace.children.put("linked", hard);
        assertThatThrownBy(() -> capture(linked)).isInstanceOf(IOException.class)
                .hasMessage("SANDBOX_SNAPSHOT_HARDLINK_UNSAFE");
        assertThat(linked.readNodes).isEmpty();
        assertThat(linked.live).isEmpty();

        FakeFdApi mounted = new FakeFdApi(root());
        Node foreign = mounted.file("foreign mount"); foreign.mountId++;
        mounted.workspace.children.put("mounted", foreign);
        assertThatThrownBy(() -> capture(mounted)).isInstanceOf(IOException.class)
                .hasMessage("SANDBOX_SNAPSHOT_MOUNT_CHANGED");
        assertThat(mounted.readNodes).isEmpty();
        assertThat(mounted.live).isEmpty();
    }

    @Test void rejectsSymlinkAndSpecialFilesWithoutReadingThem() {
        for (int type : new int[]{0120000, 0010000, 0020000}) {
            FakeFdApi api = new FakeFdApi(root());
            Node node = api.file("unread"); node.mode = type;
            api.workspace.children.put("entry", node);
            assertThatThrownBy(() -> capture(api)).isInstanceOf(IOException.class);
            assertThat(api.readNodes).isEmpty();
            assertThat(api.live).isEmpty();
        }
    }

    @Test void rejectsPathChangesAndDirectoryChangesAndClosesEveryHandle() {
        FakeFdApi api = new FakeFdApi(root());
        Node directory = api.directory();
        directory.children.put("file", api.file("bytes"));
        api.workspace.children.put("dir", directory);
        AtomicBoolean changed = new AtomicBoolean();
        api.beforeRead = call -> {
            if (changed.compareAndSet(false, true)) api.touch(directory);
        };
        assertThatThrownBy(() -> capture(api)).isInstanceOf(IOException.class)
                .hasMessage("SANDBOX_SNAPSHOT_DIRECTORY_CHANGED");
        assertThat(api.live).isEmpty();
    }

    @Test void appliesBoundsToBundleOverheadFileCountAndTraversalNodes() {
        FakeFdApi files = new FakeFdApi(root());
        files.workspace.children.put("a", files.file("1"));
        files.workspace.children.put("b", files.file("2"));
        assertThatThrownBy(() -> NativeSandboxSnapshotReader.capture(root(), 50, 10,
                ignored -> true, ignored -> true, files)).isInstanceOf(IOException.class)
                .hasMessage("SANDBOX_SNAPSHOT_BUNDLE_LIMIT");
        assertThat(files.live).isEmpty();

        FakeFdApi tooMany = new FakeFdApi(root());
        for (int index = 0; index < 4; index++) tooMany.workspace.children.put("f" + index, tooMany.file("x"));
        assertThatThrownBy(() -> NativeSandboxSnapshotReader.capture(root(), 4096, 3,
                ignored -> true, ignored -> true, tooMany)).isInstanceOf(IOException.class)
                .hasMessage("SANDBOX_SNAPSHOT_FILE_LIMIT");
        assertThat(tooMany.live).isEmpty();
    }

    @Test void respectsInterruptionAndDeadlineDuringNativeWork() {
        FakeFdApi interrupted = new FakeFdApi(root());
        interrupted.workspace.children.put("file", interrupted.file("x"));
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> capture(interrupted)).isInstanceOf(java.io.InterruptedIOException.class);
        } finally { Thread.interrupted(); }
        assertThat(interrupted.live).isEmpty();

        FakeFdApi expired = new FakeFdApi(root());
        expired.workspace.children.put("file", expired.file("x"));
        try (var ignored = ToolExecutionDeadline.bind(ToolExecutionDeadline.after(1, TimeUnit.NANOSECONDS))) {
            assertThatThrownBy(() -> capture(expired)).isInstanceOf(ToolExecutionDeadline.Expired.class);
        }
        assertThat(expired.live).isEmpty();
    }

    @Test void rejectsNamesThatCannotBeRepresentedPortably() {
        for (String name : List.of("bad:name", "trailing.", "CON", "bad\\name", "bad\nname")) {
            FakeFdApi api = new FakeFdApi(root());
            api.workspace.children.put(name, api.file("x"));
            assertThatThrownBy(() -> capture(api)).isInstanceOf(IOException.class)
                    .hasMessage("SANDBOX_SNAPSHOT_NAME_INVALID");
            assertThat(api.live).isEmpty();
        }
    }

    private static List<NativeSandboxSnapshotReader.Entry> capture(FakeFdApi api) throws IOException {
        return NativeSandboxSnapshotReader.capture(api.rootPath, NativeSandboxSnapshotReader.MAX_BUNDLE_BYTES,
                NativeSandboxSnapshotReader.MAX_FILES, ignored -> true, ignored -> true, api);
    }

    private Path root() { return temporary.toAbsolutePath().normalize(); }

    private static final class Node {
        long inode;
        int mode;
        long mountId = 17;
        long links = 1;
        byte[] bytes = new byte[0];
        long modifiedNanos = 1;
        long changedNanos = 1;
        final Map<String, Node> children = new HashMap<>();
        LinuxFdApi.Metadata metadata() {
            return new LinuxFdApi.Metadata(8, 1, inode, mode, bytes.length,
                    1_700_000_000, (int) modifiedNanos, 1_700_000_000, (int) changedNanos, mountId, links);
        }
    }

    private record Open(int parent, String name, int flags, int fd, Node selected) { }
    private static final class Descriptor { final Node node; int offset; Descriptor(Node node) { this.node = node; } }
    private static final class FakeFdApi implements LinuxFdApi {
        final Node filesystem = directory();
        final Node workspace;
        final Path rootPath;
        final Map<Integer, Descriptor> live = new LinkedHashMap<>();
        final List<Node> readNodes = new ArrayList<>();
        int nextFd = 10;
        long nextInode = 1;
        int openedCount;
        int closedCount;
        Consumer<Open> beforeOpen = call -> { };
        Consumer<Open> afterOpen = call -> { };
        Consumer<Open> beforeRead = call -> { };

        FakeFdApi(Path path) {
            rootPath = path;
            Node cursor = filesystem;
            for (Path component : path) {
                Node child = directory();
                cursor.children.put(component.toString(), child);
                cursor = child;
            }
            workspace = cursor;
        }
        Node directory() { Node node = new Node(); node.inode = nextInode++; node.mode = 0040700; return node; }
        Node file(String value) { Node node = new Node(); node.inode = nextInode++; node.mode = 0100600; node.bytes = value.getBytes(StandardCharsets.UTF_8); return node; }
        void write(Node node, String value) { node.bytes = value.getBytes(StandardCharsets.UTF_8); node.modifiedNanos++; node.changedNanos++; }
        void touch(Node node) { node.modifiedNanos++; node.changedNanos++; }
        @Override public boolean available() { return true; }
        @Override public int openAt(int parentFd, String name, int flags) throws IOException {
            beforeOpen.accept(new Open(parentFd, name, flags, -1, null));
            Node parent = parentFd == AT_FDCWD ? filesystem : required(parentFd).node;
            Node node = name.equals("/") && parentFd == AT_FDCWD ? filesystem : parent.children.get(name);
            if (node == null) throw new Failure("DESCRIPTOR_OPEN_FAILED", 2);
            if ((node.mode & 0170000) == 0120000 && (flags & O_NOFOLLOW) != 0)
                throw new Failure("DESCRIPTOR_OPEN_FAILED", 40);
            if ((flags & O_DIRECTORY) != 0 && !node.metadata().directory()) throw new Failure("DESCRIPTOR_OPEN_FAILED", 20);
            int fd = nextFd++;
            live.put(fd, new Descriptor(node)); openedCount++;
            Open opened = new Open(parentFd, name, flags, fd, node);
            afterOpen.accept(opened);
            return fd;
        }
        @Override public Metadata stat(int fd) throws IOException { return required(fd).node.metadata(); }
        @Override public int read(int fd, byte[] buffer) throws IOException {
            Descriptor descriptor = required(fd);
            beforeRead.accept(new Open(-1, "", 0, fd, descriptor.node));
            readNodes.add(descriptor.node);
            int count = Math.min(buffer.length, descriptor.node.bytes.length - descriptor.offset);
            if (count < 0) throw new AssertionError("read beyond end");
            System.arraycopy(descriptor.node.bytes, descriptor.offset, buffer, 0, count);
            descriptor.offset += count;
            return count;
        }
        @Override public List<String> list(int fd, int maximumEntries) throws IOException {
            Node node = required(fd).node;
            if (!node.metadata().directory()) throw new Failure("DESCRIPTOR_NOT_DIRECTORY");
            if (node.children.size() > maximumEntries) throw new Failure("SANDBOX_SNAPSHOT_NODE_LIMIT");
            return List.copyOf(node.children.keySet());
        }
        @Override public void rewind(int fd) throws IOException { required(fd).offset = 0; }
        @Override public void close(int fd) throws IOException {
            if (live.remove(fd) == null) throw new AssertionError("double close");
            closedCount++;
        }
        private Descriptor required(int fd) throws IOException {
            Descriptor result = live.get(fd);
            if (result == null) throw new Failure("DESCRIPTOR_INVALID", 9);
            return result;
        }
    }
}
