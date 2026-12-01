package com.miniagent.config.service;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;

import com.miniagent.agent.web.UploadedDocumentService;
import com.miniagent.agent.web.MultimodalMedia;
import com.miniagent.config.entity.FileUpload;
import com.miniagent.config.repository.FileUploadRepository;
import com.miniagent.config.storage.MediaStorage;
import com.miniagent.common.io.AtomicFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.Objects;
import java.util.Locale;
import java.util.regex.Pattern;
import java.security.MessageDigest;
import java.util.HexFormat;

@Service
public class FileStorageService {

    private static final Logger log = LoggerFactory.getLogger(FileStorageService.class);

    @Autowired
    private FileUploadRepository fileUploadRepository;
    @Lazy
    @Autowired
    private UploadedDocumentService uploadedDocumentService;
    @Autowired
    private MediaStorage mediaStorage;
    @Autowired
    private ObjectProvider<UploadMalwareScanner> malwareScanners;
    private Path baseDir;

    @org.springframework.beans.factory.annotation.Value("${file.upload.max-size:734003200}")
    private long maxUploadSizeBytes = 734_003_200L;
    @org.springframework.beans.factory.annotation.Value("${file.extract.max-bytes:52428800}")
    private long maxExtractBytes = 52_428_800L;
    @org.springframework.beans.factory.annotation.Value("${file.upload.antivirus.required:false}")
    private boolean antivirusRequired;

    private static final Pattern SAFE_EXTENSION = Pattern.compile("\\.[a-z0-9]{1,10}");

    @PostConstruct
    private void initAutowiredComputed() {
        this.baseDir = mediaStorage.uploadsDir();
    }

    public FileUpload saveFile(Long userId, String sessionId, String originalFilename,
                               String mimeType, String base64Content) {
        if (base64Content == null) {
            throw new IllegalArgumentException("file content required");
        }
        long maxEncodedChars = ((maxUploadSizeBytes + 2) / 3) * 4;
        if (base64Content.length() > maxEncodedChars) {
            throw new IllegalArgumentException("file exceeds configured size limit");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(base64Content);
            if (decoded.length > maxUploadSizeBytes) {
                throw new IllegalArgumentException("file exceeds configured size limit");
            }
            return saveFile(userId, sessionId, originalFilename, mimeType, decoded);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to save file for user {}", userId, e);
            throw new RuntimeException("File save failed: " + e.getMessage(), e);
        }
    }

    /**
     * 上传落盘。按流写入，不把整个文件再编码成 Base64。
     * 大于 {@code file.extract.max-bytes} 的文档只保存，不抽全文进上下文。
     */
    public FileUpload saveUploaded(Long userId, String sessionId, String originalFilename,
                                   String mimeType, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("file content required");
        }
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("userId required");
        }
        long reportedSize = file.getSize();
        if (reportedSize < 0 || reportedSize > maxUploadSizeBytes) {
            throw new IllegalArgumentException("file exceeds configured size limit");
        }
        Path staging = null;
        StagedSnapshot stagedSnapshot = null;
        BasicFileAttributes initialStagingIdentity = null;
        DirectorySnapshot ownerSnapshot = null;
        try {
            Path ownerDir = ensureOwnerDirectory(userId);
            ownerSnapshot = directorySnapshot(ownerDir);
            staging = Files.createTempFile(ownerDir, ".upload-staging-", ".tmp");
            initialStagingIdentity = Files.readAttributes(staging, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            long actualSize;
            MessageDigest inputDigest = sha256();
            try (InputStream in = new java.security.DigestInputStream(file.getInputStream(), inputDigest);
                    var out = Files.newOutputStream(staging,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                actualSize = copyBounded(in, out, maxUploadSizeBytes);
            }
            if (actualSize <= 0 || actualSize > maxUploadSizeBytes)
                throw new IllegalArgumentException("file exceeds configured size limit");
            stagedSnapshot = snapshotStaged(staging, actualSize);
            if (!stagedSnapshot.sha256().equals(HexFormat.of().formatHex(inputDigest.digest())))
                throw new IOException("staged upload differs from the bounded input stream");
            UploadContentInspector.Inspection inspection;
            try (InputStream probe = Files.newInputStream(staging, LinkOption.NOFOLLOW_LINKS)) {
                inspection = UploadContentInspector.inspect(originalFilename, mimeType, readHead(probe));
            }
            requireAccepted(inspection);
            scanIfRequired(new BoundedScanInput(Files.newInputStream(staging, LinkOption.NOFOLLOW_LINKS), actualSize));
            verifyStaging(staging, stagedSnapshot);
            requireDirectorySnapshot(ownerDir, ownerSnapshot);
            Path filePath = allocateStoredPath(ownerDir, originalFilename);
            publishStaged(staging, filePath, stagedSnapshot, ownerSnapshot);
            try {
                return persistUpload(userId, sessionId, originalFilename, mimeType,
                        filePath, actualSize);
            } catch (RuntimeException metadataFailure) {
                throw new IllegalStateException("OUTCOME_UNKNOWN: upload bytes were published but metadata persistence failed; reconcile before retrying",
                        metadataFailure);
            }
        } catch (AtomicFiles.PublicationOutcomeUnknownException unknown) {
            throw new IllegalStateException(unknown.getMessage(), unknown);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to save file for user {}", userId, e);
            throw new RuntimeException("File save failed: " + e.getMessage(), e);
        } finally {
            if (staging != null) {
                try {
                    if (ownerSnapshot != null) requireDirectorySnapshot(staging.getParent(), ownerSnapshot);
                    BasicFileAttributes actual = Files.readAttributes(staging, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (initialStagingIdentity != null && sameIdentity(initialStagingIdentity, actual))
                        Files.deleteIfExists(staging);
                    else log.warn("上传临时文件身份变化，保留以供核验: {}", staging);
                } catch (IOException cleanup) {
                    log.warn("上传临时文件清理失败，结果需核验: {}", staging, cleanup);
                }
            }
        }
    }

    /** Byte-oriented overload used by internal callers and tests; avoids needless base64 copies. */
    public FileUpload saveFile(Long userId, String sessionId, String originalFilename,
                               String mimeType, byte[] data) {
        try {
            if (userId == null || userId <= 0) {
                throw new IllegalArgumentException("userId required");
            }
            if (data == null || data.length == 0) {
                throw new IllegalArgumentException("file content required");
            }
            if (data.length > maxUploadSizeBytes) {
                throw new IllegalArgumentException("file exceeds configured size limit");
            }
            data = toUtf8IfText(data, originalFilename, mimeType);
            if (data.length > maxUploadSizeBytes) throw new IllegalArgumentException("file exceeds configured size limit");
            UploadContentInspector.Inspection inspection = UploadContentInspector.inspect(
                    originalFilename, mimeType, data);
            requireAccepted(inspection);
            scanIfRequired(new ByteArrayInputStream(data));
            if (baseDir == null) {
                throw new IllegalStateException("file storage is not initialized");
            }
            Path userDir = ensureOwnerDirectory(userId);
            Path filePath = allocateStoredPath(userDir, originalFilename);
            publishBytes(filePath, data);
            try {
                return persistUpload(userId, sessionId, originalFilename, mimeType, filePath, data.length);
            } catch (RuntimeException metadataFailure) {
                throw new IllegalStateException("OUTCOME_UNKNOWN: upload bytes were published but metadata persistence failed; reconcile before retrying",
                        metadataFailure);
            }
        } catch (AtomicFiles.PublicationOutcomeUnknownException unknown) {
            throw new IllegalStateException(unknown.getMessage(), unknown);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to save file for user {}", userId, e);
            throw new RuntimeException("File save failed: " + e.getMessage(), e);
        }
    }

    private Path ensureOwnerDirectory(Long userId) throws IOException {
        if (userId == null || userId <= 0) throw new IllegalArgumentException("userId required");
        if (baseDir == null) throw new IllegalStateException("file storage is not initialized");
        Path root = baseDir.toAbsolutePath().normalize();
        DirectorySnapshot rootSnapshot = directorySnapshot(root);
        Path owner = root.resolve(Long.toString(userId)).normalize();
        if (!owner.getParent().equals(root)) throw new IOException("invalid owner path");
        try { Files.createDirectory(owner); }
        catch (java.nio.file.FileAlreadyExistsException exists) { /* validate below */ }
        requireDirectorySnapshot(root, rootSnapshot);
        directorySnapshot(owner);
        return owner;
    }

    /** Package-private name hook permits deterministic collision tests without changing production randomness. */
    String storedFilename(String originalFilename) { return UUID.randomUUID() + safeExtension(originalFilename); }

    private Path allocateStoredPath(Path owner, String originalFilename) throws IOException {
        directorySnapshot(owner);
        Path target = owner.resolve(storedFilename(originalFilename)).normalize();
        if (!target.getParent().equals(owner)) throw new IOException("invalid upload filename");
        return target;
    }

    private void publishBytes(Path target, byte[] bytes) throws IOException {
        final byte[] frozen = bytes.clone();
        DirectorySnapshot parent = directorySnapshot(target.getParent());
        AtomicFiles.writeNewExistingParent(target, out -> {
            requireDirectorySnapshot(target.getParent(), parent);
            out.write(frozen);
            requireDirectorySnapshot(target.getParent(), parent);
        });
        verifyPublishedSize(target, frozen.length);
    }

    private void publishStaged(Path staging, Path target, StagedSnapshot expected,
                               DirectorySnapshot parent) throws IOException {
        AtomicFiles.writeNewExistingParent(target, out -> {
            requireDirectorySnapshot(target.getParent(), parent);
            verifyStaging(staging, expected);
            MessageDigest digest = sha256();
            try (InputStream in = Files.newInputStream(staging, LinkOption.NOFOLLOW_LINKS)) {
                long count = copyBounded(new java.security.DigestInputStream(in, digest), out, maxUploadSizeBytes);
                if (count != expected.attributes().size()
                        || !HexFormat.of().formatHex(digest.digest()).equals(expected.sha256()))
                    throw new IOException("staged upload changed during publication");
            }
            requireDirectorySnapshot(target.getParent(), parent);
            if (!sameVersion(expected.attributes(), Files.readAttributes(staging, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS))) throw new IOException("staged upload identity changed");
        });
        verifyPublishedSize(target, expected.attributes().size());
    }

    private static void verifyPublishedSize(Path target, long expectedSize) throws IOException {
        try {
            if (Files.size(target) != expectedSize) throw new IOException("published size differs");
        } catch (IOException | RuntimeException unconfirmed) {
            throw new IOException("OUTCOME_UNKNOWN: upload publication could not be verified; reconcile before retrying", unconfirmed);
        }
    }

    private static long copyBounded(InputStream input, OutputStream output, long limit) throws IOException {
        if (limit <= 0) throw new IOException("upload limit must be positive");
        byte[] buffer = new byte[8192];
        long count = 0;
        while (true) {
            int n = input.read(buffer, 0, (int) Math.min(buffer.length, limit - count + 1));
            if (n < 0) return count;
            if (n == 0) continue;
            count += n;
            if (count > limit) throw new IOException("file exceeds configured size limit");
            output.write(buffer, 0, n);
        }
    }

    /** The scanner cannot consume a growing staged file past the frozen input size. */
    private static final class BoundedScanInput extends java.io.FilterInputStream {
        private long remaining;
        BoundedScanInput(InputStream input, long size) { super(input); remaining = size; }
        @Override public int read() throws IOException {
            int value = in.read();
            if (value < 0) return -1;
            if (remaining == 0) throw new IOException("staged upload grew during malware scan");
            remaining--;
            return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) return 0;
            int count = in.read(bytes, offset, (int) Math.min(length, remaining + 1));
            if (count < 0) return -1;
            if (count > remaining) throw new IOException("staged upload grew during malware scan");
            remaining -= count;
            return count;
        }
        @Override public long skip(long count) throws IOException {
            if (count <= 0) return 0;
            byte[] scratch = new byte[(int) Math.min(8192, count)];
            long skipped = 0;
            while (skipped < count) {
                int read = read(scratch, 0, (int) Math.min(scratch.length, count - skipped));
                if (read < 0) break;
                skipped += read;
            }
            return skipped;
        }
        @Override public int available() throws IOException { return (int) Math.min(in.available(), remaining); }
        @Override public boolean markSupported() { return false; }
        @Override public void mark(int readLimit) { }
        @Override public void reset() throws IOException { throw new IOException("scan stream is forward only"); }
    }

    private static StagedSnapshot snapshotStaged(Path path, long expectedSize) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.size() != expectedSize)
            throw new IOException("staged upload is not a stable regular file");
        String hash = hashStaged(path, expectedSize);
        if (!sameVersion(attributes, Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)))
            throw new IOException("staged upload changed while hashing");
        return new StagedSnapshot(attributes, hash);
    }

    private static void verifyStaging(Path path, StagedSnapshot expected) throws IOException {
        StagedSnapshot actual = snapshotStaged(path, expected.attributes().size());
        if (!sameVersion(expected.attributes(), actual.attributes()) || !expected.sha256().equals(actual.sha256()))
            throw new IOException("staged upload changed after inspection or scan");
    }

    private static String hashStaged(Path path, long expectedSize) throws IOException {
        MessageDigest hash = sha256();
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            long size = copyBounded(new java.security.DigestInputStream(in, hash), OutputStream.nullOutputStream(), expectedSize);
            if (size != expectedSize) throw new IOException("staged upload size changed while hashing");
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static boolean sameVersion(BasicFileAttributes before, BasicFileAttributes after) {
        return after.isRegularFile() && !after.isSymbolicLink() && before.size() == after.size()
                && Objects.equals(before.fileKey(), after.fileKey())
                && before.lastModifiedTime().equals(after.lastModifiedTime())
                && before.creationTime().equals(after.creationTime());
    }

    private static boolean sameIdentity(BasicFileAttributes before, BasicFileAttributes after) {
        return after.isRegularFile() && !after.isSymbolicLink()
                && Objects.equals(before.fileKey(), after.fileKey())
                && before.creationTime().equals(after.creationTime());
    }

    private static DirectorySnapshot directorySnapshot(Path directory) throws IOException {
        Path canonical = directory.toAbsolutePath().normalize();
        BasicFileAttributes attributes = Files.readAttributes(canonical, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || !canonical.toRealPath().equals(canonical))
            throw new IOException("upload directory must be an existing unlinked canonical directory");
        return new DirectorySnapshot(attributes.fileKey(), attributes.creationTime());
    }

    private static void requireDirectorySnapshot(Path directory, DirectorySnapshot expected) throws IOException {
        if (!expected.equals(directorySnapshot(directory))) throw new IOException("upload directory identity changed");
    }

    private byte[] toUtf8IfText(byte[] data, String filename, String mime) {
        return isTextFile(filename, mime) ? toUtf8(data.clone()) : data.clone();
    }

    private record DirectorySnapshot(Object fileKey, java.nio.file.attribute.FileTime createdAt) { }
    private record StagedSnapshot(BasicFileAttributes attributes, String sha256) { }

    private FileUpload persistUpload(Long userId, String sessionId, String originalFilename,
                                     String mimeType, Path filePath, long size) {
        FileUpload fileUpload = new FileUpload();
        fileUpload.setUserId(userId);
        fileUpload.setOriginalFilename(originalFilename);
        fileUpload.setStoredFilename(filePath.getFileName().toString());
        fileUpload.setMimeType(mimeType);
        fileUpload.setFileSize(size);
        fileUpload.setFilePath(filePath.toAbsolutePath().toString());
        fileUpload.setSessionId(sessionId);
        boolean nativeMedia = MultimodalMedia.isNativeMedia(originalFilename, mimeType);
        if (!nativeMedia && size <= maxExtractBytes) {
            try {
                String sidecar = uploadedDocumentService.extractAndWriteSidecar(
                        userId, filePath, originalFilename, mimeType);
                fileUpload.setExtractedTextPath(sidecar);
            } catch (Exception e) {
                log.warn("上传后文本提取失败（文件已保存）: {}", originalFilename, e);
            }
        } else if (!nativeMedia) {
            log.info("文件超过提取上限，仅落盘不抽全文: {} bytes={}", originalFilename, size);
        }
        return fileUploadRepository.save(fileUpload);
    }

    /** Keep only a short, single, alphanumeric extension from a client filename. */
    public static String safeExtension(String originalFilename) {
        if (originalFilename == null || originalFilename.isBlank()
                || originalFilename.indexOf('/') >= 0 || originalFilename.indexOf('\\') >= 0) {
            return "";
        }
        String name = originalFilename.trim();
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        String ext = name.substring(dot).toLowerCase(Locale.ROOT);
        return SAFE_EXTENSION.matcher(ext).matches() ? ext : "";
    }

    public List<FileUpload> getUserFiles(Long userId) {
        return fileUploadRepository.findByUserId(userId);
    }

    public List<FileUpload> getUserSessionFiles(Long userId, String sessionId) {
        return fileUploadRepository.findByUserIdAndSessionId(userId, sessionId);
    }

    /**
     * Erase all durable upload bytes owned by one user. Paths from the database are
     * treated as untrusted metadata and must remain below the configured media root;
     * an unexpected legacy path fails closed instead of deleting an arbitrary file.
     */
    @org.springframework.transaction.annotation.Transactional
    public void eraseUserUploads(long userId) {
        if (userId <= 0 || baseDir == null) {
            throw new IllegalArgumentException("有效用户与上传存储根是擦除的必要条件");
        }
        Path root = baseDir.toAbsolutePath().normalize();
        List<FileUpload> uploads = fileUploadRepository.findByUserId(userId);
        for (FileUpload upload : uploads) {
            deleteOwnedUploadPath(root, upload.getFilePath());
            deleteOwnedUploadPath(root, upload.getExtractedTextPath());
        }
        fileUploadRepository.deleteAll(uploads);
        Path userDir = root.resolve(String.valueOf(userId)).normalize();
        if (userDir.startsWith(root) && !userDir.equals(root)) {
            try {
                Files.deleteIfExists(userDir);
            } catch (IOException e) {
                throw new IllegalStateException("用户上传目录仍有未清理文件", e);
            }
        }
    }

    private static void deleteOwnedUploadPath(Path root, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return;
        Path path = Path.of(rawPath).toAbsolutePath().normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IllegalStateException("上传记录路径越过媒体存储根，已拒绝自动删除");
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new IllegalStateException("无法删除用户上传文件", e);
        }
    }

    public Path getBaseDir() {
        return baseDir;
    }

    private void requireAccepted(UploadContentInspector.Inspection inspection) {
        if (inspection == null || !inspection.accepted()) {
            throw new IllegalArgumentException(inspection == null
                    ? "无法确认上传内容类型" : inspection.reason());
        }
    }

    private void scanIfRequired(InputStream input) throws IOException {
        try (InputStream stream = input) {
            UploadMalwareScanner scanner = malwareScanners == null
                    ? null : malwareScanners.getIfAvailable();
            if (scanner == null) {
                if (antivirusRequired) {
                    throw new IllegalStateException(
                            "上传病毒扫描器未配置；生产环境必须启用 ClamAV 或其它受信扫描器");
                }
                return;
            }
            UploadMalwareScanner.ScanResult result = scanner.scan(stream);
            if (result == null || !result.clean()) {
                throw new IllegalArgumentException("上传被恶意软件扫描拒绝");
            }
        }
    }

    private static byte[] readHead(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        byte[] buffer = new byte[512];
        int remaining = buffer.length;
        while (remaining > 0) {
            int read = input.read(buffer, buffer.length - remaining, remaining);
            if (read < 0) break;
            if (read == 0) continue;
            out.write(buffer, buffer.length - remaining, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private boolean isTextFile(String filename, String mimeType) {
        if (Objects.nonNull(mimeType) && (mimeType.startsWith("text/") || mimeType.contains("json")
                || mimeType.contains("xml") || mimeType.contains("javascript")
                || mimeType.contains("markdown"))) {
            return true;
        }
        if (Objects.isNull(filename)) {
            return false;
        }
        String lower = filename.toLowerCase();
        String[] exts = {".txt", ".text", ".csv", ".tsv", ".json", ".jsonl", ".md", ".markdown", ".rst",
                ".xml", ".xhtml", ".xsd", ".xsl", ".xslt", ".html", ".htm", ".svg",
                ".css", ".scss", ".less", ".js", ".mjs", ".cjs", ".jsx", ".ts", ".tsx", ".vue",
                ".py", ".ipynb", ".java", ".kt", ".kts", ".go", ".rs", ".c", ".h", ".cc", ".cpp", ".hpp",
                ".cs", ".php", ".rb", ".swift", ".sql", ".sh", ".bash", ".zsh", ".bat", ".cmd", ".ps1",
                ".yml", ".yaml", ".toml", ".ini", ".cfg", ".conf", ".properties", ".env", ".log"};
        for (String e : exts) {
            if (lower.endsWith(e)) {
                return true;
            }
        }
        return false;
    }

    private byte[] toUtf8(byte[] data) {
        String utf8 = new String(data, StandardCharsets.UTF_8);
        if (!utf8.contains("\ufffd")) {
            return data;
        }
        try {
            String gbk = new String(data, Charset.forName("GBK"));
            if (!gbk.contains("\ufffd")) {
                return gbk.getBytes(StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {}
        return data;
    }
}
