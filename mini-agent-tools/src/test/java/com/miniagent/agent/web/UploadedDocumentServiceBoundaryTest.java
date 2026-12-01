package com.miniagent.agent.web;

import com.miniagent.config.storage.MediaStorage;
import com.miniagent.common.io.AgentDataPaths;
import com.miniagent.web.dto.FileRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Real pathname/size contracts; does not certify a descriptor-relative production reader. */
class UploadedDocumentServiceBoundaryTest {
    @TempDir Path temporary;
    private Path root;
    private Path ownerRoot;
    private UploadedDocumentService service;
    private RecordingExtractor extractor;

    @BeforeEach void setup() throws Exception {
        root = temporary.toRealPath();
        ownerRoot = Files.createDirectories(root.resolve("media/uploads/7"));
        AgentDataPaths paths = new AgentDataPaths(root.toString());
        MediaStorage storage = new MediaStorage();
        ReflectionTestUtils.setField(storage, "paths", paths);
        service = new UploadedDocumentService();
        extractor = new RecordingExtractor();
        ReflectionTestUtils.setField(service, "mediaStorage", storage);
        ReflectionTestUtils.setField(service, "extractor", extractor);
        ReflectionTestUtils.setField(service, "maxContextChars", 10_000);
        ReflectionTestUtils.setField(service, "sidecarThresholdChars", 20_000);
        ReflectionTestUtils.setField(service, "maxExtractBytes", (long) UploadedDocumentService.MAX_UPLOAD_READ_BYTES);
    }

    @Test void ordinaryOwnedFileIsReadWithinBudgetAndMissingPublisherNeverCreatesSidecar() throws Exception {
        Path source = Files.writeString(ownerRoot.resolve("report.txt"), "owned body", StandardCharsets.UTF_8);
        FileRef ref = reference(source);
        assertThat(service.isOwnedPath(7L, source)).isTrue();
        assertThat(service.validateRefs(7L, List.of(ref))).isEmpty();
        assertThat(service.buildMessageContext(7L, List.of(ref))).contains("owned body");
        assertThat(extractor.calls).isEqualTo(1);
        ReflectionTestUtils.setField(service, "sidecarThresholdChars", 1);
        assertThat(service.extractAndWriteSidecar(7L, source, "report.txt", "text/plain")).isNull();
        assertThat(UploadedDocumentService.sidecarPathFor(source)).doesNotExist();
    }

    @Test void aSidecarPublisherThatWritesThenThrowsIsNeverInvokedAgain() throws Exception {
        Path source = Files.writeString(ownerRoot.resolve("report.pdf"), "fixture PDF bytes");
        var publishes = new java.util.concurrent.atomic.AtomicInteger();
        MediaStorage uncertain = new MediaStorage() {
            @Override public Path uploadsDir() { return root.resolve("media/uploads"); }
            @Override public Path writeUploadSidecar(Path original, String fullText) throws java.io.IOException {
                publishes.incrementAndGet();
                Files.writeString(UploadedDocumentService.sidecarPathFor(original), fullText);
                throw new java.io.IOException("receipt lost after publication");
            }
        };
        ReflectionTestUtils.setField(service, "mediaStorage", uncertain);
        ReflectionTestUtils.setField(service, "extractor", new FileContentExtractor() {
            @Override public ExtractResult extractFullRaw(String name, String mime, byte[] bytes) {
                return ExtractResult.ok("pdf", "extracted fixture", false, 17);
            }
            @Override public DocKind resolveKind(String name, String mime) { return DocKind.PDF; }
        });
        assertThat(service.extractAndWriteSidecar(7L, source, "report.pdf", "application/pdf")).isNull();
        assertThat(publishes).hasValue(1);
        assertThat(Files.readString(UploadedDocumentService.sidecarPathFor(source))).isEqualTo("extracted fixture");
    }

    @Test void missingSidecarDoesNotAdvertiseAReadableArtifactWhenInlineBudgetIsExhausted() throws Exception {
        Path source = Files.writeString(ownerRoot.resolve("large.txt"), "0123456789");
        ReflectionTestUtils.setField(service, "maxContextChars", 0);
        ReflectionTestUtils.setField(service, "sidecarThresholdChars", 1);
        String context = service.buildMessageContext(7L, List.of(reference(source)));
        assertThat(context).contains("完整提取文本未发布")
                .doesNotContain("请 read_file 上述提取文本")
                .doesNotContain("完整内容见侧车或 read_file");
    }

    @Test void truncatedInlineTextWithoutSidecarDoesNotPromiseAReadFileArtifact() throws Exception {
        Path source = Files.writeString(ownerRoot.resolve("truncated.txt"), "abcdefghijklmnopqrstuvwxyz");
        ReflectionTestUtils.setField(service, "maxContextChars", 8);
        ReflectionTestUtils.setField(service, "sidecarThresholdChars", 1);
        assertThat(service.buildMessageContext(7L, List.of(reference(source))))
                .contains("内联已截断", "完整提取文本未发布")
                .doesNotContain("请 read_file 上述提取文本", "完整内容见侧车或 read_file");
        assertThat(UploadedDocumentService.sidecarPathFor(source)).doesNotExist();
    }

    @Test void sparseOversizeAndStricterConfiguredLimitRejectBeforeParserReadsAnyBytes() throws Exception {
        Path large = ownerRoot.resolve("large.bin");
        try (RandomAccessFile file = new RandomAccessFile(large.toFile(), "rw")) {
            file.setLength(UploadedDocumentService.MAX_UPLOAD_READ_BYTES + 1L);
        }
        ReflectionTestUtils.setField(service, "maxExtractBytes", Long.MAX_VALUE);
        assertRejected(7L, large);
        assertThat(extractor.calls).isZero();
        Path small = Files.writeString(ownerRoot.resolve("small.txt"), "12345");
        ReflectionTestUtils.setField(service, "maxExtractBytes", 4L);
        assertRejected(7L, small);
        assertThat(extractor.calls).isZero();
    }

    @Test void invalidOwnerMissingFilesMalformedRefsAndOtherOwnersAreRejectedWithoutParser() throws Exception {
        Path source = Files.writeString(ownerRoot.resolve("owned.txt"), "private");
        Path other = Files.createDirectories(root.resolve("media/uploads/8")).resolve("other.txt");
        Files.writeString(other, "other owner");
        assertRejected(8L, source);
        assertRejected(7L, other);
        assertRejected(0L, source);
        assertRejected(-1L, source);
        assertRejected(null, source);
        assertRejected(7L, ownerRoot.resolve("missing.txt"));
        List<FileRef> badRefs = new ArrayList<>();
        badRefs.add(null);
        badRefs.add(new FileRef("", "empty", "text/plain", 0));
        badRefs.add(new FileRef("bad\0path", "invalid", "text/plain", 0));
        assertThat(service.validateRefs(7L, badRefs)).hasSize(3);
        assertThat(service.buildMessageContext(7L, badRefs)).contains("拒绝");
        assertThat(extractor.calls).isZero();
    }

    @Test void linkedNestedDirectoryAndLinkedOwnerRootCannotReadOutsideTheirPhysicalOwnerTree() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "external secret");
        Path nestedAlias = ownerRoot.resolve("alias");
        createDirectoryAlias(nestedAlias, outside);
        try {
            assertRejected(7L, nestedAlias.resolve("secret.txt"));
        } finally { Files.delete(nestedAlias); }
        Path ownerAlias = root.resolve("media/uploads/9");
        createDirectoryAlias(ownerAlias, outside);
        try {
            assertRejected(9L, ownerAlias.resolve("secret.txt"));
        } finally { Files.delete(ownerAlias); }
        assertThat(extractor.calls).isZero();
    }

    @Test void sourceOrParentReplacedWhileParserRunsCannotBeReturnedAsCurrentExtraction() throws Exception {
        Path source = Files.writeString(ownerRoot.resolve("changing.txt"), "before");
        extractor.afterRead = () -> {
            try { Files.writeString(source, "external change after frozen read"); }
            catch (Exception failure) { throw new IllegalStateException(failure); }
        };
        String context = service.buildMessageContext(7L, List.of(reference(source)));
        assertThat(context).contains("提取失败").doesNotContain("\nbefore\n");
        assertThat(Files.readString(source)).isEqualTo("external change after frozen read");
        assertThat(UploadedDocumentService.sidecarPathFor(source)).doesNotExist();
    }

    @Test void aRegularFileInAReplacedParentCannotKeepTheEarlierDirectoryBinding() throws Exception {
        Path nested = Files.createDirectory(ownerRoot.resolve("nested"));
        Path source = Files.writeString(nested.resolve("report.txt"), "before");
        extractor.afterRead = () -> {
            try {
                Files.move(nested, ownerRoot.resolve("old-nested"));
                Files.createDirectory(nested);
                Files.writeString(source, "replacement");
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        };
        assertThat(service.buildMessageContext(7L, List.of(reference(source))))
                .contains("提取失败").doesNotContain("\nbefore\n");
        assertThat(UploadedDocumentService.sidecarPathFor(source)).doesNotExist();
    }

    @Test void fileSymbolicLinkIsRejectedOnPlatformsWhereUnprivilegedFileLinksAreAvailable() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
                "Windows junction coverage is separate; file symlinks may require a host privilege");
        Path outside = Files.writeString(root.resolve("external.txt"), "external secret");
        Path link = ownerRoot.resolve("linked.txt");
        Files.createSymbolicLink(link, outside);
        try { assertRejected(7L, link); }
        finally { Files.delete(link); }
        assertThat(extractor.calls).isZero();
    }

    private void assertRejected(Long owner, Path path) {
        assertThat(service.isOwnedPath(owner, path)).isFalse();
        assertThat(service.validateRefs(owner, List.of(reference(path)))).isNotEmpty();
        assertThat(service.extractAndWriteSidecar(owner, path, "input.txt", "text/plain")).isNull();
        assertThat(service.buildMessageContext(owner, List.of(reference(path)))).doesNotContain("external secret", "other owner", "private");
    }

    private static FileRef reference(Path path) {
        return new FileRef(path.toString(), path.getFileName().toString(), "text/plain", 0);
    }

    private static void createDirectoryAlias(Path link, Path target) throws Exception {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
                    link.toString(), target.toString()).redirectErrorStream(true).start();
            boolean exited = process.waitFor(10, TimeUnit.SECONDS);
            if (!exited) process.destroyForcibly();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(exited).isTrue();
            assertThat(process.exitValue()).as(output).isZero();
        } else Files.createSymbolicLink(link, target);
    }

    private static final class RecordingExtractor extends FileContentExtractor {
        int calls;
        Runnable afterRead = () -> { };
        @Override public ExtractResult extractFullRaw(String filename, String mime, byte[] data) {
            calls++; afterRead.run();
            String text = new String(data, StandardCharsets.UTF_8);
            return ExtractResult.ok("text", text, false, text.length());
        }
        @Override public DocKind resolveKind(String filename, String mimeType) { return DocKind.TEXT; }
    }
}
