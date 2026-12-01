package com.miniagent.config.storage;

import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.common.io.AtomicFiles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.io.RandomAccessFile;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Compatibility media publication checks; this is not a native prepared writer acceptance. */
class MediaStorageBoundaryTest {
    @TempDir Path root;
    private MediaStorage storage;

    @BeforeEach void setUp() throws Exception {
        Files.createDirectories(root.resolve("media/generated"));
        Files.createDirectories(root.resolve("media/conversations"));
        Files.createDirectories(root.resolve("media/uploads/7"));
        AgentDataPaths paths = new AgentDataPaths(root.toString());
        ReflectionTestUtils.invokeMethod(paths, "init");
        storage = new MediaStorage();
        ReflectionTestUtils.setField(storage, "paths", paths);
        ReflectionTestUtils.setField(storage, "mediaPublisher", (ControlledMediaPublisher) artifact -> {
            Path dir = root.resolve("media/generated").resolve(Long.toString(artifact.ownerId()));
            Files.createDirectories(dir);
            Path target = dir.resolve(artifact.filename());
            AtomicFiles.writeExistingParent(target, out -> out.write(artifact.bytes()));
            return "/api/generated-media/" + artifact.ownerId() + "/" + artifact.filename();
        });
        OwnerContext.setCurrentUser(7L);
        OwnerContext.setCurrentTenant("tenant-7");
    }

    @AfterEach void tearDown() {
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
    }

    @Test void generatedMediaIsBoundedAtomicAndOwnerScoped() throws Exception {
        String url = storage.saveGenerated("image-bytes".getBytes(StandardCharsets.UTF_8), "image.png");
        assertThat(url).isEqualTo("/api/generated-media/7/image.png");
        assertThat(Files.readString(root.resolve("media/generated/7/image.png"))).isEqualTo("image-bytes");
        assertThatThrownBy(() -> storage.saveGenerated(new byte[0], "empty.png"))
                .isInstanceOf(Exception.class);
        ReflectionTestUtils.setField(storage, "mediaPublisher", null);
        assertThatThrownBy(() -> storage.saveGenerated("blocked".getBytes(StandardCharsets.UTF_8), "blocked.png"))
                .isInstanceOf(Exception.class).hasMessageContaining("CONTROLLED_MEDIA_PUBLISHER_UNAVAILABLE");
        OwnerContext.clearCurrentUser();
        assertThatThrownBy(() -> storage.saveGenerated("x".getBytes(StandardCharsets.UTF_8), "other.png"))
                .isInstanceOf(Exception.class).hasMessageContaining("CONTROLLED_MEDIA_PUBLISHER_UNAVAILABLE");
    }

    @Test void conversationSessionAndUploadSidecarRejectTraversalAndUseAtomicPublication() throws Exception {
        assertThatThrownBy(() -> storage.saveConversationImages("../escape", List.of("data:image/png;base64,AAAA")))
                .isInstanceOf(MediaStorage.MediaStorageException.class);
        assertThat(Files.exists(root.resolve("media/conversations/escape"))).isFalse();
        assertThatThrownBy(() -> storage.saveConversationImages("bad-batch", List.of("not-base64")))
                .isInstanceOf(MediaStorage.MediaStorageException.class);
        assertThat(Files.exists(root.resolve("media/conversations/bad-batch"))).isFalse();
        assertThatThrownBy(() -> storage.saveConversationImages("too-many",
                java.util.Collections.nCopies(MediaStorage.MAX_CONVERSATION_IMAGE_COUNT + 1,
                        "data:image/png;base64,AAAA")))
                .isInstanceOf(MediaStorage.MediaStorageException.class);
        assertThat(Files.exists(root.resolve("media/conversations/too-many"))).isFalse();
        Path upload = root.resolve("media/uploads/7/report.txt");
        Files.writeString(upload, "source");
        ReflectionTestUtils.setField(storage, "mediaPublisher", (ControlledMediaPublisher) artifact -> {
            Path target = upload.resolveSibling(artifact.filename());
            AtomicFiles.writeExistingParent(target, out -> out.write(artifact.bytes()));
            return target.toString();
        });
        Path sidecar = storage.writeUploadSidecar(upload, "extracted text");
        assertThat(sidecar).isEqualTo(upload.resolveSibling("report.txt.extracted.txt"));
        assertThat(Files.readString(sidecar)).isEqualTo("extracted text");
        Path outside = root.resolve("outside.txt");
        Files.writeString(outside, "outside");
        assertThatThrownBy(() -> storage.writeUploadSidecar(outside, "must reject"))
                .isInstanceOf(Exception.class);
    }

    @Test void oversizedUploadIsRejectedBeforeConversationDirectoryCreation() throws Exception {
        Path source = root.resolve("oversized.bin");
        try (var file = new RandomAccessFile(source.toFile(), "rw")) {
            file.setLength(32L * 1024 * 1024 + 1);
        }
        assertThatThrownBy(() -> storage.copyUploadToConversation("oversized", source, "payload.bin"))
                .isInstanceOf(MediaStorage.MediaStorageException.class);
        assertThat(Files.exists(root.resolve("media/conversations/oversized"))).isFalse();
    }

    @Test void batchEncodingAndAggregateBudgetFailuresDoNotCreateDirectoriesOrPublishEarlierItems() throws Exception {
        String valid = "data:image/png;base64,AAAA";
        assertThatThrownBy(() -> storage.saveConversationImages("invalid-second", List.of(valid, "!invalid")))
                .isInstanceOf(MediaStorage.MediaStorageException.class);
        assertThat(Files.exists(root.resolve("media/conversations/invalid-second"))).isFalse();
        String tooLargeEncoded = "A".repeat(((MediaStorage.MAX_CONVERSATION_IMAGE_BYTES + 2) / 3) * 4 + 5);
        assertThatThrownBy(() -> storage.saveConversationImages("encoded-overflow", List.of(tooLargeEncoded)))
                .isInstanceOf(MediaStorage.MediaStorageException.class);
        assertThat(Files.exists(root.resolve("media/conversations/encoded-overflow"))).isFalse();
        String elevenMiB = Base64.getEncoder().encodeToString(new byte[11 * 1024 * 1024]);
        assertThatThrownBy(() -> storage.saveConversationImages("aggregate-overflow",
                List.of(elevenMiB, elevenMiB, elevenMiB)))
                .isInstanceOf(MediaStorage.MediaStorageException.class);
        assertThat(Files.exists(root.resolve("media/conversations/aggregate-overflow"))).isFalse();
    }

    @Test void copiedUploadUsesFrozenBytesAndIgnoresUnsafeExtensions() throws Exception {
        Path source = root.resolve("input.bin");
        Files.writeString(source, "frozen-upload");
        String reference = storage.copyUploadToConversation("copy-ok", source, "payload.txt/escape");
        Path destination = root.resolve("media/conversations/copy-ok").resolve(reference.substring(reference.lastIndexOf('/') + 1));
        assertThat(Files.readString(destination)).isEqualTo("frozen-upload");
        assertThat(destination.getFileName().toString()).doesNotContain(".", "escape");
        try (var files = Files.list(destination.getParent())) { assertThat(files.count()).isEqualTo(1); }
    }

    @Test void successfulConversationBatchPublishesEveryImageUnderUniqueNamesWithoutReplacingExistingFiles() throws Exception {
        Path session = Files.createDirectory(root.resolve("media/conversations/batch-ok"));
        Files.writeString(session.resolve("existing.png"), "existing");
        List<String> references = storage.saveConversationImages("batch-ok",
                List.of("data:image/png;base64,AQID", "data:image/png;base64,BAUG"));
        assertThat(references).hasSize(2).doesNotHaveDuplicates();
        assertThat(Files.readString(session.resolve("existing.png"))).isEqualTo("existing");
        for (String reference : references) {
            Path file = root.resolve("media/conversations").resolve(reference.substring("conversation-images/".length()));
            assertThat(Files.readAllBytes(file)).hasSize(3);
        }
        try (var files = Files.list(session)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList()).hasSize(3)
                    .allSatisfy(name -> assertThat(name).doesNotEndWith(".tmp"));
        }
    }

    @Test void conflictAfterFirstPublicationPreservesEvidenceAndDoesNotReturnEmptySuccessOrOverwriteTheWinner() throws Exception {
        Path session = Files.createDirectory(root.resolve("media/conversations/batch-conflict"));
        Files.writeString(session.resolve("fixed_1.png"), "external-winner");
        MediaStorage fixed = new MediaStorage() {
            @Override String mediaBatchId() { return "fixed"; }
        };
        ReflectionTestUtils.setField(fixed, "paths", new AgentDataPaths(root.toString()));
        assertThatThrownBy(() -> fixed.saveConversationImages("batch-conflict",
                List.of("data:image/png;base64,AQID", "data:image/png;base64,BAUG")))
                .isInstanceOf(MediaStorage.MediaStorageException.class)
                .hasMessageContaining("批次结果未知");
        assertThat(Files.readAllBytes(session.resolve("fixed_0.png"))).containsExactly((byte) 1, (byte) 2, (byte) 3);
        assertThat(Files.readString(session.resolve("fixed_1.png"))).isEqualTo("external-winner");
        try (var files = Files.list(session)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList())
                    .containsExactlyInAnyOrder("fixed_0.png", "fixed_1.png");
        }
    }
}
