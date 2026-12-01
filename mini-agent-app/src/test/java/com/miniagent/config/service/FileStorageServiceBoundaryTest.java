package com.miniagent.config.service;

import com.miniagent.agent.web.UploadedDocumentService;
import com.miniagent.config.entity.FileUpload;
import com.miniagent.config.repository.FileUploadRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Real local pathname upload contracts; not native fencing or durable metadata atomicity acceptance. */
class FileStorageServiceBoundaryTest {
    @TempDir Path root;
    private FileUploadRepository repository;
    private UploadedDocumentService extractor;

    @BeforeEach void setUp() throws Exception {
        root = root.toRealPath();
        repository = mock(FileUploadRepository.class);
        extractor = mock(UploadedDocumentService.class);
        when(repository.save(any(FileUpload.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test void multipartActualBytesAreBoundedEvenWhenReportedSizeLies() throws Exception {
        FileStorageService service = service(new FileStorageService(), null);
        ReflectionTestUtils.setField(service, "maxUploadSizeBytes", 8L);
        AtomicInteger opens = new AtomicInteger();
        MockMultipartFile file = multipart("123456789".getBytes(StandardCharsets.UTF_8), 1L, opens);
        assertThatThrownBy(() -> service.saveUploaded(7L, "s", "note.txt", "text/plain", file))
                .hasMessageContaining("configured size limit");
        assertThat(opens).hasValue(1);
        verifyNoInteractions(repository);
        try (var files = Files.list(root.resolve("7"))) { assertThat(files.toList()).isEmpty(); }
    }

    @Test void inspectScanAndPublishUseOneFrozenMultipartStreamAndRecordActualSize() throws Exception {
        AtomicReference<byte[]> scanned = new AtomicReference<>();
        UploadMalwareScanner scanner = in -> {
            scanned.set(in.readAllBytes());
            return new UploadMalwareScanner.ScanResult(true, "fixture-clean");
        };
        FileStorageService service = service(new FileStorageService(), scanner);
        AtomicInteger opens = new AtomicInteger();
        byte[] bytes = "exact upload bytes".getBytes(StandardCharsets.UTF_8);
        FileUpload stored = service.saveUploaded(7L, "s", "note.txt", "text/plain", multipart(bytes, 1L, opens));
        assertThat(opens).hasValue(1);
        assertThat(scanned.get()).isEqualTo(bytes);
        assertThat(Files.readAllBytes(Path.of(stored.getFilePath()))).isEqualTo(bytes);
        assertThat(stored.getFileSize()).isEqualTo((long) bytes.length);
        assertThat(stored.getStoredFilename()).matches("[a-f0-9-]{36}\\.txt");
        try (var files = Files.list(root.resolve("7"))) {
            assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactly(stored.getStoredFilename());
        }
    }

    @Test void sameSizeModificationAfterScanIsDetectedByDigestBeforePublication() throws Exception {
        UploadMalwareScanner scanner = in -> {
            in.readAllBytes();
            Path staged;
            try (var files = Files.list(root.resolve("7"))) {
                staged = files.filter(path -> path.getFileName().toString().endsWith(".tmp")).findFirst().orElseThrow();
            }
            FileTime modified = Files.getLastModifiedTime(staged);
            Files.writeString(staged, "changed!");
            Files.setLastModifiedTime(staged, modified);
            return new UploadMalwareScanner.ScanResult(true, "fixture-mutation");
        };
        FileStorageService service = service(new FileStorageService(), scanner);
        assertThatThrownBy(() -> service.saveUploaded(7L, "s", "note.txt", "text/plain",
                multipart("original".getBytes(StandardCharsets.UTF_8), 8L, new AtomicInteger())))
                .hasMessageContaining("staged upload");
        verifyNoInteractions(repository);
        try (var files = Files.list(root.resolve("7"))) { assertThat(files.toList()).isEmpty(); }
    }

    @Test void stagedGrowthDuringScanCannotBeConsumedOrPublished() throws Exception {
        UploadMalwareScanner scanner = in -> {
            Path staging;
            try (var files = Files.list(root.resolve("7"))) {
                staging = files.filter(path -> path.getFileName().toString().endsWith(".tmp")).findFirst().orElseThrow();
            }
            Files.writeString(staging, "growing-past-frozen-size");
            in.readAllBytes();
            return new UploadMalwareScanner.ScanResult(true, "unreachable");
        };
        FileStorageService service = service(new FileStorageService(), scanner);
        assertThatThrownBy(() -> service.saveUploaded(7L, "s", "note.txt", "text/plain",
                multipart("original".getBytes(StandardCharsets.UTF_8), 8L, new AtomicInteger())))
                .hasMessageContaining("grew during malware scan");
        verifyNoInteractions(repository);
        try (var files = Files.list(root.resolve("7"))) { assertThat(files.toList()).isEmpty(); }
    }

    @Test void byteUploadNormalizesBeforeExactScanAndNoReplacePublication() throws Exception {
        AtomicReference<byte[]> scanned = new AtomicReference<>();
        FileStorageService service = service(new FileStorageService(), in -> {
            scanned.set(in.readAllBytes()); return new UploadMalwareScanner.ScanResult(true, "fixture-clean");
        });
        byte[] gbk = "中文".getBytes(Charset.forName("GBK"));
        FileUpload upload = service.saveFile(7L, "s", "note.txt", "text/plain", gbk);
        byte[] utf8 = "中文".getBytes(StandardCharsets.UTF_8);
        assertThat(scanned.get()).isEqualTo(utf8);
        assertThat(Files.readAllBytes(Path.of(upload.getFilePath()))).isEqualTo(utf8);
        assertThat(upload.getFileSize()).isEqualTo((long) utf8.length);
    }

    @Test void existingTargetIsNotOverwrittenAndMetadataFailureKeepsPublishedBytesForReconciliation() throws Exception {
        Path owner = Files.createDirectory(root.resolve("7"));
        Files.writeString(owner.resolve("collision.txt"), "external-winner");
        FileStorageService collision = service(new FileStorageService() {
            @Override String storedFilename(String originalFilename) { return "collision.txt"; }
        }, null);
        assertThatThrownBy(() -> collision.saveFile(7L, "s", "note.txt", "text/plain",
                "replacement".getBytes(StandardCharsets.UTF_8))).isInstanceOf(RuntimeException.class);
        assertThat(Files.readString(owner.resolve("collision.txt"))).isEqualTo("external-winner");
        verifyNoInteractions(repository);
        when(repository.save(any(FileUpload.class))).thenThrow(new IllegalStateException("database unavailable"));
        FileStorageService metadata = service(new FileStorageService() {
            @Override String storedFilename(String originalFilename) { return "metadata-failed.txt"; }
        }, null);
        assertThatThrownBy(() -> metadata.saveUploaded(7L, "s", "note.txt", "text/plain",
                multipart("published".getBytes(StandardCharsets.UTF_8), 9L, new AtomicInteger())))
                .hasMessageContaining("OUTCOME_UNKNOWN");
        assertThat(Files.readString(owner.resolve("metadata-failed.txt"))).isEqualTo("published");
        try (var files = Files.list(owner)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList())
                    .containsExactlyInAnyOrder("collision.txt", "metadata-failed.txt");
        }
    }

    @Test void invalidOwnerAndMissingRootRefuseBeforeCreatingStorage() throws Exception {
        FileStorageService service = service(new FileStorageService(), null);
        assertThatThrownBy(() -> service.saveUploaded(0L, "s", "note.txt", "text/plain",
                multipart("payload".getBytes(StandardCharsets.UTF_8), 7L, new AtomicInteger())))
                .isInstanceOf(IllegalArgumentException.class);
        Path missing = root.resolve("missing-root");
        ReflectionTestUtils.setField(service, "baseDir", missing);
        assertThatThrownBy(() -> service.saveFile(7L, "s", "note.txt", "text/plain",
                "payload".getBytes(StandardCharsets.UTF_8))).isInstanceOf(RuntimeException.class);
        assertThat(missing).doesNotExist();
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void linkedOwnerDirectoryIsRejectedWithoutWritingThroughTheAlias() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Files.createSymbolicLink(root.resolve("7"), outside);
        FileStorageService service = service(new FileStorageService(), null);
        assertThatThrownBy(() -> service.saveFile(7L, "s", "note.txt", "text/plain",
                "payload".getBytes(StandardCharsets.UTF_8))).isInstanceOf(RuntimeException.class);
        try (var files = Files.list(outside)) { assertThat(files.toList()).isEmpty(); }
        verifyNoInteractions(repository);
    }

    private FileStorageService service(FileStorageService service, UploadMalwareScanner scanner) {
        ReflectionTestUtils.setField(service, "baseDir", root);
        ReflectionTestUtils.setField(service, "fileUploadRepository", repository);
        ReflectionTestUtils.setField(service, "uploadedDocumentService", extractor);
        @SuppressWarnings("unchecked") ObjectProvider<UploadMalwareScanner> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(scanner);
        ReflectionTestUtils.setField(service, "malwareScanners", provider);
        ReflectionTestUtils.setField(service, "maxUploadSizeBytes", 64L);
        return service;
    }

    private static MockMultipartFile multipart(byte[] bytes, long reportedSize, AtomicInteger opens) {
        return new MockMultipartFile("file", "note.txt", "text/plain", bytes) {
            @Override public long getSize() { return reportedSize; }
            @Override public InputStream getInputStream() throws IOException {
                opens.incrementAndGet(); return super.getInputStream();
            }
        };
    }
}
