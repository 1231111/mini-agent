package com.miniagent.agent.effect;

import com.miniagent.agent.effect.EffectContract.AuthorizedWorkspace;
import com.miniagent.agent.effect.EffectObserver.Outcome;
import com.miniagent.agent.effect.EffectObserver.Snapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/** Deterministic fd/namespace races. This suite never depends on native OS timing. */
class LinuxFileObservationBackendTest {
    @TempDir Path temp;

    @Test
    void hashesAndStatsTheSameHeldObjectAndClosesEveryDescriptor() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node target = api.file("before");
        api.workspace.children.put("result.txt", target);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        EffectContract contract = contract(workspace, "result.txt", "after");
        LocalFileEffectObserver observer = observer(workspace, api);
        Snapshot before = observer.capture(contract);
        assertThat(before.observed()).isTrue();
        api.write(target, "after");
        Snapshot after = observer.capture(contract);
        assertThat(after.observed()).isTrue();
        assertThat(after.contentSha256()).isEqualTo(hash("after"));
        assertThat(observer.classify(contract, before, after).outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(api.readObjects).allMatch(node -> node == target);
        assertThat(api.live).isEmpty();
        assertThat(api.closedCount).isEqualTo(api.openedCount);
        assertThat(api.opens).allSatisfy(call -> {
            assertThat(call.flags & LinuxFdApi.O_NOFOLLOW).isNotZero();
            assertThat(call.flags & LinuxFdApi.O_NONBLOCK).isNotZero();
            assertThat(call.flags & LinuxFdApi.O_CLOEXEC).isNotZero();
        });
    }

    @Test
    void targetAbaBetweenSelectionAndReadCannotBindBDigestToAIdentity() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node a = api.file("A-original");
        Node b = api.file("B-unrelated");
        api.workspace.children.put("result.txt", a);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        EffectContract contract = contract(workspace, "result.txt", "B-unrelated");
        AtomicBoolean swapped = new AtomicBoolean();
        api.beforeOpen = call -> {
            if (call.name.equals("result.txt") && swapped.compareAndSet(false, true))
                api.workspace.children.put("result.txt", b);
        };
        api.afterOpen = call -> {
            if (call.name.equals("result.txt") && call.selected == b)
                api.workspace.children.put("result.txt", a);
        };

        Snapshot result = observer(workspace, api).capture(contract);
        assertThat(swapped).isTrue();
        assertThat(api.readObjects).containsOnly(b);
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("TARGET_PATH_REBOUND");
        assertThat(result.contentSha256()).isEmpty();
        assertThat(api.live).isEmpty();
    }

    @Test
    void targetPathReplacementDuringHashIsRejectedEvenWhenTheOldFdRemainsReadable() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node original = api.file("held original");
        Node replacement = api.file("replacement");
        api.workspace.children.put("result.txt", original);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        AtomicBoolean replaced = new AtomicBoolean();
        api.beforeRead = call -> {
            if (call.selected == original && replaced.compareAndSet(false, true))
                api.workspace.children.put("result.txt", replacement);
        };

        Snapshot result = observer(workspace, api).capture(contract(workspace, "result.txt", "held original"));
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("TARGET_PATH_REBOUND");
        assertThat(api.readObjects).containsOnly(original);
        assertThat(api.live).isEmpty();
    }

    @Test
    void sameInodeMutationRestoringBytesAndMtimeIsRejectedByDescriptorCtime() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node target = api.file("original");
        api.workspace.children.put("result.txt", target);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        AtomicBoolean changed = new AtomicBoolean();
        api.beforeRead = call -> {
            if (call.selected == target && changed.compareAndSet(false, true)) {
                int oldModified = target.modifiedNanos;
                api.write(target, "temporary");
                api.write(target, "original");
                target.modifiedNanos = oldModified;
            }
        };

        Snapshot result = observer(workspace, api).capture(contract(workspace, "result.txt", "desired"));
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("TARGET_CHANGED_DURING_OBSERVATION");
        assertThat(api.live).isEmpty();
    }

    @Test
    void directoryAbaCannotBindOpenedBToRestoredAPath() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node a = api.directory();
        Node b = api.directory();
        a.children.put("result.txt", api.file("A"));
        b.children.put("result.txt", api.file("B"));
        api.workspace.children.put("parent", a);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        AtomicBoolean swapped = new AtomicBoolean();
        api.beforeOpen = call -> {
            if (call.name.equals("parent") && swapped.compareAndSet(false, true))
                api.workspace.children.put("parent", b);
        };
        api.afterOpen = call -> {
            if (call.name.equals("parent") && call.selected == b)
                api.workspace.children.put("parent", a);
        };

        Snapshot result = observer(workspace, api).capture(contract(workspace, "parent/result.txt", "B"));
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("DIRECTORY_PATH_REBOUND");
        assertThat(api.live).isEmpty();
    }

    @Test
    void directoryRenameAwayAndBackIsRejectedEvenIfFinalBindingIsRestored() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node parent = api.directory();
        Node target = api.file("data");
        parent.children.put("result.txt", target);
        api.workspace.children.put("parent", parent);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        AtomicBoolean changed = new AtomicBoolean();
        api.beforeRead = call -> {
            if (call.selected == target && changed.compareAndSet(false, true)) parent.changedNanos++;
        };

        Snapshot result = observer(workspace, api).capture(contract(workspace, "parent/result.txt", "desired"));
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("DIRECTORY_CHANGED_DURING_OBSERVATION");
        assertThat(api.live).isEmpty();
    }

    @Test
    void differentMountOfTheSameDeviceAndInodeIsRejected() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node original = api.file("same data");
        Node otherMount = api.file("same data");
        otherMount.inode = original.inode;
        otherMount.mountId = original.mountId + 1;
        api.workspace.children.put("result.txt", original);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        AtomicBoolean changed = new AtomicBoolean();
        api.beforeRead = call -> {
            if (call.selected == original && changed.compareAndSet(false, true))
                api.workspace.children.put("result.txt", otherMount);
        };

        Snapshot result = observer(workspace, api).capture(contract(workspace, "result.txt", "same data"));
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("TARGET_PATH_REBOUND");
        assertThat(api.live).isEmpty();
    }

    @Test
    void absentPathReboundBeforePublicationIsNotReportedAbsent() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        AtomicBoolean inserted = new AtomicBoolean();
        api.beforeOpen = call -> {
            if (call.name.equals("result.txt") && inserted.get())
                api.workspace.children.put("result.txt", api.file("appeared"));
        };
        api.afterMissing = call -> inserted.set(true);

        Snapshot result = observer(workspace, api).capture(contract(workspace, "result.txt", "desired"));
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("TARGET_PATH_REBOUND");
        assertThat(api.live).isEmpty();
    }

    @Test
    void specialFileAndSymlinkAreRejectedWithoutARead() throws Exception {
        for (int mode : new int[]{0010000, 0120000}) {
            FakeFdApi api = new FakeFdApi(temp);
            Node special = api.file("unused");
            special.mode = mode;
            api.workspace.children.put("result.txt", special);
            AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
            Snapshot result = observer(workspace, api).capture(contract(workspace, "result.txt", "desired"));
            assertThat(result.observed()).isFalse();
            assertThat(api.readObjects).isEmpty();
            assertThat(api.live).isEmpty();
        }
    }

    @Test
    void nativeStatFailureAndCloseFailureNeverProduceAuthority() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        api.workspace.children.put("result.txt", api.file("data"));
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        EffectContract contract = contract(workspace, "result.txt", "desired");
        api.failFileStat = true;
        Snapshot missingStat = observer(workspace, api).capture(contract);
        assertThat(missingStat.observed()).isFalse();
        assertThat(missingStat.failureCode()).isEqualTo("DESCRIPTOR_STAT_FIELDS_UNAVAILABLE");
        assertThat(api.live).isEmpty();

        api.failFileStat = false;
        api.failClose = true;
        Snapshot closeFailed = observer(workspace, api).capture(contract);
        assertThat(closeFailed.observed()).isFalse();
        assertThat(api.live).isEmpty();
    }

    @Test
    void hardlinkedAndUnlinkedObjectsCannotProduceAuthoritativeEvidence() throws Exception {
        for (long links : new long[]{0, 2}) {
            FakeFdApi api = new FakeFdApi(temp);
            Node target = api.file("data shared through another path");
            target.linkCount = links;
            api.workspace.children.put("result.txt", target);
            AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
            Snapshot result = observer(workspace, api).capture(contract(workspace, "result.txt", "desired"));
            assertThat(result.observed()).isFalse();
            assertThat(result.failureCode()).isEqualTo("TARGET_LINK_COUNT_UNSAFE");
            assertThat(api.readObjects).isEmpty();
            assertThat(api.live).isEmpty();
        }
    }

    @Test
    void linkAddedWhileHashingInvalidatesTheObservation() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        Node target = api.file("single link initially");
        api.workspace.children.put("result.txt", target);
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        api.beforeRead = call -> { if (call.selected == target) target.linkCount = 2; };
        Snapshot result = observer(workspace, api).capture(contract(workspace, "result.txt", "desired"));
        assertThat(result.observed()).isFalse();
        assertThat(result.failureCode()).isEqualTo("TARGET_LINK_COUNT_UNSAFE");
        assertThat(api.live).isEmpty();
    }

    @Test
    void unchangedSyntheticFullSnapshotRemainsIndeterminateAndNeverAllowsRetry() throws Exception {
        FakeFdApi api = new FakeFdApi(temp);
        api.workspace.children.put("result.txt", api.file("unchanged"));
        AuthorizedWorkspace workspace = AuthorizedWorkspace.pin("owner", temp, api);
        EffectContract contract = contract(workspace, "result.txt", "desired");
        LocalFileEffectObserver observer = observer(workspace, api);
        Snapshot before = observer.capture(contract);
        Snapshot after = observer.capture(contract);
        assertThat(before.observed()).isTrue();
        assertThat(after.observed()).isTrue();
        assertThat(observer.classify(contract, before, after).outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(observer.classify(contract, before, after).reasonCode()).isEqualTo("FINAL_STATE_UNCHANGED");
    }

    private static LocalFileEffectObserver observer(AuthorizedWorkspace workspace, LinuxFdApi api) {
        return new LocalFileEffectObserver(owner -> workspace, api, 1024 * 1024);
    }

    private static EffectContract contract(AuthorizedWorkspace workspace, String relative, String expected) throws Exception {
        return new EffectContract(workspace, relative, true, hash(expected), EffectContract.newObservationNonce());
    }

    private static String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static final class Node {
        long inode;
        int mode;
        long mountId = 7;
        long linkCount = 1;
        byte[] bytes = new byte[0];
        int modifiedNanos = 1;
        int changedNanos = 1;
        final Map<String, Node> children = new HashMap<>();
        LinuxFdApi.Metadata metadata() {
            return new LinuxFdApi.Metadata(8, 1, inode, mode, bytes.length,
                    1_700_000_000, modifiedNanos, 1_700_000_000, changedNanos, mountId, linkCount);
        }
    }

    private record Call(int parentFd, String name, int flags, int fd, Node selected) { }
    private static final class Opened {
        final Node node;
        int offset;
        Opened(Node node) { this.node = node; }
    }

    private static final class FakeFdApi implements LinuxFdApi {
        final Map<Integer, Opened> live = new LinkedHashMap<>();
        final List<Call> opens = new ArrayList<>();
        final List<Node> readObjects = new ArrayList<>();
        final Node filesystemRoot;
        final Node workspace;
        int openedCount;
        int closedCount;
        int nextFd = 10;
        long nextInode = 10;
        boolean failFileStat;
        boolean failClose;
        Consumer<Call> beforeOpen = call -> { };
        Consumer<Call> afterOpen = call -> { };
        Consumer<Call> afterMissing = call -> { };
        Consumer<Call> beforeRead = call -> { };

        FakeFdApi(Path root) {
            filesystemRoot = directory();
            Node cursor = filesystemRoot;
            for (Path segment : root.toAbsolutePath().normalize()) {
                Node child = directory();
                cursor.children.put(segment.toString(), child);
                cursor = child;
            }
            workspace = cursor;
        }
        Node directory() {
            Node node = new Node();
            node.inode = nextInode++;
            node.mode = 0040700;
            return node;
        }
        Node file(String bytes) {
            Node node = new Node();
            node.inode = nextInode++;
            node.mode = 0100600;
            node.bytes = bytes.getBytes(StandardCharsets.UTF_8);
            return node;
        }
        void write(Node node, String bytes) {
            node.bytes = bytes.getBytes(StandardCharsets.UTF_8);
            node.modifiedNanos++;
            node.changedNanos++;
        }
        @Override public boolean available() { return true; }
        @Override public int openAt(int parentFd, String name, int flags) throws IOException {
            beforeOpen.accept(new Call(parentFd, name, flags, -1, null));
            Node node = name.equals("/") && parentFd == AT_FDCWD
                    ? filesystemRoot : required(parentFd).node.children.get(name);
            if (node == null) {
                afterMissing.accept(new Call(parentFd, name, flags, -1, null));
                throw new Failure("DESCRIPTOR_OPEN_FAILED", 2);
            }
            if ((node.mode & 0170000) == 0120000 && (flags & O_NOFOLLOW) != 0)
                throw new Failure("DESCRIPTOR_OPEN_FAILED", 40);
            if ((flags & O_DIRECTORY) != 0 && !node.metadata().directory())
                throw new Failure("DESCRIPTOR_OPEN_FAILED", 20);
            int fd = nextFd++;
            live.put(fd, new Opened(node));
            openedCount++;
            Call call = new Call(parentFd, name, flags, fd, node);
            opens.add(call);
            afterOpen.accept(call);
            return fd;
        }
        @Override public Metadata stat(int fd) throws IOException {
            Node node = required(fd).node;
            if (failFileStat && node.metadata().regularFile()) throw new Failure("DESCRIPTOR_STAT_FIELDS_UNAVAILABLE");
            return node.metadata();
        }
        @Override public int read(int fd, byte[] buffer) throws IOException {
            Opened opened = required(fd);
            beforeRead.accept(new Call(-1, "", 0, fd, opened.node));
            readObjects.add(opened.node);
            int count = Math.min(buffer.length, opened.node.bytes.length - opened.offset);
            if (count < 0) throw new AssertionError("read beyond current descriptor length");
            System.arraycopy(opened.node.bytes, opened.offset, buffer, 0, count);
            opened.offset += count;
            return count;
        }
        @Override public void rewind(int fd) throws IOException { required(fd).offset = 0; }
        @Override public void close(int fd) throws IOException {
            if (live.remove(fd) == null) throw new AssertionError("double close of " + fd);
            closedCount++;
            if (failClose) throw new Failure("DESCRIPTOR_CLOSE_FAILED", 4);
        }
        private Opened required(int fd) throws IOException {
            Opened value = live.get(fd);
            if (value == null) throw new Failure("DESCRIPTOR_INVALID", 9);
            return value;
        }
    }
}
