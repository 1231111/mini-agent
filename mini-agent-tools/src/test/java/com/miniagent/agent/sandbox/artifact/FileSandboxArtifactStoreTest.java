package com.miniagent.agent.sandbox.artifact;

import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileSandboxArtifactStoreTest {
    @TempDir Path temporary;
    private Path root;
    private final SandboxBundleCodec codec = new SandboxBundleCodec();

    @BeforeEach void setUp() throws Exception {
        temporary = temporary.toRealPath();
        root = Files.createDirectory(temporary.resolve("artifacts"));
        if (Files.getFileStore(root).supportsFileAttributeView("posix"))
            Files.setPosixFilePermissions(root, Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
    }

    @Test void realFilesystemPublicationIsContentAddressedAndDuplicatePutDoesNotReplaceTheFile() throws Exception {
        FileSandboxArtifactStore store = new FileSandboxArtifactStore(root);
        List<SandboxBundleCodec.Entry> entries = entries("print('hello')");
        SandboxInputArtifact first = store.putInput(entries);
        Path stored = storedPath(first);
        Object initialIdentity = Files.readAttributes(stored, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        SandboxInputArtifact second = store.putInput(entries);
        assertThat(second).isEqualTo(first);
        assertThat(Files.readAttributes(stored, java.nio.file.attribute.BasicFileAttributes.class).fileKey()).isEqualTo(initialIdentity);
        try (InputStream verified = store.openVerified(first)) {
            assertThat(verified.readAllBytes()).isEqualTo(codec.encode(entries));
        }
        try (var files = Files.list(root)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactly(first.sha256() + ".bundle");
        }
    }

    @Test void artifactIdCannotSelectAPathAndMetadataClaimsAreFullyRechecked() throws Exception {
        FileSandboxArtifactStore store = new FileSandboxArtifactStore(root);
        SandboxInputArtifact actual = store.putInput(entries("owned"));
        SandboxInputArtifact differentId = new SandboxInputArtifact("some-other-valid-id", actual.sha256(), actual.byteCount(), actual.fileCount());
        try (InputStream verified = store.openVerified(differentId)) {
            assertThat(codec.validate(verified).sha256()).isEqualTo(actual.sha256());
        }
        assertThatThrownBy(() -> store.openVerified(new SandboxInputArtifact("ignored", actual.sha256(), actual.byteCount() + 1, actual.fileCount())))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.openVerified(new SandboxInputArtifact("ignored", actual.sha256(), actual.byteCount(), actual.fileCount() + 1)))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.openVerified(new SandboxInputArtifact("ignored", "0".repeat(64), actual.byteCount(), actual.fileCount())))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.openVerified(new SandboxInputArtifact("ignored", actual.sha256(),
                SandboxBundleCodec.DEFAULT_MAX_BUNDLE_BYTES + 1, 1))).isInstanceOf(IOException.class);
    }

    @Test void corruptionAndPreexistingConflictsAreRefusedWithoutRepairingEvidence() throws Exception {
        FileSandboxArtifactStore store = new FileSandboxArtifactStore(root);
        List<SandboxBundleCodec.Entry> entries = entries("good");
        SandboxInputArtifact reference = codec.validate(new java.io.ByteArrayInputStream(codec.encode(entries)));
        byte[] corrupt = new byte[(int) reference.byteCount()];
        Files.write(storedPath(reference), corrupt);
        assertThatThrownBy(() -> store.putInput(entries)).isInstanceOf(IOException.class);
        assertThat(Files.readAllBytes(storedPath(reference))).isEqualTo(corrupt);
        assertThatThrownBy(() -> store.openVerified(reference)).isInstanceOf(IOException.class);
    }

    @Test void growthAndSameLengthContentReplacementAreRejectedButAnOpenedSnapshotStaysFrozen() throws Exception {
        FileSandboxArtifactStore store = new FileSandboxArtifactStore(root);
        List<SandboxBundleCodec.Entry> entries = entries("same-size-content");
        SandboxInputArtifact artifact = store.putInput(entries);
        byte[] expected = codec.encode(entries);
        try (InputStream frozen = store.openVerified(artifact)) {
            byte[] modified = expected.clone();
            modified[modified.length - 1] ^= 1;
            Files.write(storedPath(artifact), modified);
            assertThatThrownBy(() -> store.openVerified(artifact)).isInstanceOf(IOException.class);
            assertThat(frozen.readAllBytes()).isEqualTo(expected);
        }
        Files.write(storedPath(artifact), new byte[expected.length + 1]);
        assertThatThrownBy(() -> store.openVerified(artifact)).isInstanceOf(IOException.class);
    }

    @Test void missingRelativeAndNonCanonicalRootsNeverCreateStorage() throws Exception {
        Path missing = temporary.resolve("missing");
        assertThatThrownBy(() -> new FileSandboxArtifactStore(missing)).isInstanceOf(IOException.class);
        assertThat(Files.exists(missing)).isFalse();
        assertThatThrownBy(() -> new FileSandboxArtifactStore(Path.of("relative"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FileSandboxArtifactStore(root.resolve(".."))).isInstanceOf(IOException.class);
    }

    @Test void replacingThePinnedRootCannotPublishIntoTheReplacementDirectory() throws Exception {
        FileSandboxArtifactStore store = new FileSandboxArtifactStore(root);
        Files.move(root, temporary.resolve("original"));
        Files.createDirectory(root);
        assertThatThrownBy(() -> store.putInput(entries("do not write"))).isInstanceOf(IOException.class);
        try (var files = Files.list(root)) { assertThat(files.count()).isZero(); }
    }

    @Test void linkedRootAndLinkedAncestorAreRejectedWithoutWritingThroughTheirAlias() throws Exception {
        Path alias = temporary.resolve("alias");
        createDirectoryAlias(alias, root);
        try {
            assertThatThrownBy(() -> new FileSandboxArtifactStore(alias)).isInstanceOf(IOException.class);
            Path nested = Files.createDirectory(root.resolve("nested"));
            assertThatThrownBy(() -> new FileSandboxArtifactStore(alias.resolve("nested"))).isInstanceOf(IOException.class);
            try (var files = Files.list(nested)) { assertThat(files.count()).isZero(); }
        } finally { Files.delete(alias); }
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void aStoredSymlinkCannotBeOpenedOrReplacedByAPut() throws Exception {
        FileSandboxArtifactStore store = new FileSandboxArtifactStore(root);
        List<SandboxBundleCodec.Entry> entries = entries("linked");
        byte[] encoded = codec.encode(entries);
        SandboxInputArtifact reference = codec.validate(new java.io.ByteArrayInputStream(encoded));
        Path outside = Files.write(temporary.resolve("outside.bundle"), encoded);
        Files.createSymbolicLink(storedPath(reference), outside);
        assertThatThrownBy(() -> store.openVerified(reference)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.putInput(entries)).isInstanceOf(IOException.class);
        assertThat(Files.isSymbolicLink(storedPath(reference))).isTrue();
        assertThat(Files.readAllBytes(outside)).isEqualTo(encoded);
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void groupWritableRootsAreNotAcceptedAsProtectedStorage() throws Exception {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        Files.setPosixFilePermissions(root, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_WRITE));
        assertThatThrownBy(() -> new FileSandboxArtifactStore(root)).isInstanceOf(IOException.class);
    }

    private Path storedPath(SandboxInputArtifact artifact) { return root.resolve(artifact.sha256() + ".bundle"); }

    private static List<SandboxBundleCodec.Entry> entries(String body) {
        return List.of(new SandboxBundleCodec.Entry("workspace/main.py", body.getBytes(StandardCharsets.UTF_8)));
    }

    private static void createDirectoryAlias(Path alias, Path target) throws Exception {
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")) {
            Process junction = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", alias.toString(), target.toString())
                    .redirectErrorStream(true).start();
            String output = new String(junction.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(junction.waitFor()).as(output).isZero();
        } else {
            Files.createSymbolicLink(alias, target);
        }
    }
}
