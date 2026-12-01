package com.miniagent.agent.skill;

import com.miniagent.agent.tool.PathGuard;
import com.miniagent.common.SafeSegments;
import com.miniagent.common.io.AtomicFiles;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Skill 存储 - 扫描 skills 目录、解析 SKILL.md 前言、管理 CRUD
 *
 * 目录结构（对齐 hermes-agent）:
 *   ~/.mini-agent/skills/
 *   +-- my-skill/
 *   |   +-- SKILL.md           # 主文件（YAML 前言 + Markdown 指令）
 *   |   +-- references/        # 补充文档
 *   |   +-- templates/         # 模板
 *   +-- category/
 *       +-- another-skill/
 *           +-- SKILL.md
 */
public class SkillStore {

    public enum SkillFileStatus { FOUND, NOT_FOUND, PATH_REJECTED, READ_FAILED }
    public record SkillFileResult(SkillFileStatus status, String content) {}

    private static final Logger log = LoggerFactory.getLogger(SkillStore.class);

    /** Skills shipped by MiniAgent. Each is copied only on first install and never overwrites user edits. */
    private static final Map<String, String> BUNDLED_SKILLS = Map.of(
            "web-research", "builtin-skills/web-research/SKILL.md",
            "ai-news-briefing", "builtin-skills/ai-news-briefing/SKILL.md",
            "document-authoring", "builtin-skills/document-authoring/SKILL.md",
            "codebase-analysis", "builtin-skills/codebase-analysis/SKILL.md",
            "browser-workflow", "builtin-skills/browser-workflow/SKILL.md",
            "travel-search", "builtin-skills/travel-search/SKILL.md",
            "desktop-workflow", "builtin-skills/desktop-workflow/SKILL.md"
    );

    private final Path skillsDir;
    private final Object auditLock = new Object();
    private static final long MAX_AUDIT_BYTES = 4L * 1024 * 1024;

    private volatile List<Map<String, String>> cachedSkillList = Collections.emptyList();
    private volatile long lastScanTime = 0;
    private static final long CACHE_TTL_MS = 30_000;

    public SkillStore(Path skillsDir) {
        this.skillsDir = skillsDir;
        ensureDir(skillsDir);
        installBundledSkills();
        log.info("SkillStore initialized: skillsDir={}", skillsDir);
    }

    /**
     * Seed the starter skills into a fresh data directory. A marker is retained after a skill is
     * first considered so deleting a built-in skill stays deleted; existing skills are never replaced.
     */
    private void installBundledSkills() {
        Path stateDir = skillsDir.resolve(".builtin-state");
        for (Map.Entry<String, String> entry : BUNDLED_SKILLS.entrySet()) {
            String name = entry.getKey();
            Path marker = stateDir.resolve(name + ".seeded");
            if (Files.exists(marker)) continue;

            try {
                Path skillDir = PathGuard.resolveInside(skillsDir, "bundled skill install", name);
                Path skillFile = skillDir.resolve("SKILL.md");
                if (!Files.exists(skillFile)) {
                    try (InputStream source = SkillStore.class.getClassLoader()
                            .getResourceAsStream(entry.getValue())) {
                        if (source == null) {
                            log.warn("Bundled skill resource missing: {}", entry.getValue());
                            continue;
                        }
                        Files.createDirectories(skillDir);
                        Files.copy(source, skillFile);
                    }
                }
                Files.createDirectories(stateDir);
                Files.writeString(marker, "seeded\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException | SecurityException | IllegalArgumentException e) {
                // Optional defaults must not prevent the agent from starting or hide custom skills.
                log.warn("Unable to install bundled skill {}: {}", name, e.getMessage());
            }
        }
    }

    public Path getSkillsDir() {
        return skillsDir;
    }

    // ========== 查询 ==========

    public List<Map<String, String>> listSkills() {
        if (System.currentTimeMillis() - lastScanTime > CACHE_TTL_MS) {
            refreshCache();
        }
        return cachedSkillList;
    }

    public String getSkillListSummary() {
        List<Map<String, String>> skills = listSkills();
        if (skills.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("# Available Skills\n\n");
        for (Map<String, String> skill : skills) {
            sb.append("- ").append(skill.get("name"));
            String desc = skill.get("description");
            if (Objects.nonNull(desc) && !desc.isEmpty()) {
                sb.append(": ").append(desc);
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    public String viewSkill(String name) {
        Path skillMd = findSkillMd(name);
        if (Objects.isNull(skillMd)) {
            return null;
        }
        try {
            return Files.readString(skillMd, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Read skill failed: {}", name, e);
            return null;
        }
    }

    public String viewSkillFile(String name, String relativePath) {
        SkillFileResult result = readSkillFile(name, relativePath);
        return switch (result.status()) {
            case FOUND -> result.content();
            case PATH_REJECTED -> "Error: path traversal";
            case NOT_FOUND, READ_FAILED -> null;
        };
    }

    /** Typed variant for callers that must distinguish file text from legacy error sentinels. */
    public SkillFileResult readSkillFile(String name, String relativePath) {
        Path skillDir = findSkillDir(name);
        if (Objects.isNull(skillDir)) {
            return new SkillFileResult(SkillFileStatus.NOT_FOUND, null);
        }
        // 这里要支持多级（references/x.md），所以逐段过闸而不是整串判断：
        // 旧实现只做词法 startsWith，挡得住 `..` 但挡不住"技能包里放一个指向外部的 junction"。
        Path target;
        try {
            target = PathGuard.resolveRelative(skillDir, "skill file read", relativePath);
        } catch (SecurityException | IllegalArgumentException e) {
            log.warn("拒绝读取技能包内文件 {}/{}: {}", name, relativePath, e.getMessage());
            return new SkillFileResult(SkillFileStatus.PATH_REJECTED, null);
        }
        if (!Files.exists(target)) {
            return new SkillFileResult(SkillFileStatus.NOT_FOUND, null);
        }
        try {
            return new SkillFileResult(SkillFileStatus.FOUND,
                    Files.readString(target, StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.error("Read skill file failed: {}/{}", name, relativePath, e);
            return new SkillFileResult(SkillFileStatus.READ_FAILED, null);
        }
    }

    // ========== 管理 ==========

    @SuppressWarnings("unchecked")
    /* Package-private compatibility fixtures only. Model-facing mutation must use a prepared publisher. */
    Map<String, Object> createSkill(String name, String description, String content, String category) {
        Map<String, Object> result = new LinkedHashMap<>();
        String cleanName = sanitizeName(name);
        if (cleanName.isEmpty()) {
            result.put("success", false);
            result.put("error", "name cannot be empty");
            return result;
        }

        // 收口：category 此前是原样拼进路径的（name 有 sanitizeName 兜着，category 没有），
        // 于是 category="..\..\Users\x" 就能把 SKILL.md 写到 skills 目录之外。
        // 现在统一走 PathGuard.resolveInside：每段过 SafeSegments，拼完再按真实路径复核一次。
        Path skillDir;
        try {
            skillDir = PathGuard.resolveInside(skillsDir, "skill write", category, cleanName);
        } catch (SecurityException | IllegalArgumentException e) {
            result.put("success", false);
            result.put("error", e.getMessage());
            return result;
        }

        if (Files.exists(skillDir)) {
            auditResult(result, "CREATE_REJECTED", cleanName, content, false, "skill already exists");
            result.put("success", false);
            result.put("error", "skill already exists: " + cleanName);
            return result;
        }

        try {
            StringBuilder md = new StringBuilder();
            md.append("---\n");
            md.append("name: ").append(cleanName).append("\n");
            md.append("description: ").append(Optional.ofNullable(description).orElse("")).append("\n");
            md.append("---\n\n");
            if (Objects.nonNull(content) && !content.isEmpty()) {
                md.append(content);
            } else {
                md.append("# ").append(cleanName).append("\n\nAdd instructions here...\n");
            }
            String document = md.toString();
            String validationError = SkillContentPolicy.validateDocument(cleanName, description, document);
            if (validationError != null) {
                auditResult(result, "CREATE_REJECTED", cleanName, document, false, validationError);
                result.put("success", false);
                result.put("error", validationError);
                return result;
            }
            Files.createDirectories(skillDir);
            assertMutationTarget(skillDir.resolve("SKILL.md"), false, false);
            AtomicFiles.writeNewExistingParent(skillDir.resolve("SKILL.md"),
                    out -> out.write(document.getBytes(StandardCharsets.UTF_8)));
            refreshCache();
            result.put("success", true);
            result.put("name", cleanName);
            result.put("path", skillDir.toString());
            auditResult(result, "CREATE", cleanName, document, true, null);
        } catch (IOException e) {
            auditResult(result, "CREATE_FAILED", cleanName, content, false, e.getMessage());
            result.put("success", false);
            result.put("error", "create failed: " + e.getMessage());
        }
        return result;
    }

    Map<String, Object> editSkill(String name, String newContent) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (newContent == null || newContent.isBlank()) {
            String error = "content 不能为空";
            auditResult(result, "EDIT_REJECTED", name, newContent, false, error);
            result.put("success", false);
            result.put("error", error);
            return result;
        }
        Path skillMd = findSkillMd(name);
        if (Objects.isNull(skillMd)) {
            result.put("success", false);
            result.put("error", "skill not found: " + name);
            return result;
        }
        try {
            String existing = Files.readString(skillMd, StandardCharsets.UTF_8);
            int endOfFrontmatter = existing.indexOf("---", 3);
            String frontmatter = endOfFrontmatter > 0 ? existing.substring(0, endOfFrontmatter + 3) : "---\nname: " + name + "\n---";
            String updated = frontmatter + "\n\n" + newContent;
            String validationError = SkillContentPolicy.validateDocument(name, null, updated);
            if (validationError != null) {
                auditResult(result, "EDIT_REJECTED", name, updated, false, validationError);
                result.put("success", false);
                result.put("error", validationError);
                return result;
            }
            assertMutationTarget(skillMd, true, false);
            AtomicFiles.writeExistingParent(skillMd,
                    out -> out.write(updated.getBytes(StandardCharsets.UTF_8)));
            refreshCache();
            result.put("success", true);
            auditResult(result, "EDIT", name, updated, true, null);
        } catch (IOException e) {
            auditResult(result, "EDIT_FAILED", name, newContent, false, e.getMessage());
            result.put("success", false);
            result.put("error", "edit failed: " + e.getMessage());
        }
        return result;
    }

    Map<String, Object> patchSkill(String name, String oldText, String newText) {
        Map<String, Object> result = new LinkedHashMap<>();
        Path skillMd = findSkillMd(name);
        if (Objects.isNull(skillMd)) {
            result.put("success", false);
            result.put("error", "skill not found: " + name);
            return result;
        }
        String patchError = SkillContentPolicy.validatePatchText(oldText, "old_text");
        if (patchError == null) patchError = SkillContentPolicy.validatePatchText(newText, "new_text");
        if (patchError != null) {
            auditResult(result, "PATCH_REJECTED", name, newText, false, patchError);
            result.put("success", false);
            result.put("error", patchError);
            return result;
        }
        try {
            String content = Files.readString(skillMd, StandardCharsets.UTF_8);
            if (!content.contains(oldText)) {
                result.put("success", false);
                result.put("error", "text not found");
                return result;
            }
            String updated = content.replace(oldText, newText);
            String validationError = SkillContentPolicy.validateDocument(name, null, updated);
            if (validationError != null) {
                auditResult(result, "PATCH_REJECTED", name, updated, false, validationError);
                result.put("success", false);
                result.put("error", validationError);
                return result;
            }
            assertMutationTarget(skillMd, true, false);
            AtomicFiles.writeExistingParent(skillMd,
                    out -> out.write(updated.getBytes(StandardCharsets.UTF_8)));
            refreshCache();
            auditResult(result, "PATCH", name, updated, true, null);
            result.put("success", true);
        } catch (IOException e) {
            auditResult(result, "PATCH_FAILED", name, newText, false, e.getMessage());
            result.put("success", false);
            result.put("error", "patch failed: " + e.getMessage());
        }
        return result;
    }

    Map<String, Object> deleteSkill(String name) {
        Map<String, Object> result = new LinkedHashMap<>();
        Path skillDir = findSkillDir(name);
        if (Objects.isNull(skillDir)) {
            result.put("success", false);
            result.put("error", "skill not found: " + name);
            return result;
        }
        try {
            assertMutationTarget(skillDir, true, true);
            deleteRecursivelyNoFollow(skillDir);
            refreshCache();
            result.put("success", true);
            auditResult(result, "DELETE", name, "", true, null);
        } catch (IOException e) {
            auditResult(result, "DELETE_FAILED", name, "", false, e.getMessage());
            result.put("success", false);
            result.put("error", "delete failed: " + e.getMessage());
        }
        return result;
    }

    // ========== 内部方法 ==========

    private void refreshCache() {
        List<Map<String, String>> skills = new ArrayList<>();
        if (!Files.isDirectory(skillsDir)) {
            cachedSkillList = skills;
            lastScanTime = System.currentTimeMillis();
            return;
        }
        try (Stream<Path> stream = Files.walk(skillsDir, 3)) {
            stream.filter(p -> p.getFileName().toString().equals("SKILL.md"))
                  .forEach(skillMd -> {
                      requireActive();
                      Map<String, String> meta = parseMetadata(skillMd);
                      if (Objects.nonNull(meta)) {
                          Path skillDir2 = skillMd.getParent();
                          Path parentDir = skillDir2.getParent();
                          String category = "";
                          if (Objects.nonNull(parentDir) && !parentDir.equals(skillsDir)) {
                              category = parentDir.getFileName().toString();
                          }
                          meta.put("category", category);
                          skills.add(meta);
                      }
                  });
        } catch (IOException e) {
            log.error("Scan skills dir failed", e);
        }
        cachedSkillList = skills;
        lastScanTime = System.currentTimeMillis();
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> parseMetadata(Path skillMd) {
        try {
            String content = Files.readString(skillMd, StandardCharsets.UTF_8);
            if (!content.startsWith("---")) {
                return null;
            }
            int end = content.indexOf("---", 3);
            if (end < 0) {
                return null;
            }
            String yamlStr = content.substring(3, end).trim();
            Yaml yaml = new Yaml();
            Map<String, Object> frontmatter = yaml.load(yamlStr);
            if (Objects.isNull(frontmatter)) {
                return null;
            }

            String skillName = String.valueOf(frontmatter.getOrDefault("name", ""));
            if (skillName.isEmpty() || "null".equals(skillName)) {
                skillName = skillMd.getParent().getFileName().toString();
            }
            String desc = String.valueOf(frontmatter.getOrDefault("description", ""));
            if ("null".equals(desc)) {
                desc = "";
            }

            Map<String, String> meta = new LinkedHashMap<>();
            meta.put("name", skillName);
            meta.put("description", desc);
            meta.put("path", skillMd.getParent().toString());
            return meta;
        } catch (Exception e) {
            log.debug("Parse SKILL.md failed: {}", skillMd, e);
            return null;
        }
    }

    private Path findSkillMd(String name) {
        // 名字先过段校验：`../x`、`..\x`、绝对路径这类一律当作"找不到"。
        // 读(view)、改(edit/patch)、删(delete) 三条路都经由这里取路径，堵一处即堵三处。
        if (!SafeSegments.isValid(name)) {
            log.warn("技能名不合法，拒绝解析路径: {}", name);
            return null;
        }
        Path direct = PathGuard.resolveInside(skillsDir, "skill read", name).resolve("SKILL.md");
        if (Files.exists(direct)) {
            return direct;
        }

        try (Stream<Path> stream = Files.walk(skillsDir, 3)) {
            return stream.filter(p -> p.getFileName().toString().equals("SKILL.md"))
                         .filter(p -> {
                             Map<String, String> meta = parseMetadata(p);
                             return Objects.nonNull(meta) && name.equals(meta.get("name"));
                         })
                         .findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private Path findSkillDir(String name) {
        Path skillMd = findSkillMd(name);
        return Objects.nonNull(skillMd) ? skillMd.getParent() : null;
    }

    private static String sanitizeName(String name) {
        if (Objects.isNull(name)) {
            return "";
        }
        return name.toLowerCase()
                   .replaceAll("[^a-z0-9-]", "-")
                   .replaceAll("-{2,}", "-")
                   .replaceAll("^-|-$", "");
    }

    private static void ensureDir(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            // ignore
        }
    }

    private static void deleteRecursivelyNoFollow(Path dir) throws IOException {
        requireActive();
        if (Files.isSymbolicLink(dir)) throw new IOException("skill path contains a symbolic link");
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> stream = Files.list(dir)) {
                for (Path child : stream.toList()) {
                    deleteRecursivelyNoFollow(child);
                }
            }
        }
        Files.deleteIfExists(dir);
    }

    /** Check every mutation target as a canonical, non-link path under this store. */
    private void assertMutationTarget(Path target, boolean mustExist, boolean directoryTarget) throws IOException {
        requireActive();
        Path root = skillsDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !root.toRealPath().equals(root))
            throw new SecurityException("skill root is not a canonical directory");
        Path normalized = target.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || normalized.equals(root))
            throw new SecurityException("skill target is outside the skill root");
        Path parent = normalized.getParent();
        if (parent == null || Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                || !parent.toRealPath().equals(parent))
            throw new SecurityException("skill parent is not a canonical directory");
        if (mustExist) {
            boolean validType = directoryTarget
                    ? Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)
                    : Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS);
            if (Files.isSymbolicLink(normalized) || !validType || !normalized.toRealPath().equals(normalized))
                throw new SecurityException(directoryTarget
                        ? "skill target is not a canonical directory"
                        : "skill target is not a canonical regular file");
        } else if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(normalized.toString());
        }
    }

    private static void requireActive() {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("skill mutation cancelled");
        var deadline = com.miniagent.agent.tool.ToolExecutionDeadline.current();
        if (deadline != null) deadline.timeoutMillis(0);
    }

    /**
     * Append a compact, secret-free mutation record. The skill body is never
     * written to the audit stream; only its byte count and SHA-256 are kept so
     * an operator can correlate a change with a trace without exposing prompt
     * contents or credentials.
     */
    private void auditResult(Map<String, Object> result, String action, String name,
                             String content, boolean success, String reason) {
        String eventId = UUID.randomUUID().toString();
        String value = content == null ? "" : content;
        long bytes = value.getBytes(StandardCharsets.UTF_8).length;
        String line = "{\"eventId\":\"" + eventId + "\",\"at\":\"" + Instant.now()
                + "\",\"actor\":\"agent\",\"action\":\"" + jsonEscape(action)
                + "\",\"name\":\"" + jsonEscape(name) + "\",\"success\":" + success
                + ",\"bytes\":" + bytes + ",\"sha256\":\""
                + SkillContentPolicy.sha256(value) + "\""
                + (reason == null ? "" : ",\"reason\":\"" + jsonEscape(reason) + "\"") + "}\n";
        boolean persisted = true;
        try {
            synchronized (auditLock) {
                Path audit = skillsDir.resolve(".skill-audit.jsonl");
                assertMutationTarget(audit, Files.exists(audit, LinkOption.NOFOLLOW_LINKS), false);
                if (Files.exists(audit) && Files.size(audit) > MAX_AUDIT_BYTES) {
                    Path rotated = skillsDir.resolve(".skill-audit.jsonl.1");
                    if (Files.isSymbolicLink(rotated)) throw new IOException("skill audit rotation target is a symbolic link");
                    Files.move(audit, rotated, StandardCopyOption.REPLACE_EXISTING);
                }
                try (var out = Files.newOutputStream(audit, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (IOException | RuntimeException e) {
            persisted = false;
            log.error("Unable to persist skill audit event {} action={} name={}", eventId, action, name, e);
        }
        Map<String, Object> auditView = new LinkedHashMap<>();
        auditView.put("event_id", eventId);
        auditView.put("action", action);
        auditView.put("bytes", bytes);
        auditView.put("sha256", SkillContentPolicy.sha256(value));
        auditView.put("persisted", persisted);
        result.put("audit", auditView);
        if (!persisted) {
            result.put("success", false);
            result.put("error", "skill mutation may have committed but its audit receipt is unavailable; reconcile before retry");
        }
    }

    private static String jsonEscape(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n");
    }
}
