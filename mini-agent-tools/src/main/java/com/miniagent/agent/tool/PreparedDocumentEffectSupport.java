package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AtomicFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Prepared publication for the document tools. Rendering never receives a
 * writable target. The Java pathname publisher is compatibility-only; strict
 * execution stays closed until a fenced, descriptor-relative writer exists.
 */
final class PreparedDocumentEffectSupport {
    @FunctionalInterface
    interface Renderer { byte[] render(byte[] original) throws Exception; }

    private PreparedDocumentEffectSupport() { }

    static void requirePreparationScope(EffectExecutionContext context) {
        DocumentResourceBudget.requireActive();
        CallScope.capture(context);
    }

    static PreparedEffectAction prepare(EffectExecutionContext context, String requestedPath,
                                        boolean mustExist, Renderer renderer) {
        return prepare(context, requestedPath, mustExist, renderer, Function.identity());
    }

    static PreparedEffectAction prepare(EffectExecutionContext context, String requestedPath,
                                        boolean mustExist, Renderer renderer,
                                        Function<String, String> successJsonDecorator) {
        Objects.requireNonNull(context, "context");
        if (context.required()) return reject(context, ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                "严格文件安全模式缺少受支持的句柄相对写入后端，已在文档准备前拒绝");
        final Path target;
        final CallScope scope;
        final List<DirectoryPin> directories;
        final TargetSnapshot original;
        final byte[] after;
        final EffectContract contract;
        final EffectObserver.Snapshot before;
        try {
            DocumentResourceBudget.requireActive();
            scope = CallScope.capture(context);
            if (requestedPath == null || requestedPath.isBlank()) throw new SecurityException("文档路径不能为空");
            target = BuiltinTools.resolveOutputPath(requestedPath).toAbsolutePath().normalize();
            if (!target.startsWith(context.workspace().root()) || target.equals(context.workspace().root()))
                throw new SecurityException("文档目标不在本次授权工作区内");
            directories = pinDirectories(context.workspace().root(), target.getParent());
            original = snapshot(target);
            if (mustExist && !original.exists()) return reject(context, ToolErrorCode.NOT_FOUND, "文档文件不存在");
            // The renderer sees a copy, and the action retains only frozen bytes.
            byte[] rendered = Objects.requireNonNull(renderer, "renderer").render(original.bytes().clone());
            if (rendered == null || rendered.length > DocumentResourceBudget.MAX_OUTPUT_BYTES)
                return reject(context, ToolErrorCode.CONFLICT, "文档输出为空或超过安全字节上限");
            after = rendered.clone();
            DocumentResourceBudget.requireActive();
            requireDirectories(directories);
            if (!scope.matches(context) || !original.matches(snapshot(target)))
                return reject(context, ToolErrorCode.CONFLICT, "文档目标或授权在准备期间发生变化");
            if (original.exists() && MessageDigest.isEqual(original.bytes(), after))
                return reject(context, ToolErrorCode.CONFLICT, "文档新旧内容相同，未派发写入");
            contract = new EffectContract(context.workspace(),
                    context.workspace().root().relativize(target).toString().replace('\\', '/'),
                    true, sha256(after), EffectContract.newObservationNonce());
            before = context.observer().capture(contract);
            DocumentResourceBudget.requireActive();
            if (context.observer().authority() == EffectObserver.Authority.AUTHORITATIVE && !before.observed())
                return reject(context, ToolErrorCode.DEPENDENCY_UNAVAILABLE, "文档目标前置观测未能权威完成");
            if (before.observed() && (before.exists() != original.exists()
                    || original.exists() && !before.contentSha256().equals(sha256(original.bytes()))))
                return reject(context, ToolErrorCode.CONFLICT, "文档在前置观测期间发生变化");
        } catch (ToolExecutionDeadline.Expired elapsed) {
            return reject(context, ToolErrorCode.TIMEOUT, "文档准备已超过执行预算，未派发写入");
        } catch (SecurityException denied) {
            return reject(context, ToolErrorCode.PERMISSION_DENIED, "文档目标或认证工作区校验失败");
        } catch (Exception invalid) {
            if (Thread.currentThread().isInterrupted())
                return reject(context, ToolErrorCode.CANCELLED, "文档准备已取消，未派发写入");
            return reject(context, ToolErrorCode.INVALID_ARGUMENT,
                    "无法准备文档：" + Objects.toString(invalid.getMessage(), "输入或目标无效"));
        }
        return new PreparedEffectAction(contract, context.observer(), before, () -> {
            try {
                DocumentResourceBudget.requireActive();
                if (!scope.matches(context)) throw new SecurityException("文档授权范围已变化");
                PathGuard.assertAllowed(target, "document dispatch");
                requireDirectories(directories);
                if (!original.matches(snapshot(target))) throw new IOException("文档在授权后被修改");
                AtomicFiles.writeExistingParent(target, output -> {
                    DocumentResourceBudget.requireActive();
                    output.write(after);
                    // A final readback check narrows pathname races, but is not
                    // claimed as a native writer or fencing proof.
                    requireDirectories(directories);
                    if (!scope.matches(context) || !original.matches(snapshot(target)))
                        throw new IOException("文档在提交前发生变化");
                    DocumentResourceBudget.requireActive();
                });
                String successJson = "{\"success\":true,\"path\":\""
                        + BuiltinTools.jsonEscape(target.toString().replace('\\', '/'))
                        + "\",\"size\":" + after.length + "}";
                return ToolResult.success(Objects.requireNonNullElse(successJsonDecorator,
                        Function.<String>identity()).apply(successJson));
            } catch (Exception uncertain) {
                return ToolResult.unknown("文档已进入受控派发阶段但结果无法确认，请核验实际文件状态", null);
            }
        }, null, () -> { });
    }

    private static PreparedEffectAction reject(EffectExecutionContext context, ToolErrorCode code, String message) {
        return PreparedEffectAction.reject(context.observer(), ToolResult.failure(code, message, false));
    }

    private static TargetSnapshot snapshot(Path target) throws IOException {
        final BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return new TargetSnapshot(false, null, new byte[0]);
        }
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || !target.toRealPath().equals(target))
            throw new SecurityException("文档目标必须是普通文件，不能是链接");
        try {
            Object links = Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (!(links instanceof Number number) || number.longValue() != 1)
                throw new SecurityException("不允许改写具有硬链接别名的文档");
        } catch (UnsupportedOperationException unsupported) {
            // Other platforms retain compatibility-only pathname checks. They
            // do not gain authority; strict execution was rejected above.
        }
        byte[] bytes = DocumentResourceBudget.readStableFile(target);
        BasicFileAttributes after = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sameVersion(attributes, after)) throw new IOException("文档在读取期间发生变化");
        return new TargetSnapshot(true, attributes, bytes);
    }

    private static List<DirectoryPin> pinDirectories(Path root, Path parent) throws IOException {
        if (parent == null || !parent.startsWith(root)) throw new SecurityException("文档父目录未授权");
        List<DirectoryPin> pins = new ArrayList<>();
        Path current = root;
        pins.add(pin(current));
        for (Path segment : root.relativize(parent)) {
            if (segment.toString().isEmpty()) continue;
            current = current.resolve(segment);
            pins.add(pin(current));
        }
        return List.copyOf(pins);
    }

    private static DirectoryPin pin(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || !path.toRealPath().equals(path))
            throw new SecurityException("文档父目录必须预先存在且不能是链接");
        return new DirectoryPin(path, attributes.fileKey(), attributes.creationTime());
    }

    private static void requireDirectories(List<DirectoryPin> pins) throws IOException {
        for (DirectoryPin expected : pins) {
            if (!expected.equals(pin(expected.path()))) throw new IOException("文档父目录身份发生变化");
        }
    }

    private static boolean sameVersion(BasicFileAttributes a, BasicFileAttributes b) {
        return a.isRegularFile() && b.isRegularFile() && a.size() == b.size()
                && Objects.equals(a.fileKey(), b.fileKey()) && a.lastModifiedTime().equals(b.lastModifiedTime())
                && a.creationTime().equals(b.creationTime());
    }

    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }

    private record DirectoryPin(Path path, Object fileKey, java.nio.file.attribute.FileTime createdAt) { }
    private record TargetSnapshot(boolean exists, BasicFileAttributes attributes, byte[] bytes) {
        boolean matches(TargetSnapshot other) {
            return exists == other.exists && (!exists || sameVersion(attributes, other.attributes)
                    && MessageDigest.isEqual(bytes, other.bytes));
        }
    }

    private record CallScope(OwnerContext owner, String session, String operationSession, Path root, String task) {
        static CallScope capture(EffectExecutionContext context) {
            if (!context.workspace().ownerId().equals(LocalFileEffectObserver.currentOwnerIdentity()))
                throw new SecurityException("文档认证用户不匹配");
            String session = WorkspaceContext.getSessionOverride();
            if (session == null || session.isBlank()) throw new SecurityException("文档缺少会话绑定");
            Path root = BuiltinTools.effectiveWorkspaceRoot().toAbsolutePath().normalize();
            if (!root.equals(context.workspace().root())) throw new SecurityException("文档工作区已变化");
            return new CallScope(OwnerContext.capture(), session, WorkspaceContext.getOperationRootSession(),
                    root, WorkspaceContext.getTaskOverride());
        }
        boolean matches(EffectExecutionContext context) { return equals(capture(context)); }
    }
}
