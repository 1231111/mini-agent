package com.miniagent.application;

import com.miniagent.agent.web.MultimodalMedia;
import com.miniagent.common.MessageConstants;
import com.miniagent.config.storage.MediaStorage;
import com.miniagent.web.dto.MediaRef;
import com.miniagent.web.dto.FileRef;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 多模态消息构建：图片/音视频/文件 → UserMessage。
 * 从 AgentChatApplicationService 提取而来。
 */
@Component
@Slf4j
public class MultimodalMessageBuilder {

    private static final int MAX_MEDIA_BYTES = 32 * 1024 * 1024;

    @Autowired
    private MediaStorage mediaStorage;

    @Value("${agent.multimodal.audio-max-bytes:36700160}")
    private long audioMaxBytes;
    @Value("${agent.multimodal.video-max-bytes:36700160}")
    private long videoMaxBytes;

    public List<String> saveImagesToDisk(String sessionId, List<String> imageDataUrls) {
        return mediaStorage.saveConversationImages(sessionId, imageDataUrls);
    }

    public List<String> copyMediaToConversation(Long userId, String sessionId, List<MediaRef> media) {
        try {
            requireOwner(userId);
            if (StringUtils.isBlank(sessionId)) throw new IOException("媒体会话标识为空");
            List<OwnedUpload> sources = new ArrayList<>();
            for (MediaRef ref : Optional.ofNullable(media).orElseGet(List::of)) {
                if (ref == null) throw new IOException("媒体引用为空");
                OwnedUpload source = pinOwnedUpload(userId, ref.getFilePath());
                if (source.attributes().size() > MAX_MEDIA_BYTES) throw new IOException("媒体超过32 MiB安全字节上限");
                sources.add(source);
            }
            List<String> keys = new ArrayList<>();
            List<MediaRef> references = Optional.ofNullable(media).orElseGet(List::of);
            for (int index = 0; index < sources.size(); index++) {
                OwnedUpload source = sources.get(index);
                requireUnchanged(source);
                String key = mediaStorage.copyUploadToConversation(sessionId, source.path(), references.get(index).getFilename());
                if (StringUtils.isBlank(key)) throw new IOException("媒体发布未返回已确认的引用");
                requireUnchanged(source);
                keys.add(key);
            }
            return keys;
        } catch (Exception failure) {
            // Earlier items may have committed. Never turn a partial/unknown
            // batch into an empty or shorter list that appears safe to retry.
            log.warn("复制音视频到会话未完成；保留已有结果供核验");
            throw new MediaStorage.MediaStorageException(
                    "MEDIA_COPY_OUTCOME_UNKNOWN: 媒体复制批次结果未知，禁止自动重试", failure);
        }
    }

    /** 引用已归属当前用户的上传文件，避免为历史卡片再复制一份大文件。 */
    public List<String> referenceFilesForConversation(Long userId, List<FileRef> files) {
        List<String> keys = new ArrayList<>();
        try { requireOwner(userId); }
        catch (IOException denied) {
            log.warn("记录上传文档附件拒绝：缺少认证用户");
            return keys;
        }
        for (FileRef ref : Optional.ofNullable(files).orElseGet(List::of)) {
            if (ref == null || StringUtils.isBlank(ref.getFilePath())) continue;
            try {
                Path src = resolveOwnedUpload(userId, ref.getFilePath());
                Path userRoot = mediaStorage.uploadsDir().resolve(String.valueOf(userId)).toAbsolutePath().normalize();
                if (!src.startsWith(userRoot)) throw new IOException("上传附件不属于当前用户目录");
                String displayName = StringUtils.defaultIfBlank(ref.getFilename(), src.getFileName().toString());
                keys.add("user-uploads/" + src.getFileName()
                        + "?name=" + URLEncoder.encode(displayName, StandardCharsets.UTF_8));
            } catch (Exception e) {
                log.warn("记录上传文档附件失败: {}", e.getMessage());
            }
        }
        return keys;
    }

    public UserMessage buildMultimodalUserMessage(Long userId, String userMessage, List<String> images,
                                                   List<String> savedImagePaths,
                                                   List<MediaRef> mediaRefs,
                                                   List<String> savedMediaPaths) {
        List<dev.langchain4j.data.message.Content> contents = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        if (StringUtils.isNotBlank(userMessage)) {
            text.append(userMessage);
        }
        Optional.ofNullable(savedImagePaths).filter(paths -> !paths.isEmpty()).ifPresent(paths -> {
            text.append(String.format(MessageConstants.CHAT_USER_UPLOADED_IMAGES, paths.size()));
            for (int i = 0; i < paths.size(); i++) {
                text.append(String.format(MessageConstants.CHAT_IMAGE_LOCAL_PATH, i + 1, paths.get(i)))
                        .append('\n');
            }
        });
        if (Objects.nonNull(mediaRefs) && !mediaRefs.isEmpty()) {
            text.append(MessageConstants.CHAT_USER_UPLOADED_MEDIA);
            for (int i = 0; i < mediaRefs.size(); i++) {
                MediaRef r = mediaRefs.get(i);
                String pathNote = (Objects.nonNull(savedMediaPaths) && i < savedMediaPaths.size())
                        ? savedMediaPaths.get(i)
                        : r.getFilePath();
                String label = MultimodalMedia.KIND_VIDEO.equals(r.getKind()) ? "视频" : "音频";
                text.append(String.format(MessageConstants.CHAT_MEDIA_LOCAL_PATH, label, pathNote))
                        .append('\n');
            }
        }
        contents.add(TextContent.from(text.toString()));
        if (Objects.nonNull(images))
            images.forEach(img -> contents.add(ImageContent.from(img)));
        if (Objects.nonNull(mediaRefs)) {
            for (MediaRef ref : mediaRefs) {
                try {
                    appendMediaContent(contents, userId, ref);
                } catch (Exception e) {
                    log.warn("加载音视频失败 {}: {}", ref.getFilename(), e.getMessage());
                    contents.add(TextContent.from("[媒体读取失败: " + ref.getFilename() + "]"));
                }
            }
        }
        return UserMessage.from(contents);
    }

    public void appendMediaContent(List<dev.langchain4j.data.message.Content> contents,
                                    Long userId, MediaRef ref) throws IOException {
        if (ref == null) throw new IOException("媒体引用为空");
        OwnedUpload source = pinOwnedUpload(userId, ref.getFilePath());
        String kind = Optional.ofNullable(ref.getKind())
                .orElseGet(() -> MultimodalMedia.kindOf(ref.getFilename(), ref.getMimeType()));
        if (!MultimodalMedia.KIND_VIDEO.equals(kind) && !MultimodalMedia.KIND_AUDIO.equals(kind))
            throw new IOException("不支持的音视频格式");
        long configured = MultimodalMedia.KIND_VIDEO.equals(kind) ? videoMaxBytes : audioMaxBytes;
        if (configured <= 0) throw new IOException("媒体读取预算无效");
        int limit = (int) Math.min(MAX_MEDIA_BYTES, configured);
        if (source.attributes().size() > limit) throw new IOException("媒体超过模型读取字节上限");
        requireUnchanged(source);
        byte[] bytes;
        try (InputStream input = openMediaInput(source.path())) {
            bytes = input.readNBytes(limit + 1);
        }
        if (bytes.length > limit) throw new IOException("媒体在读取期间超过模型读取字节上限");
        requireUnchanged(source);
        if (bytes.length != source.attributes().size()) throw new IOException("媒体在读取期间发生变化");
        String b64 = Base64.getEncoder().encodeToString(bytes);
        String mime = MultimodalMedia.mimeOf(ref.getFilename(), ref.getMimeType(), kind);
        if (MultimodalMedia.KIND_VIDEO.equals(kind))
            contents.add(VideoContent.from(b64, mime));
        else
            contents.add(AudioContent.from(b64, mime));
    }

    public Path resolveOwnedUpload(Long userId, String filePath) throws IOException {
        return pinOwnedUpload(userId, filePath).path();
    }

    /** Kept package-local so deterministic tests can exercise growth/replacement during the read. */
    InputStream openMediaInput(Path path) throws IOException {
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
    }

    private OwnedUpload pinOwnedUpload(Long userId, String filePath) throws IOException {
        requireOwner(userId);
        if (StringUtils.isBlank(filePath)) throw new IOException("媒体路径为空");
        Path root = mediaStorage.uploadsDir().toAbsolutePath().normalize();
        Path ownerRoot = root.resolve(userId.toString());
        Path path = mediaStorage.resolve(filePath).toAbsolutePath().normalize();
        if (!path.startsWith(ownerRoot) || path.equals(ownerRoot)) throw new IOException("媒体文件不属于当前用户上传目录");
        List<DirectoryPin> directories = new ArrayList<>();
        Path cursor = path.getRoot();
        if (cursor == null) throw new IOException("媒体路径必须是绝对路径");
        directories.add(pinDirectory(cursor));
        for (Path segment : cursor.relativize(path.getParent())) {
            cursor = cursor.resolve(segment);
            directories.add(pinDirectory(cursor));
        }
        BasicFileAttributes attributes = fileAttributes(path);
        OwnedUpload source = new OwnedUpload(path, List.copyOf(directories), attributes);
        requireUnchanged(source);
        return source;
    }

    private static void requireOwner(Long userId) throws IOException {
        if (userId == null || userId <= 0) throw new IOException("媒体读取需要有效的认证用户");
    }

    private static DirectoryPin pinDirectory(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink()
                || !path.toRealPath().equals(path)) throw new IOException("媒体目录身份无效或包含链接");
        return new DirectoryPin(path, attributes.fileKey(), attributes.creationTime());
    }

    private static BasicFileAttributes fileAttributes(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink()
                || !path.toRealPath().equals(path)) throw new IOException("媒体目标必须是无链接的普通文件");
        return attributes;
    }

    private static void requireUnchanged(OwnedUpload source) throws IOException {
        for (DirectoryPin expected : source.directories()) {
            if (!expected.equals(pinDirectory(expected.path()))) throw new IOException("媒体目录在读取期间被替换");
        }
        BasicFileAttributes current = fileAttributes(source.path());
        BasicFileAttributes expected = source.attributes();
        if (!Objects.equals(expected.fileKey(), current.fileKey())
                || !expected.creationTime().equals(current.creationTime())
                || !expected.lastModifiedTime().equals(current.lastModifiedTime())
                || expected.size() != current.size()) throw new IOException("媒体文件在读取期间被替换或修改");
    }

    private record DirectoryPin(Path path, Object fileKey, FileTime createdAt) { }
    private record OwnedUpload(Path path, List<DirectoryPin> directories, BasicFileAttributes attributes) { }

    public static String buildDisplayQuestion(String userMessage, int imageCount, int mediaCount) {
        String base = StringUtils.isNotBlank(userMessage)
                ? userMessage
                : (imageCount + mediaCount > 0
                ? MessageConstants.CHAT_MEDIA_PLACEHOLDER
                : "");
        StringBuilder sb = new StringBuilder(base);
        if (imageCount > 0) {
            sb.append(" 📷x").append(imageCount);
        }
        if (mediaCount > 0) {
            sb.append(" 🎙x").append(mediaCount);
        }
        return sb.toString();
    }
}
