package com.miniagent.application;

import com.miniagent.config.storage.MediaStorage;
import com.miniagent.web.dto.MediaRef;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.Content;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Local pathname compatibility contracts, not a descriptor-relative/native reader certification. */
class MultimodalMessageBuilderBoundaryTest {
    @TempDir Path root;

    @BeforeEach void canonicalRoot() throws IOException { root = root.toRealPath(); }

    @Test
    void safeOwnedUploadIsResolvedAndLoadedWithinTheConfiguredBudget() throws Exception {
        Path upload = source("7", "sound.wav", new byte[]{1, 2, 3, 4});
        MultimodalMessageBuilder builder = builder(new MultimodalMessageBuilder(), storage(), 8);
        List<Content> contents = new ArrayList<>();
        assertThat(builder.resolveOwnedUpload(7L, upload.toString())).isEqualTo(upload);
        builder.appendMediaContent(contents, 7L, ref(upload));
        assertThat(contents).hasSize(1).first().isInstanceOf(AudioContent.class);
    }

    @Test
    void foreignOwnerConversationDirectoryAndMissingOwnerCannotBeRead() throws Exception {
        Path foreign = source("8", "foreign.wav", new byte[]{1});
        Path conversation = Files.createDirectories(root.resolve("conversations/session-7"))
                .resolve("shared.wav");
        Files.write(conversation, new byte[]{1});
        MultimodalMessageBuilder builder = builder(new MultimodalMessageBuilder(), storage(), 8);
        for (Long owner : new Long[]{null, 0L, -7L}) {
            assertThatThrownBy(() -> builder.resolveOwnedUpload(owner, foreign.toString())).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> builder.appendMediaContent(new ArrayList<>(), owner, ref(foreign)))
                    .isInstanceOf(IOException.class);
        }
        assertThatThrownBy(() -> builder.resolveOwnedUpload(7L, foreign.toString())).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> builder.resolveOwnedUpload(7L, conversation.toString())).isInstanceOf(IOException.class);
    }

    @Test
    void linkedAncestorIsRejectedEvenWhenItsLexicalNameLooksOwned() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Files.write(outside.resolve("secret.wav"), new byte[]{1});
        Path owner = Files.createDirectories(root.resolve("uploads/7"));
        Path link = owner.resolve("linked");
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
            Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
                    link.toString(), outside.toString()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(process.waitFor()).as(output).isZero();
        } else {
            Files.createSymbolicLink(link, outside);
        }
        MultimodalMessageBuilder builder = builder(new MultimodalMessageBuilder(), storage(), 8);
        try {
            assertThatThrownBy(() -> builder.resolveOwnedUpload(7L, link.resolve("secret.wav").toString()))
                    .isInstanceOf(IOException.class);
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @Test
    void configuredAndHardCapsRejectOversizeWithoutOpeningAStream() throws Exception {
        Path configured = source("7", "configured.wav", new byte[9]);
        AtomicInteger opens = new AtomicInteger();
        MultimodalMessageBuilder builder = builder(new MultimodalMessageBuilder() {
            @Override InputStream openMediaInput(Path path) throws IOException {
                opens.incrementAndGet();
                return super.openMediaInput(path);
            }
        }, storage(), 8);
        assertThatThrownBy(() -> builder.appendMediaContent(new ArrayList<>(), 7L, ref(configured)))
                .isInstanceOf(IOException.class);
        assertThat(opens).hasValue(0);

        ReflectionTestUtils.setField(builder, "audioMaxBytes", Long.MIN_VALUE);
        assertThatThrownBy(() -> builder.appendMediaContent(new ArrayList<>(), 7L,
                ref(source("7", "invalid-budget.wav", new byte[]{1}))))
                .isInstanceOf(IOException.class);
        assertThat(opens).hasValue(0);

        Path hardCap = source("7", "hard-cap.wav", new byte[]{1});
        try (FileChannel channel = FileChannel.open(hardCap, StandardOpenOption.WRITE)) {
            channel.position(32L * 1024 * 1024);
            channel.write(ByteBuffer.wrap(new byte[]{1}));
        }
        ReflectionTestUtils.setField(builder, "audioMaxBytes", Long.MAX_VALUE);
        assertThat(builder.resolveOwnedUpload(7L, hardCap.toString())).isEqualTo(hardCap);
        assertThatThrownBy(() -> builder.appendMediaContent(new ArrayList<>(), 7L, ref(hardCap)))
                .isInstanceOf(IOException.class);
        assertThat(opens).hasValue(0);
    }

    @Test
    void growthAfterTheSizeCheckIsBoundedAndRejectedBeforeModelContentIsAdded() throws Exception {
        Path upload = source("7", "growing.wav", new byte[]{1});
        AtomicInteger bytesRequested = new AtomicInteger();
        MultimodalMessageBuilder builder = builder(new MultimodalMessageBuilder() {
            @Override InputStream openMediaInput(Path path) throws IOException {
                Files.write(path, new byte[100]);
                InputStream delegate = super.openMediaInput(path);
                return new java.io.FilterInputStream(delegate) {
                    @Override public byte[] readNBytes(int length) throws IOException {
                        bytesRequested.set(length);
                        return super.readNBytes(length);
                    }
                };
            }
        }, storage(), 8);
        List<Content> contents = new ArrayList<>();
        assertThatThrownBy(() -> builder.appendMediaContent(contents, 7L, ref(upload))).isInstanceOf(IOException.class);
        assertThat(bytesRequested).hasValue(9);
        assertThat(contents).isEmpty();
    }

    @Test
    void sameLengthReplacementDuringReadCannotBeReturnedToTheModel() throws Exception {
        Path upload = source("7", "replaced.wav", new byte[]{1, 2, 3, 4});
        MultimodalMessageBuilder builder = builder(new MultimodalMessageBuilder() {
            @Override InputStream openMediaInput(Path path) throws IOException {
                Files.move(path, path.resolveSibling("retired.wav"));
                Files.write(path, new byte[]{5, 6, 7, 8});
                return super.openMediaInput(path);
            }
        }, storage(), 8);
        List<Content> contents = new ArrayList<>();
        assertThatThrownBy(() -> builder.appendMediaContent(contents, 7L, ref(upload))).isInstanceOf(IOException.class);
        assertThat(contents).isEmpty();
    }

    @Test
    void copyFailureOrInvalidInputNeverReturnsAnApparentlySuccessfulPartialBatch() throws Exception {
        Path first = source("7", "first.wav", new byte[]{1});
        Path second = source("7", "second.wav", new byte[]{2});
        MediaStorage storage = storage();
        when(storage.copyUploadToConversation(anyString(), any(Path.class), anyString()))
                .thenReturn("conversation-images/session/copied.wav")
                .thenThrow(new MediaStorage.MediaStorageException("publication unknown"));
        MultimodalMessageBuilder builder = builder(new MultimodalMessageBuilder(), storage, 8);
        assertThatThrownBy(() -> builder.copyMediaToConversation(7L, "session", List.of(ref(first), ref(second))))
                .isInstanceOf(MediaStorage.MediaStorageException.class).hasMessageContaining("OUTCOME_UNKNOWN");

        MediaStorage untouched = storage();
        MultimodalMessageBuilder secondBuilder = builder(new MultimodalMessageBuilder(), untouched, 8);
        Path foreign = source("8", "foreign.wav", new byte[]{1});
        assertThatThrownBy(() -> secondBuilder.copyMediaToConversation(7L, "session", List.of(ref(first), ref(foreign))))
                .isInstanceOf(MediaStorage.MediaStorageException.class).hasMessageContaining("OUTCOME_UNKNOWN");
        verify(untouched, never()).copyUploadToConversation(anyString(), any(Path.class), anyString());

        assertThatThrownBy(() -> secondBuilder.copyMediaToConversation(7L, "", List.of(ref(first))))
                .isInstanceOf(MediaStorage.MediaStorageException.class)
                .hasMessageContaining("OUTCOME_UNKNOWN");
        verify(untouched, never()).copyUploadToConversation(anyString(), any(Path.class), anyString());
    }

    private Path source(String owner, String name, byte[] bytes) throws IOException {
        Path file = Files.createDirectories(root.resolve("uploads").resolve(owner)).resolve(name);
        return Files.write(file, bytes).toAbsolutePath().normalize();
    }

    private MediaStorage storage() {
        MediaStorage storage = mock(MediaStorage.class);
        when(storage.uploadsDir()).thenReturn(root.resolve("uploads"));
        when(storage.conversationsDir()).thenReturn(root.resolve("conversations"));
        when(storage.resolve(anyString())).thenAnswer(invocation -> Path.of(invocation.getArgument(0, String.class)));
        return storage;
    }

    private MultimodalMessageBuilder builder(MultimodalMessageBuilder builder, MediaStorage storage, long limit) {
        ReflectionTestUtils.setField(builder, "mediaStorage", storage);
        ReflectionTestUtils.setField(builder, "audioMaxBytes", limit);
        ReflectionTestUtils.setField(builder, "videoMaxBytes", limit);
        return builder;
    }

    private static MediaRef ref(Path path) {
        return new MediaRef(path.toString(), path.getFileName().toString(), "audio/wav", 0, "audio");
    }
}
