package com.miniagent.agent.web;

import org.springframework.beans.factory.annotation.Autowired;

import com.miniagent.config.storage.MediaStorage;
import com.miniagent.web.dto.FileRef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.apache.commons.lang3.StringUtils;

/**
 * 用户上传文档 → 安全校验 → 文本提取 → 注入对话上下文。
 * <ul>
 *   <li>路径必须落在该用户的 upload 目录内（防路径穿越）</li>
 *   <li>Office/PDF 走 {@link FileContentExtractor}，禁止二进制当 UTF-8 硬读</li>
 *   <li>总注入字符有预算；Office/大文本写 .extracted.txt 侧车供 read_file</li>
 * </ul>
 */
@Slf4j
@Service
public class UploadedDocumentService {

    static final int MAX_UPLOAD_READ_BYTES = 32 * 1024 * 1024;

    @Autowired
    private FileContentExtractor extractor;
    @Autowired
    private MediaStorage mediaStorage;

    @Value("${file.extract.max-context-chars:120000}")
    private int maxContextChars;

    @Value("${file.extract.sidecar-threshold-chars:20000}")
    private int sidecarThresholdChars;

    /** Never allocate unbounded upload content, even when deployment configuration is larger. */
    @Value("${file.extract.max-bytes:10485760}")
    private long maxExtractBytes = 10L * 1024 * 1024;

    public String buildMessageContext(Long userId, List<FileRef> refs) {
        if (userId == null || userId <= 0 || Objects.isNull(refs) || refs.isEmpty()) {
            return "";
        }

        StringBuilder out = new StringBuilder();
        int budgetLeft = maxContextChars;
        int index = 0;

        for (FileRef ref : refs) {
            if (Objects.isNull(ref) || StringUtils.isBlank(ref.getFilePath())) {
                continue;
            }
            index++;
            final Path path;
            try {
                path = Paths.get(ref.getFilePath()).toAbsolutePath().normalize();
                requireOwnedFile(userId, path);
            } catch (Exception rejected) {
                out.append("\n\n[附件#").append(index).append(" 拒绝: 非法路径或不属于当前用户]");
                continue;
            }

            String filename = Optional.ofNullable(ref.getFilename()).orElse(path.getFileName().toString());
            String mime = ref.getMimeType();

            ExtractResult full = extractFull(userId, path, filename, mime);
            out.append("\n\n===== 附件#").append(index).append(": ").append(filename);
            out.append(" | format=").append(full.format());
            out.append(" | size=").append(ref.getFileSize()).append(" bytes =====\n");

            if (!full.success()) {
                out.append("[提取失败] ").append(full.error()).append('\n');
                out.append("原始文件路径: ").append(path).append('\n');
                continue;
            }

            Path sidecar = maybeWriteSidecar(path, filename, mime, full);
            if (Objects.nonNull(sidecar)) {
                out.append("完整提取文本: ").append(sidecar.toAbsolutePath()).append('\n');
                out.append("请优先用 read_file 对该 .extracted.txt 分段阅读（offset/limit）。\n");
            }
            out.append("原始文件路径: ").append(path).append('\n');

            if (budgetLeft <= 0) {
                if (sidecar != null) {
                    out.append("[上下文预算已满，正文未再内联，请 read_file 上述提取文本]\n");
                } else {
                    out.append("[上下文预算已满，完整提取文本未发布；请缩小附件或提高上下文预算后重试]\n");
                }
                out.append("===== 附件#").append(index).append(" 结束 =====\n");
                continue;
            }

            String inline = full.text();
            // 内联再按单文件预算与总预算截断
            int perFileCap = Math.min(budgetLeft, Math.max(4000, maxContextChars / Math.max(1, refs.size())));
            if (inline.length() > perFileCap) {
                inline = inline.substring(0, perFileCap)
                        + (sidecar == null
                        ? "\n…[内联已截断，完整提取文本未发布；请缩小附件或提高上下文预算后重试]"
                        : "\n…[内联已截断，完整内容见侧车或 read_file]");
            }
            budgetLeft -= inline.length();
            out.append(inline).append('\n');
            out.append("===== 附件#").append(index).append(" 结束 =====\n");
        }
        return out.toString();
    }

    /**
     * 上传完成后：为可提取文档写侧车，返回侧车绝对路径（失败返回 null）。
     */
    public String extractAndWriteSidecar(Long userId, Path originalPath, String filename, String mimeType) {
        if (userId == null || userId <= 0 || Objects.isNull(originalPath)) {
            return null;
        }
        Path path = originalPath.toAbsolutePath().normalize();
        if (!isOwnedPath(userId, path)) {
            log.warn("侧车提取拒绝越权路径 userId={}, path={}", userId, path);
            return null;
        }
        ExtractResult full = extractFull(userId, path, filename, mimeType);
        if (!full.success()) {
            log.info("上传后提取跳过/失败: {} — {}", filename, full.error());
            return null;
        }
        // Decide once before publication. A null result can mean that a
        // publisher already wrote bytes and then lost its receipt.
        FileContentExtractor.DocKind kind = extractor.resolveKind(filename, mimeType);
        Path sidecar = full.hasText() && kind != FileContentExtractor.DocKind.TEXT
                ? writeSidecar(path, full.text())
                : maybeWriteSidecar(path, filename, mimeType, full);
        return Objects.isNull(sidecar) ? null : sidecar.toAbsolutePath().toString();
    }

    public boolean isOwnedPath(Long userId, Path path) {
        try {
            requireOwnedFile(userId, path);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public List<String> validateRefs(Long userId, List<FileRef> refs) {
        List<String> errors = new ArrayList<>();
        if (Objects.isNull(refs)) {
            return errors;
        }
        for (FileRef ref : refs) {
            if (Objects.isNull(ref) || StringUtils.isBlank(ref.getFilePath())) {
                errors.add("空文件引用");
                continue;
            }
            try {
                Path p = Paths.get(ref.getFilePath()).toAbsolutePath().normalize();
                requireOwnedFile(userId, p);
            } catch (Exception rejected) {
                errors.add("非法路径: " + ref.getFilename());
            }
        }
        return errors;
    }

    private ExtractResult extractFull(Long userId, Path path, String filename, String mime) {
        try {
            OwnedFile before = requireOwnedFile(userId, path);
            int limit = readLimit();
            byte[] data;
            try (var input = Files.newInputStream(before.path(), LinkOption.NOFOLLOW_LINKS)) {
                data = input.readNBytes(limit + 1);
            }
            if (data.length > limit) throw new IOException("上传文档在读取期间超过提取字节上限");
            requireUnchanged(before, requireOwnedFile(userId, path), data.length);
            // Recheck ownership after the bounded read, before handing any bytes
            // to a parser. Revalidate again when parsing completes so a changed
            // source cannot be represented as its current version or sidecar.
            ExtractResult result = extractor.extractFullRaw(filename, mime, data);
            requireUnchanged(before, requireOwnedFile(userId, path), data.length);
            return result;
        } catch (Exception e) {
            return ExtractResult.fail(null, "读取失败: " + e.getMessage());
        }
    }

    private int readLimit() throws IOException {
        if (maxExtractBytes <= 0) throw new IOException("文档提取字节预算无效");
        return (int) Math.min(MAX_UPLOAD_READ_BYTES, maxExtractBytes);
    }

    /**
     * Java pathname checks are compatibility protections, not a descriptor-based
     * writer/reader proof. Every existing ancestor is canonical and non-link;
     * directories and file identity are pinned across reading and parsing.
     */
    private OwnedFile requireOwnedFile(Long userId, Path requested) throws IOException {
        if (userId == null || userId <= 0 || requested == null)
            throw new IOException("上传文档需要有效用户和文件路径");
        Path uploads = mediaStorage.uploadsDir().toAbsolutePath().normalize();
        Path ownerRoot = uploads.resolve(Long.toString(userId)).normalize();
        Path path = requested.toAbsolutePath().normalize();
        if (!path.startsWith(ownerRoot) || path.equals(ownerRoot))
            throw new IOException("上传文档不属于当前用户");
        List<DirectoryPin> directories = new ArrayList<>();
        Path current = ownerRoot.getRoot();
        if (current == null) throw new IOException("上传根路径无效");
        directories.add(pinDirectory(current));
        for (Path segment : current.relativize(path.getParent())) {
            current = current.resolve(segment);
            directories.add(pinDirectory(current));
        }
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || !path.toRealPath().equals(path))
            throw new IOException("上传文档必须是规范路径下的普通文件，禁止链接");
        if (attributes.size() > readLimit()) throw new IOException("上传文档超过提取字节上限");
        return new OwnedFile(path, List.copyOf(directories), attributes);
    }

    private static DirectoryPin pinDirectory(Path directory) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || !directory.toRealPath().equals(directory))
            throw new IOException("上传文档目录必须预先存在且不能是链接");
        return new DirectoryPin(directory, attributes.fileKey(), attributes.creationTime());
    }

    private static void requireUnchanged(OwnedFile before, OwnedFile after, int readBytes) throws IOException {
        BasicFileAttributes a = before.attributes(), b = after.attributes();
        if (!before.path().equals(after.path()) || !before.directories().equals(after.directories())
                || !Objects.equals(a.fileKey(), b.fileKey()) || !a.creationTime().equals(b.creationTime())
                || !a.lastModifiedTime().equals(b.lastModifiedTime()) || a.size() != b.size() || b.size() != readBytes)
            throw new IOException("上传文档或所属目录在提取期间发生变化");
    }

    private record DirectoryPin(Path path, Object fileKey, java.nio.file.attribute.FileTime createdAt) { }
    private record OwnedFile(Path path, List<DirectoryPin> directories, BasicFileAttributes attributes) { }

    private Path maybeWriteSidecar(Path original, String filename, String mime, ExtractResult full) {
        if (!full.success() || !full.hasText()) {
            return null;
        }
        FileContentExtractor.DocKind kind = extractor.resolveKind(filename, mime);
        boolean officeOrPdf = kind == FileContentExtractor.DocKind.PDF
                || kind == FileContentExtractor.DocKind.DOCX
                || kind == FileContentExtractor.DocKind.PPTX
                || kind == FileContentExtractor.DocKind.XLSX;
        boolean largeText = full.originalChars() >= sidecarThresholdChars;
        if (!officeOrPdf && !largeText) {
            return null;
        }

        // A pre-existing pathname is not proof that the sidecar belongs to this
        // source/version or that its publication passed the durable boundary.
        return writeSidecar(original, full.text());
    }

    private Path writeSidecar(Path original, String fullText) {
        try {
            Path sidecar = mediaStorage.writeUploadSidecar(original, fullText);
            log.info("已写提取侧车: {} ({} chars)", sidecar, fullText.length());
            return sidecar;
        } catch (Exception e) {
            log.warn("写侧车失败: {}", original, e);
            return null;
        }
    }

    public static Path sidecarPathFor(Path original) {
        return original.getParent().resolve(original.getFileName().toString() + ".extracted.txt");
    }
}
