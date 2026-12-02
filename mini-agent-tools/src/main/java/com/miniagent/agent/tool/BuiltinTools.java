package com.miniagent.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.miniagent.agent.browser.BrowserService;
import com.miniagent.agent.browser.BrowserSessionIdentity;
import com.miniagent.agent.browser.BrowserUploadFiles;
import com.miniagent.agent.effect.EffectContract;
import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.effect.LocalFileEffectObserver;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.io.AtomicFiles;
import com.miniagent.agent.skill.SkillStore;
import com.miniagent.agent.skill.SkillMutationIntent;
import com.miniagent.agent.skill.SkillMutationPublisher;
import com.miniagent.agent.song.LyriaMusicService;
import com.miniagent.agent.song.MiniMaxMusicService;
import com.miniagent.agent.song.SongGenerationService;
import com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator;
import com.miniagent.agent.sandbox.managed.ManagedSandboxRequestFactory;
import com.miniagent.agent.sandbox.managed.SandboxInvocationContext;
import com.miniagent.agent.security.GuardedHttpClient;
import com.miniagent.agent.security.NetworkGuard;
import com.miniagent.common.SecurityUtils;
import com.miniagent.agent.web.WebSearchService;
import com.miniagent.agent.web.ImageGenerationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

import java.io.File;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.commons.lang3.StringUtils;

// 新增参数类导入
import com.miniagent.agent.tool.impl.*;

/**
 * 内置工具集合：文件操作、HTTP 请求、命令执行、浏览器操控
 *
 * 类似 hermes-agent 的工具系统，每个工具由 name + description + parameters + handler 组成。
 */
@Slf4j
@Component
public class BuiltinTools {

    private static final String BROWSER_EVALUATE = "browser_evaluate";
    private static final ObjectMapper RESULT_JSON = new ObjectMapper();

    @Autowired
    private  ToolRegistry registry;
    @Autowired
    private  BrowserService browserService;
    @Autowired
    private  WebSearchService webSearchService;
    /**
     * 漏掉 {@code @Autowired} 时字段为 null，{@code skill_list} / {@code skill_view} /
     * {@code skill_manage} 三个工具注册照常成功、调用才 NPE —— 症状是「模型说工具调用出错」，
     * 而工具清单里明明有它。改动本类字段时逐个确认注解在位。
     */
    @Autowired
    private  SkillStore skillStore;
    // Immutable default-deny boundary. Replacing this requires an implementation
    // change with a modeled skill-root prepared effect, never a runtime flag.
    private final SkillMutationPublisher skillMutationPublisher = SkillMutationPublisher.unavailable();
    @Autowired
    private  ImageGenerationService imageGenerationService;
    @Autowired
    private  SongGenerationService songGenerationService;
    @Autowired
    private  MiniMaxMusicService miniMaxMusicService;
    @Autowired
    private  LyriaMusicService lyriaMusicService;
    @Autowired
    private  NetworkGuard networkGuard;
    @Autowired
    private  CapabilityRegistry capabilityRegistry;
    @Autowired(required = false)
    private FileChangeLedger fileChangeLedger;
    @Autowired(required = false)
    private ManagedSandboxExecutionCoordinator managedSandboxCoordinator;
    @Autowired(required = false)
    private ManagedSandboxRequestFactory managedSandboxRequestFactory;

    /**
     * 出网统一走这个客户端：它手动处理重定向，**每一跳**都重新过 {@link NetworkGuard}，
     * 且限制响应体大小、跨域剥离凭证、拒绝 HTTPS→HTTP 降级。
     *
     * <p>不要再新建裸 {@code HttpClient + Redirect.NORMAL}：那样只校验第一个 URL，
     * 攻击者用一个 302 就能把请求打到内网或云元数据端点（169.254.169.254）。</p>
     */
    @Autowired
    private  GuardedHttpClient guardedHttpClient;

    @Value("${agent.tools.allow-absolute-write:false}")
    private boolean allowAbsoluteWrite;
    @Value("${agent.browser.evaluate-enabled:false}")
    private boolean browserEvaluateEnabled;

    /**
     * 工具结果缓存：同一用户消息内，对 read_file / list_files 的重复调用直接返回缓存。
     * Key = "toolName|argumentsJson"，Value = 上次执行结果。
     * 在每次新用户消息处理开始时由 AgentChatApplicationService 调用 clearToolCache() 清空。
     */
    private static final int MAX_TOOL_RESULT_CACHE_ENTRIES = 256;
    private final Map<String, String> toolResultCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_TOOL_RESULT_CACHE_ENTRIES;
                }
            });

    /**
     * 读观察账本：本次用户消息内「模型看过哪个文件的哪个版本」。
     *
     * <h2>要解决的问题</h2>
     *
     * <p>{@code write_file} 的 overwrite 模式此前是<b>无条件覆盖</b>，唯一的拦截是
     * 「用不到一半大小的短文本盖大文件」那条启发式。于是存在一条静默数据损坏路径：
     * 模型 read_file 拿到内容 → 中间人（用户手动编辑、git 操作、其他工具）改了同一个文件
     * → 模型基于旧内容 write_file → <b>别人的改动被无声回滚，没有任何报错</b>。</p>
     *
     * <p>{@link ToolConcurrencyPolicy} 的 {@code WRITE_BY_PATH} 锁解决不了这个：
     * 它防的是「同一时刻两个写并发」，防不了「读了很久之后再写」—— 后者在时间维度上是空的。</p>
     *
     * <h2>为什么按内容指纹而不是按修改时间</h2>
     *
     * <p>Windows 上 {@code lastModifiedTime} 会因为云同步、杀毒软件扫描而变化，但内容没变；
     * 反过来，同一秒内的两次写入时间戳可能完全相同，内容却变了。时间戳只能当快速路径，
     * 判定必须落在内容上。所以这里存 SHA-256，每次比对现算。</p>
     *
     * <h2>为什么 edit_file 不拦</h2>
     *
     * <p>{@code edit_file} 靠 {@code old_string} 逐字符唯一匹配，本身就保证了「被编辑的那段没变」，
     * 一致性强度不比整文件指纹弱。给它加整文件校验反而会误伤这条合法高频路径：
     * <pre>read → edit(第1处) → edit(第2处)</pre>
     * 第一次 edit 已经改了文件，第二次 edit 手上的观察立刻过期，正常连续的增量编辑会全被拒。
     * 所以 edit_file 只<b>更新</b>账本，不做前置校验。</p>
     *
     * <p>key 用规范化后的绝对路径（{@code toRealPath()} 不可用时退回
     * {@code toAbsolutePath().normalize()}）：模型可能用 {@code Foo.java}、
     * {@code ./Foo.java}、{@code workspace/Foo.java}、绝对路径四种写法指向同一个文件，
     * 按入参字符串记账会导致「读过但认不出来」。</p>
     */
    private final ConcurrentHashMap<String, ReadObservation> readObservations =
            new ConcurrentHashMap<>();

    /**
     * 一次读取观察。{@code partial == true} 表示只读了文件的一部分，
     * <b>不能</b>作为整文件覆盖的依据。
     *
     * @param digest SHA-256 十六进制
     */
    private record ReadObservation(String digest, boolean partial) {}

    /** 清空工具结果缓存（每条新用户消息开始时调用） */
    public void clearToolCache() {
        synchronized (toolResultCache) {
            toolResultCache.clear();
        }
        // 读观察随缓存一起作废：新用户消息开始时，上一轮看到的文件版本不再可信。
        readObservations.clear();
    }

    /**
     * 失效与某文件路径相关的 read_file 缓存。
     * write_file / edit_file 改动文件后调用，避免后续 read_file 读到改动前的旧内容
     * （read_file 缓存 key 形如 "read_file|{...\"path\":\"xxx\"...}"，按文件名子串匹配失效）。
     */
    private void invalidateReadCache(String path) {
        if (StringUtils.isBlank(path)) {
            synchronized (toolResultCache) {
                toolResultCache.clear();
            }
            return;
        }
        String norm = path.replace('\\', '/').trim();
        // 文件名（最后一段）作为兜底匹配，覆盖相对/绝对路径的不同写法
        String fileName = norm.contains("/") ? norm.substring(norm.lastIndexOf('/') + 1) : norm;
        synchronized (toolResultCache) {
            toolResultCache.keySet().removeIf(k -> {
                String kn = k.replace('\\', '/');
                return kn.contains(norm) || (!StringUtils.isBlank(fileName) && kn.contains(fileName));
            });
        }
    }

    /** Cache entries are scoped to the effective workspace, user, and logical conversation. */
    private String toolCacheKey(String toolName, String arguments) {
        Path root = effectiveWorkspaceRoot().toAbsolutePath().normalize();
        try {
            root = root.toRealPath();
        } catch (Exception ignored) {
            // The workspace may not exist yet; its normalized absolute path is still a stable scope key.
        }
        String session = WorkspaceContext.getOperationRootSession();
        if (StringUtils.isBlank(session)) session = WorkspaceContext.getSessionOverride();
        Long userId = OwnerContext.currentUserId();
        return toolName + "|root=" + root + "|tenant=" + OwnerContext.effectiveTenantId() + "|user=" + Objects.toString(userId, "")
                + "|session=" + Objects.toString(session, "") + "|" + Objects.requireNonNullElse(arguments, "");
    }

    private String readObservationKey(Path target) {
        return toolCacheKey("observation", observationKey(target));
    }

    /** Starting one conversation must not invalidate another conversation's active read/overwrite receipts. */
    public void clearToolCache(String sessionId) {
        if (StringUtils.isBlank(sessionId)) return;
        String marker = "|session=" + sessionId + "|";
        synchronized (toolResultCache) {
            toolResultCache.keySet().removeIf(key -> key.contains(marker));
        }
        readObservations.keySet().removeIf(key -> key.contains(marker));
    }

    // ==================== 读观察账本 ====================

    /**
     * 账本 key：规范化绝对路径。
     *
     * <p>{@code toRealPath()} 能解开符号链接与 junction（同一个文件的不同写法会归到同一个 key），
     * 但要求文件已存在；写入前文件可能还不存在，此时退回词法规范化。</p>
     */
    private static String observationKey(Path target) {
        try {
            return target.toRealPath().toString();
        } catch (Exception ignored) {
            return target.toAbsolutePath().normalize().toString();
        }
    }

    /** 现算文件内容 SHA-256（十六进制）。文件不存在返回空串。 */
    private static String digestOf(Path target) {
        if (!Files.isRegularFile(target)) {
            return "";
        }
        try (var in = Files.newInputStream(target)) {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return java.util.HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            // 算不出来就不记账：宁可退化成「无观察」，也不要拿一个假指纹去误拦正确写入。
            log.debug("计算内容指纹失败: {}", target, e);
            return "";
        }
    }

    /** 登记一次读取观察。{@code partial} 只读了一部分时置 true。 */
    private void rememberRead(Path target, boolean partial) {
        // Partial reads can never authorize an overwrite, so hashing the whole file here
        // only adds an O(file-size) pass to every page of a large-file read.
        if (partial) {
            readObservations.put(readObservationKey(target), new ReadObservation("", true));
            return;
        }
        String digest = digestOf(target);
        if (!digest.isEmpty()) {
            readObservations.put(readObservationKey(target), new ReadObservation(digest, false));
        }
    }

    /**
     * 写入成功后把账本更新成「写入后的内容」。
     *
     * <p>必须更新而不是删除：删除会让紧随其后的第二次写入变成「无观察」而被拒；
     * 更新成新指纹才能让 {@code write → write}、{@code write → edit} 这类连续操作畅通。</p>
     */
    private void rememberWrite(Path target) {
        String digest = digestOf(target);
        if (digest.isEmpty()) {
            return;
        }
        readObservations.put(readObservationKey(target), new ReadObservation(digest, false));
    }

    /**
     * 整文件覆盖前的准入判定。
     *
     * @return {@code null} 表示允许覆盖；否则为可直接返回给模型的 CONFLICT JSON
     */
    private String checkOverwriteAllowed(Path target, String path, boolean force) {
        if (force) {
            return null;
        }
        ReadObservation observed = readObservations.get(readObservationKey(target));
        if (observed == null) {
            return errorJson(ToolErrorCode.CONFLICT,
                    "拒绝覆盖未读取过的文件 " + path + "（该文件已存在）。"
                            + "先 read_file 看清现有内容再决定怎么写；"
                            + "如果确实要用当前内容整体替换，传 force=true。");
        }
        if (observed.partial()) {
            return errorJson(ToolErrorCode.CONFLICT,
                    "拒绝覆盖 " + path + "：上次只读取了它的一部分，不足以判断整体替换会丢掉什么。"
                            + "请完整读一遍（不传 offset/limit），或传 force=true 明确承担覆盖风险。");
        }
        String current = digestOf(target);
        if (!current.isEmpty() && !current.equals(observed.digest())) {
            return errorJson(ToolErrorCode.CONFLICT,
                    "拒绝覆盖 " + path + "：它在被读取之后已被修改（内容指纹不一致），"
                            + "直接写回会静默回滚这些改动。请重新 read_file 拿到最新内容后重写；"
                            + "若确认要用当前内容覆盖，传 force=true。");
        }
        return null;
    }


    @PostConstruct
    public void register() {
        registerCapabilityDiscovery();
        registerFileTools();
        registerSearchAndEditTools();
        registerHttpTools();
        registerWebSearchTools();
        registerExecTool();
        registerSandboxTool();
        registerBrowserTools();
        registerSkillTools();
        registerImageGenerateTool();
        registerSongGenerateTool();
        registerMiniMaxMusicTool();
        registerLyriaMusicTool();
    }

    /** Capability negotiation; the caller's policy decides which results may be activated. */
    private void registerCapabilityDiscovery() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("capability", Map.of("type", "string", "description",
                "Capability pack such as file_read, file_write, web, browser, desktop, code, shell, image, research"));
        schema.put("query", Map.of("type", "string", "description",
                "Optional free-text capability query; use capability when known"));
        schema.put("tools", Map.of("type", "array", "items", Map.of("type", "string"),
                "description", "1..16 exact registered tool names needed for this operation; optional instead of capability"));
        registry.register("capability_discover",
                "Discover the minimal registered tool set for a capability before using tools outside the current surface.",
                schema, this::discoverCapabilities);
    }

    private String discoverCapabilities(String argumentsJson) {
        String capability = "";
        String query = "";
        List<String> requested = new ArrayList<>();
        try {
            ObjectNode node = RESULT_JSON.readValue(argumentsJson == null ? "{}" : argumentsJson,
                    ObjectNode.class);
            capability = node.path("capability").asText("").trim().toLowerCase(Locale.ROOT);
            query = node.path("query").asText("").trim().toLowerCase(Locale.ROOT);
            if (node.has("tools")) {
                var names = node.get("tools");
                if (!names.isArray() || names.isEmpty() || names.size() > 16)
                    return errorJson(ToolErrorCode.INVALID_ARGUMENT, "tools must contain 1..16 registered tool names");
                for (var value : names) {
                    if (!value.isTextual() || value.asText().isBlank() || !registry.hasTool(value.asText()))
                        return errorJson(ToolErrorCode.UNKNOWN_TOOL, "requested discovery tool is not registered");
                    if (!requested.contains(value.asText())) requested.add(value.asText());
                }
            }
        } catch (Exception ignored) {
            return errorJson(ToolErrorCode.INVALID_ARGUMENT, "capability discovery arguments must be JSON");
        }
        if ((capability.isBlank() || !CapabilityRegistry.knownCapability(capability)) && !query.isBlank()) {
            for (String candidate : CapabilityRegistry.checkedCapabilities()) {
                String normalized = candidate.toLowerCase(Locale.ROOT);
                if (normalized.contains(query) || query.contains(normalized)) {
                    capability = normalized;
                    break;
                }
            }
        }
        if (requested.isEmpty() && !CapabilityRegistry.knownCapability(capability)) {
            return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                    "Unknown capability; provide a known capability or exact tools. No tools were activated.");
        }
        List<String> tools = !requested.isEmpty() ? List.copyOf(requested)
                : capabilityRegistry == null ? List.of("todo") : capabilityRegistry.toolsFor(capability);
        ObjectNode result = RESULT_JSON.createObjectNode();
        result.put("success", true);
        result.put("capability", capability);
        result.set("tools", RESULT_JSON.valueToTree(tools));
        result.put("message", "Candidate tools returned; only tools admitted by the caller's policy will be activated on the next turn.");
        return result.toString();
    }


    // ==================== 文件工具 ====================

    private void registerFileTools() {
        registry.registerStructured("read_file",
                "只读取 UTF-8 文本文件（源码、HTML、Markdown、JSON、YAML 等），不是二进制文件查看器。"
                        + "PNG/JPEG 图片使用 image_inspect；浏览器当前页面使用 browser_screenshot；PDF/Office 使用相应文档解析工具。"
                        + "若返回非 UTF-8/二进制诊断，不要重复读取或据此判断产品损坏。默认按行分页；若提示某行被截断，使用 offset 指定该行号、limit=1，并通过 char_offset/char_limit 按行内字符范围续读。"
                        + "每次最多返回 200 行、8,000 个正文字符；超长行会在 4,000 字符处分段。"
                        + "截断标记给出 next_char_offset，total_chars 可能为 unknown（避免扫描整条超长行）；"
                        + "按标记续读。高行号和超长行续读会使用有界稀疏 UTF-8 索引。"
                        + "返回结果会标明是否完整，不能把截断片段当作完整文件证据。",
                ToolParams.generateSchema(ReadFileParams.class),
                arguments -> {
                    ReadFileParams params = ToolParams.fromJson(arguments, ReadFileParams.class);
                    final String cacheKey;
                    try {
                        Path target = resolveReadPath(params.getPath());
                        var state = readFileState(target);
                        cacheKey = toolCacheKey("read_file", observationKey(target) + "|" + state + "|" + params.toJson());
                    } catch (SecurityException denied) {
                        return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, denied.getMessage(), false);
                    } catch (java.nio.file.NoSuchFileException missing) {
                        return ToolResult.failure(ToolErrorCode.NOT_FOUND, "文件不存在: " + params.getPath(), false);
                    } catch (Exception invalid) {
                        return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                                "无法读取文件元数据: " + invalid.getMessage(), false);
                    }
                    String cached;
                    synchronized (toolResultCache) {
                        cached = toolResultCache.get(cacheKey);
                    }
                    if (Objects.nonNull(cached)) {
                        log.debug("read_file 缓存命中: {}", cacheKey);
                        return ToolResult.success(cached);
                    }
                    String result = readFile(params.getPath(),
                            params.getOffsetOrDefault(), params.getLimitOrDefault(),
                            params.hasCharRange(), params.getCharOffsetOrDefault(),
                            params.getCharLimitOrDefault());
                    // Successful reads always carry our metadata prefix (except an empty
                    // file); do not reinterpret the user's file contents as a legacy error
                    // just because the document itself contains JSON fields like "error".
                    ToolResult classified = result.isEmpty() || result.startsWith("[read_file path=")
                            ? ToolResult.success(result) : ToolResult.fromLegacy(result);
                    if (classified.isSuccess()) {
                        synchronized (toolResultCache) {
                            toolResultCache.put(cacheKey, result);
                        }
                    }
                    return classified;
                });

        registry.registerStructured("image_inspect",
                "读取并视觉检查当前 workspace 内有效的 PNG/JPEG 图片。只接受普通文件，不跟随符号链接；"
                        + "限制 8 MiB、8192 边长和 3200 万像素，校验图片完整解码后才将图片作为本轮视觉证据提供给模型。"
                        + "它只证明这张图片的像素内容，不会自动证明网页交互或产品行为。",
                Map.of("path", Map.of("type", "string", "description",
                        "当前 workspace 内的 PNG/JPEG 相对路径，不要传 workspace 外文件")),
                this::inspectWorkspaceImage);

        registry.registerPreparedEffect("write_file",
                "写入文件内容。新建文件用本工具；修改已存在的文件请改用 edit_file，不要用本工具重写整个文件。\n"
                        + "路径写文件名即可，落在 workspace 根下，如 design.md。"
                        + "子任务隔离目录仅在子 Agent 覆盖 workspace 时使用。\n"
                        + "【覆盖前会校验】overwrite 一个已存在的文件时，工具会核对它现在的内容是否仍等于你读到的版本。"
                        + "没读过、只读了片段、或读过之后被别人改过，都会被拒绝 —— 因为写回旧内容会静默回滚那些改动，且不会有任何报错。"
                        + "被拒绝时的正确做法是重新 read_file 拿最新内容；只有用户明确要求整体覆盖才传 force=true。\n"
                        + "返回值里若带 url 字段（图片类：svg/png/jpg/gif/webp），说明该图可以显示在对话里 —— "
                        + "回复时请原样用 ![说明](url)，不要改写成相对路径或本地绝对路径，"
                        + "工作区没有静态资源映射，只有这个 url 能加载。\n"
                        + "【大文件必读】单轮输出有长度上限，超长文件（如完整的 3D 仿真 HTML、长代码）一次写不完会被截断。"
                        + "正确做法：第一次用 mode=\"overwrite\"（默认）写开头部分，之后多次用 mode=\"append\" 把剩余内容续写到同一文件，直到写完。不要试图一次塞进全部内容。"
                        + "【安全撤销】当前进程内 write_file/edit_file 的最近一次成功改动有会话级回滚记录；用户明确要求撤销时可用 undo_last_file_change。若文件之后被人工或其他程序改动，撤销会拒绝覆盖。",
                WriteFileParams.class, this::prepareWriteFile);

        registry.registerStructured("list_files",
                "有界列出工作区目录。目标必须是目录；传入文件路径时请用 read_file 读取文件内容。"
                        + "最多返回 limit（1到200）项；超出会标记 partial 并建议缩小目录范围。"
                        + "需要行数之外的文件证据时可设置 include_metadata=true，返回结构化类型、字节数和修改时间。",
                ToolParams.generateSchema(ListFilesParams.class),
                arguments -> {
                    ListFilesParams params = ToolParams.fromJson(arguments, ListFilesParams.class);
                    return listFiles(params.getPath(), params.isRecursiveOrDefault(),
                            params.isIncludeMetadataOrDefault(), params.getLimitOrDefault());
                });

        registry.registerStructured("read_package",
                "按严格 Java 包名读取项目根或直接子模块 src/main/java 中的源码。"
                        + "每次最多读取 24 个文件、每文件 4000 字符、总响应 12000 字符；"
                        + "结果会标记 partial 和截断计数，超出时请按具体文件使用 read_file。",
                ToolParams.generateSchema(ReadPackageParams.class),
                arguments -> {
                    ReadPackageParams params = ToolParams.fromJson(arguments, ReadPackageParams.class);
                    return readPackage(params.getPackageName(), params.getMaxCharsPerFileOrDefault());
                });

        registry.registerPreparedEffect("undo_last_file_change",
                "仅当用户明确要求撤销/回滚最近一次智能体文件修改时使用。按会话和用户隔离；若文件在智能体写入后被外部修改，会拒绝覆盖。仅能撤销 write_file/edit_file 最近一次成功操作。",
                UndoLastFileChangeParams.class,
                this::prepareUndoLastFileChange);
    }

    // ==================== HTTP 工具 ====================

    private void registerHttpTools() {
        registry.register("http_get", "发送 HTTP GET 请求，返回状态码、请求/最终 URL 和有截断标记的响应正文；非 2xx 为失败",
                HttpGetParams.class,
                params -> httpSend("GET", params.getUrl(), null, null));
        registry.register("http_post",
                "发送 HTTP POST。写接口（如微信草稿箱 draft/add）用这个；只读用 http_get。"
                        + "首次调用会请用户批准。",
                HttpPostParams.class,
                params -> httpSend("POST", params.getUrl(), params.getBody(), params.getContentTypeOrDefault()));
    }

    // ==================== Web 搜索工具（对标 hermes-agent） ====================

    private void registerWebSearchTools() {
        registry.register("web_search",
                "搜索网页，返回结构化结果以及搜索服务提供的发布日期线索。新闻/资讯查询优先把主题、机构、日期合并成一次覆盖面完整的 query，不要为同一请求按机构/关键词重复 web_search；只有首轮结果明显缺少关键主题或时效证据时才追加一次有针对性的搜索。仅当用户限定新闻/网页的发布日期范围（如今日新闻）时，必须按上下文时区换算并传 dateFrom/dateTo（YYYY-MM-DD）；服务会按网页发布日期剔除超窗结果。电影上映/上线、航班出发等事件日期写入 query 并核对正文，不用 dateFrom/dateTo 过滤网页，除非用户同时要求页面发表于该范围。搜索发布日期尚未经过原文核验；只对最终准备引用的少量新闻候选调用 web_extract 核验原文发布日期，通常最多 2-3 篇，不要逐条抓取所有结果。\n"
                        + "搜索用简洁关键词，不用完整句子（用 \"Spring Boot 事务失效\" 而不是 \"我想知道 Spring Boot 里事务为什么会失效\"）。\n"
                        + "对最终引用的少量关键结果用 web_extract 提取原文确认；简单查询不需要抓取全部搜索结果。除非首轮搜索/提取失败或仍缺少决定性证据，不重复调用相同主题的搜索。\n"
                        + "有可靠来源图时返回 thumbnail_url、thumbnail_source_url；新闻报道用 miniagent-news 的 thumbnailUrl，电影/歌曲/视频名单用 miniagent-media 的 posterUrl。按用户要的对象选卡片，不能因为资料来自新闻就把电影当新闻；查询作品时一并核验对应详情与海报，聚合片单的封面不能充当每部电影的海报。无图时省略，不猜测或混用其他条目的封面。",
                WebSearchParams.class,
                params -> webSearchService.search(params.getQuery(), params.getLimitOrDefault(),
                        params.getDateFrom(), params.getDateTo(), Boolean.TRUE.equals(params.getIncludeImages())));

        registry.register("web_extract", "抓取网页原文，返回正文、页面可识别的发布日期及来源封面 thumbnail_url（若存在）。用它核验最终准备引用的新闻发布日期；date_verified=true 仅表示原文页面元数据中找到发布日期，不代表作品上映/上线日期已核实。电影应提取对应作品详情页以核验海报与上线信息。优先抓取少量高相关来源（通常最多 2-3 个），无需逐条抓取所有搜索结果；首选提供可靠正文的搜索结果以减少单独抓取。封面与 thumbnail_source_url 对应，仅代表页面配图，不代表可播放媒体直链，不能把聚合片单封面套到多部作品。对于大页面会截断到合理长度。",
                WebExtractParams.class,
                params -> webSearchService.extract(params.getUrl()));
    }

    // ==================== 代码检索 + 精确编辑（Cursor 风格） ====================

    private void registerSearchAndEditTools() {
        // One bounded linear-time regex search; use search hits instead of blind file pagination.
        registry.register("search_code",
                "在代码/文本文件中按正则搜索内容，返回 文件:行号:匹配行。定位函数、类、符号、关键字时优先用这个，不要逐个 read_file 盲找。" +
                "path 默认项目根目录；glob 可限定文件类型如 *.java。使用 RE2 正则，不支持回溯引用和前后向断言。"
                        + "扫描受文件数/字节/单行/时间上限保护，partial=true 时必须缩小路径或 glob，不能把部分扫描当作无匹配。",
                SearchParams.class,
                params -> {
                    if (StringUtils.isBlank(params.getPattern())) {
                        return errorJson(ToolErrorCode.INVALID_ARGUMENT, "pattern 不能为空");
                    }
                    if (params.getPattern().length() > MAX_SEARCH_PATTERN_CHARS) {
                        return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                                "pattern 超过 " + MAX_SEARCH_PATTERN_CHARS + " 字符上限");
                    }
                    if (params.getGlob() != null && params.getGlob().length() > 128) {
                        return errorJson(ToolErrorCode.INVALID_ARGUMENT, "glob 超过 128 字符上限");
                    }
                    int maxResults = params.getMaxResultsOrDefault();
                    if (maxResults < 1 || maxResults > MAX_SEARCH_RESULTS) {
                        return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                                "maxResults 必须在 1 到 " + MAX_SEARCH_RESULTS + " 之间");
                    }
                    return searchCode(params.getPattern(), 
                                    params.getPath(), 
                                    params.getGlob(), 
                                    maxResults);
                });

        // edit_file：锚点替换，改已有文件只传 diff，不重发整文件。
        registry.registerPreparedEffect("edit_file",
                "精确编辑已有文件：把 oldString 替换为 newString。修改已存在的文件用这个，不要用 write_file 重写整个文件。" +
                "oldString 必须与文件中的原文逐字符一致（含缩进），且默认必须唯一匹配——不唯一时请在 oldString 里多带几行上下文。删除内容时 newString 传空字符串。"
                        + "当前进程内最近一次成功改动可在用户明确要求时通过 undo_last_file_change 安全撤销；后续外部修改会触发冲突保护。",
                EditFileParams.class, this::prepareEditFile);
    }

    private static final int MAX_SEARCH_PATTERN_CHARS = 512;
    private static final int MAX_SEARCH_RESULTS = 100;

    /** One linear-time engine keeps regex, glob, path security and budget semantics identical on every host. */
    private String searchCode(String pattern, String path, String glob, int maxResults) {
        try {
            Path root = StringUtils.isBlank(path)
                    ? requireAllowed(Path.of(System.getProperty("user.dir")).toAbsolutePath(), "search")
                    : resolveSearchPath(path);
            if (!Files.exists(root)) return errorJson(ToolErrorCode.NOT_FOUND, "路径不存在: " + path);
            return BoundedCodeSearch.search(pattern, root, glob, maxResults, Duration.ofSeconds(25));
        } catch (SecurityException denied) {
            return errorJson(ToolErrorCode.PERMISSION_DENIED, denied.getMessage());
        } catch (java.nio.file.InvalidPathException invalid) {
            return errorJson(ToolErrorCode.INVALID_ARGUMENT, "搜索路径无效: " + invalid.getMessage());
        }
    }

    /** edit_file 实现：校验唯一匹配后替换。 */
    private String editFile(String path, String oldStr, String newStr, boolean replaceAll) {
        if (StringUtils.isBlank(path)) {
            return "{\"error\":\"path 不能为空\"}";
        }
        if (Objects.isNull(oldStr) || oldStr.isEmpty()) {
            return "{\"error\":\"old_string 不能为空（新建文件请用 write_file）\"}";
        }
        if (oldStr.equals(newStr)) {
            return "{\"error\":\"old_string 与 new_string 相同，无需编辑\"}";
        }
        FileChangeLedger.Snapshot undoSnapshot = null;
        boolean undoRecorded = false;
        try {
            Path target = resolveSearchPath(path);
            if (!Files.exists(target)) {
                return errorJson(ToolErrorCode.NOT_FOUND, "文件不存在: " + path + "（新建文件用 write_file）");
            }
            byte[] beforeBytes;
            try {
                beforeBytes = readBoundedFile(target, MAX_EDIT_FILE_BYTES, "edit_file");
            } catch (java.nio.file.FileSystemException tooLargeOrChanged) {
                return errorJson(ToolErrorCode.CONFLICT, tooLargeOrChanged.getMessage());
            }
            String content;
            try {
                content = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(beforeBytes)).toString();
            } catch (CharacterCodingException invalidUtf8) {
                return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                        "edit_file 仅支持有效 UTF-8 文本；请使用对应的二进制/文档工具处理该文件");
            }

            int occurrences = countOccurrences(content, oldStr);
            if (occurrences == 0) {
                return "{\"error\":\"未找到 old_string。请确认与原文逐字符一致（含缩进/换行），可先用 read_file 核对。\"}";
            }
            if (occurrences > 1 && !replaceAll) {
                return "{\"error\":\"old_string 匹配到 " + occurrences + " 处，不唯一。请在 old_string 里多带几行上下文使其唯一，或传 replace_all=true 全部替换。\"}";
            }

            String updated = replaceAll
                    ? content.replace(oldStr, newStr)
                    : content.substring(0, content.indexOf(oldStr)) + newStr
                      + content.substring(content.indexOf(oldStr) + oldStr.length());

            undoSnapshot = fileChangeLedger == null ? null : fileChangeLedger.capture(target);
            if (undoSnapshot != null && !undoSnapshot.accepted())
                return errorJson(ToolErrorCode.CONFLICT, undoSnapshot.error());
            if (updated.getBytes(StandardCharsets.UTF_8).length > 8L * 1024 * 1024)
                return errorJson(ToolErrorCode.CONFLICT, "编辑结果超过安全回滚快照上限 8 MiB");
            if (fileChangeLedger != null && undoSnapshot != null) {
                String conflict = fileChangeLedger.verifyUnchanged(undoSnapshot, beforeBytes);
                if (conflict != null) return errorJson(ToolErrorCode.CONFLICT, conflict);
            }

            byte[] updatedBytes = updated.getBytes(StandardCharsets.UTF_8);
            AtomicFiles.write(target, out -> out.write(updatedBytes));
            if (fileChangeLedger != null && undoSnapshot != null) {
                fileChangeLedger.record(undoSnapshot, updatedBytes);
                undoRecorded = true;
            }
            invalidateReadCache(path);
            // 更新（不是清空）读观察：让 read → edit → edit 这类连续增量编辑继续放行。
            rememberWrite(target);
            int replaced = replaceAll ? occurrences : 1;
            log.info("文件已编辑: {}（替换 {} 处）", target.toAbsolutePath(), replaced);
            return "{\"success\":true,\"path\":\"" + target.toString().replace("\\", "/")
                    + "\",\"replaced\":" + replaced + "}";
        } catch (Exception e) {
            return "{\"error\":\"编辑文件失败: " + e.getMessage() + "\"}";
        } finally {
            if (!undoRecorded && fileChangeLedger != null) fileChangeLedger.cancel(undoSnapshot);
        }
    }

    private PreparedEffectAction prepareUndoLastFileChange(UndoLastFileChangeParams ignored,
                                                            EffectExecutionContext context) {
        if (context.required()) return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                "严格文件安全模式缺少受支持的句柄相对写入后端，已在撤销前拒绝", false));
        if (fileChangeLedger == null) return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                ToolErrorCode.DEPENDENCY_UNAVAILABLE, "文件回滚能力当前不可用", false));
        try {
            if (!context.workspace().ownerId().equals(LocalFileEffectObserver.currentOwnerIdentity()))
                return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                        ToolErrorCode.PERMISSION_DENIED, "撤销会话身份与当前认证用户不匹配", false));
        } catch (RuntimeException unavailable) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "缺少认证用户绑定，拒绝撤销", false));
        }
        FileChangeLedger.UndoPreparation preparation = fileChangeLedger.prepareUndo(context.workspace());
        if (!preparation.accepted()) return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                ToolErrorCode.CONFLICT, preparation.error(), false));
        FileChangeLedger.UndoPlan plan = preparation.plan();
        EffectObserver.Snapshot before = context.observer().capture(plan.contract());
        if (!before.observed() || !before.exists()
                || !plan.expectedCurrentHash().equals(before.contentSha256()))
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "无法权威确认撤销前文件状态，已拒绝撤销", false));
        return new PreparedEffectAction(plan.contract(), context.observer(), before,
                () -> fileChangeLedger.applyUndo(plan), null, () -> { },
                observation -> {
                    fileChangeLedger.completeUndo(plan, observation);
                    synchronized (toolResultCache) { toolResultCache.clear(); }
                    readObservations.clear();
                });
    }

    private static int countOccurrences(String haystack, String needle) {
        int n = 0, idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) { n++; idx += needle.length(); }
        return n;
    }

    private PreparedEffectAction prepareWriteFile(WriteFileParams params, EffectExecutionContext context) {
        if (context.required()) return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                "严格文件安全模式缺少受支持的句柄相对写入后端，已在写入前拒绝", false));
        if (params == null || params.getContent() == null)
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                    "缺少 content 参数；大文件请分块写入", false));
        Path target;
        try { target = resolveWorkspacePath(params.getPath()).toAbsolutePath().normalize(); }
        catch (RuntimeException invalid) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "写入路径不在授权工作区内", false));
        }
        if (!target.startsWith(context.workspace().root()))
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "写入目标不在本次授权工作区内", false));

        boolean append = params.isAppendMode();
        final List<DirectoryIdentity> parentPins;
        try {
            parentPins = pinExistingDirectoryChain(context.workspace().root(), target.getParent());
        } catch (Exception invalidParent) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "目标父目录必须预先存在且为未链接的授权目录", false));
        }
        boolean existed = Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (Files.isSymbolicLink(target) || (existed && !Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)))
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "只允许观测普通文件，不跟随链接", false));
        byte[] beforeBytes;
        byte[] incoming = params.getContent().getBytes(StandardCharsets.UTF_8);
        byte[] finalBytes;
        try {
            beforeBytes = existed ? readBoundedFile(target, MAX_EDIT_FILE_BYTES, "write_file prepare") : new byte[0];
            if (!append && existed) {
                String refusal = checkOverwriteAllowed(target, params.getPath(), params.isForce());
                if (refusal != null) return PreparedEffectAction.reject(context.observer(), ToolResult.fromLegacy(refusal));
                long existing = beforeBytes.length;
                if (existing >= KEEP_LARGE_FILE_MIN_BYTES && incoming.length * 2L < existing)
                    return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                            ToolErrorCode.CONFLICT, "拒绝用短文本覆盖已有大文件，请改写其他文件名或使用 append", false));
            }
            long resulting = append ? Math.addExact((long) beforeBytes.length, incoming.length) : incoming.length;
            if (resulting > 8L * 1024 * 1024)
                return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                        ToolErrorCode.CONFLICT, "文件结果超过安全回滚快照上限 8 MiB", false));
            finalBytes = append ? concatenate(beforeBytes, incoming) : incoming.clone();
        } catch (Exception failure) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "无法准备稳定的文件写入目标", false));
        }
        FileChangeLedger.Snapshot undo = fileChangeLedger == null ? null : fileChangeLedger.capture(target);
        if (undo != null && !undo.accepted())
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(ToolErrorCode.CONFLICT, undo.error(), false));
        if (fileChangeLedger != null && undo != null) {
            String conflict = fileChangeLedger.verifyUnchanged(undo, beforeBytes);
            if (conflict != null) {
                fileChangeLedger.cancel(undo);
                return PreparedEffectAction.reject(context.observer(), ToolResult.failure(ToolErrorCode.CONFLICT, conflict, false));
            }
        }
        EffectContract contract;
        try {
            String relative = context.workspace().root().relativize(target).toString().replace('\\', '/');
            contract = new EffectContract(context.workspace(), relative, true, sha256FileBytes(finalBytes),
                    EffectContract.newObservationNonce());
        } catch (Exception invalid) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "无法为文件目标建立受控观测契约", false));
        }
        EffectObserver.Snapshot before = context.observer().capture(contract);
        try {
            requireDirectoryChain(parentPins);
        } catch (Exception changedParent) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "写入目标父目录在准备期间发生变化", false));
        }
        if (context.required() && (context.observer().authority() != EffectObserver.Authority.AUTHORITATIVE
                || !before.observed())) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                    "当前平台无法权威核验文件写入，强制文件观测模式已拒绝派发", false));
        }
        if (before.observed() && (before.exists() != existed
                || (existed && !before.contentSha256().equals(sha256FileBytes(beforeBytes))))) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "文件在准备写入期间发生变化，请重新读取后重试", false));
        }
        final FileChangeLedger.Snapshot undoSnapshot = undo;
        final byte[] stableBefore = beforeBytes.clone();
        final byte[] stableAfter = finalBytes.clone();
        return new PreparedEffectAction(contract, context.observer(), before, () -> {
            try {
                requireDirectoryChain(parentPins);
                if (Files.isSymbolicLink(target)) throw new java.io.IOException("目标已替换为链接");
                boolean currentExists = Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                byte[] current = currentExists ? readBoundedFile(target, MAX_EDIT_FILE_BYTES, "write_file dispatch") : new byte[0];
                if (currentExists != existed || !java.security.MessageDigest.isEqual(current, stableBefore))
                    return ToolResult.failure(ToolErrorCode.CONFLICT, "文件在授权后发生变化，已拒绝写入", false);
                AtomicFiles.writeExistingParent(target, out -> {
                    out.write(stableAfter);
                    requireDirectoryChain(parentPins);
                    if (!targetMatches(target, existed, stableBefore))
                        throw new java.io.IOException("文件在原子替换前发生变化");
                });
                if (fileChangeLedger != null && undoSnapshot != null) fileChangeLedger.record(undoSnapshot, stableAfter);
                invalidateReadCache(params.getPath());
                rememberWrite(target);
                String mediaUrl = workspaceMediaUrl(target);
                String raw = "{\"success\":true,\"mode\":\"" + (append ? "append" : "overwrite")
                        + "\",\"path\":\"" + target.toString().replace("\\", "/")
                        + "\",\"bytes_written\":" + incoming.length + ",\"total_bytes\":" + stableAfter.length
                        + (mediaUrl == null ? "" : ",\"url\":\"" + mediaUrl + "\"") + "}";
                return ToolResult.success(raw);
            } catch (Exception failure) {
                return ToolResult.unknown("文件写入结果无法确认，请核验实际文件状态", null);
            }
        }, null, () -> { if (fileChangeLedger != null) fileChangeLedger.cancel(undoSnapshot); });
    }

    private PreparedEffectAction prepareEditFile(EditFileParams params, EffectExecutionContext context) {
        if (context.required()) return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                "严格文件安全模式缺少受支持的句柄相对写入后端，已在编辑前拒绝", false));
        if (params == null || StringUtils.isBlank(params.getPath()) || StringUtils.isBlank(params.getOldString()))
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.INVALID_ARGUMENT, "path 与 old_string 为必填项", false));
        Path target;
        try { target = resolveSearchPath(params.getPath()).toAbsolutePath().normalize(); }
        catch (RuntimeException invalid) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "编辑目标路径无效或未授权", false));
        }
        if (!target.startsWith(context.workspace().root()))
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "编辑目标不在本次授权工作区内", false));
        final List<DirectoryIdentity> parentPins;
        try {
            parentPins = pinExistingDirectoryChain(context.workspace().root(), target.getParent());
        } catch (Exception invalidParent) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "编辑目标父目录必须预先存在且为未链接的授权目录", false));
        }
        if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.NOT_FOUND, "编辑目标必须是工作区内的普通文件", false));
        byte[] beforeBytes;
        byte[] finalBytes;
        int occurrences;
        try {
            beforeBytes = readBoundedFile(target, MAX_EDIT_FILE_BYTES, "edit_file prepare");
            String content = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(beforeBytes)).toString();
            occurrences = countOccurrences(content, params.getOldString());
            if (occurrences == 0) return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.NOT_FOUND, "未找到 old_string，请重新读取文件", false));
            boolean replaceAll = params.isReplaceAllOrDefault();
            if (occurrences > 1 && !replaceAll) return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "old_string 匹配不唯一，请提供更具体的上下文", false));
            String updated = replaceAll ? content.replace(params.getOldString(), Objects.requireNonNullElse(params.getNewString(), ""))
                    : content.substring(0, content.indexOf(params.getOldString()))
                        + Objects.requireNonNullElse(params.getNewString(), "")
                        + content.substring(content.indexOf(params.getOldString()) + params.getOldString().length());
            finalBytes = updated.getBytes(StandardCharsets.UTF_8);
            if (finalBytes.length > 8L * 1024 * 1024) return PreparedEffectAction.reject(context.observer(),
                    ToolResult.failure(ToolErrorCode.CONFLICT, "编辑结果超过安全回滚快照上限 8 MiB", false));
        } catch (java.nio.file.FileSystemException changedOrOversize) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT,
                    "编辑目标在准备期间发生变化、不可读取或超过 8 MiB 安全上限；请重新读取并缩小编辑范围", false));
        } catch (Exception invalid) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.INVALID_ARGUMENT, "无法准备有效 UTF-8 文件编辑", false));
        }
        FileChangeLedger.Snapshot undo = fileChangeLedger == null ? null : fileChangeLedger.capture(target);
        if (undo != null && (!undo.accepted() || fileChangeLedger.verifyUnchanged(undo, beforeBytes) != null)) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(ToolErrorCode.CONFLICT,
                    undo.accepted() ? "文件在编辑准备期间发生变化" : undo.error(), false));
        }
        String relative = context.workspace().root().relativize(target).toString().replace('\\', '/');
        EffectContract contract = new EffectContract(context.workspace(), relative, true,
                sha256FileBytes(finalBytes), EffectContract.newObservationNonce());
        EffectObserver.Snapshot before = context.observer().capture(contract);
        try {
            requireDirectoryChain(parentPins);
        } catch (Exception changedParent) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "编辑父目录在准备期间发生变化", false));
        }
        if (context.required() && (context.observer().authority() != EffectObserver.Authority.AUTHORITATIVE
                || !before.observed())) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.DEPENDENCY_UNAVAILABLE, "当前平台无法权威核验文件编辑，强制观测模式已拒绝派发", false));
        }
        if (before.observed() && (!before.exists() || !before.contentSha256().equals(sha256FileBytes(beforeBytes)))) {
            if (fileChangeLedger != null) fileChangeLedger.cancel(undo);
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.CONFLICT, "文件在编辑准备期间发生变化", false));
        }
        final byte[] stableBefore = beforeBytes.clone(), stableAfter = finalBytes.clone();
        final FileChangeLedger.Snapshot undoSnapshot = undo;
        final int replaced = params.isReplaceAllOrDefault() ? occurrences : 1;
        return new PreparedEffectAction(contract, context.observer(), before, () -> {
            try {
                requireDirectoryChain(parentPins);
                if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || !java.security.MessageDigest.isEqual(readBoundedFile(target, MAX_EDIT_FILE_BYTES, "edit_file dispatch"), stableBefore))
                    return ToolResult.failure(ToolErrorCode.CONFLICT, "文件在授权后发生变化，已拒绝编辑", false);
                AtomicFiles.writeExistingParent(target, out -> {
                    out.write(stableAfter);
                    requireDirectoryChain(parentPins);
                    if (!targetMatches(target, true, stableBefore))
                        throw new java.io.IOException("文件在原子替换前发生变化");
                });
                if (fileChangeLedger != null && undoSnapshot != null) fileChangeLedger.record(undoSnapshot, stableAfter);
                invalidateReadCache(params.getPath());
                rememberWrite(target);
                return ToolResult.success("{\"success\":true,\"path\":\"" + target.toString().replace("\\", "/")
                        + "\",\"replaced\":" + replaced + "}");
            } catch (Exception failure) {
                return ToolResult.unknown("文件编辑结果无法确认，请核验实际文件状态", null);
            }
        }, null, () -> { if (fileChangeLedger != null) fileChangeLedger.cancel(undoSnapshot); });
    }

    private static byte[] concatenate(byte[] prefix, byte[] suffix) {
        byte[] result = Arrays.copyOf(prefix, Math.addExact(prefix.length, suffix.length));
        System.arraycopy(suffix, 0, result, prefix.length, suffix.length);
        return result;
    }

    private static String sha256FileBytes(byte[] bytes) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /**
     * Existing, unlinked directory chain pinned for this compatibility publisher
     * invocation. Pathname rechecks narrow races but do not constitute a native
     * descriptor-relative writer or operating-system fencing proof.
     */
    private record DirectoryIdentity(Path path, Object fileKey,
                                     java.nio.file.attribute.FileTime creationTime) { }

    private static List<DirectoryIdentity> pinExistingDirectoryChain(Path root, Path parent) throws java.io.IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalizedParent = parent.toAbsolutePath().normalize();
        if (!normalizedParent.startsWith(normalizedRoot)) throw new java.io.IOException("parent escapes workspace");
        List<DirectoryIdentity> pins = new ArrayList<>();
        Path current = normalizedRoot;
        pins.add(pinDirectory(current));
        for (Path segment : normalizedRoot.relativize(normalizedParent)) {
            current = current.resolve(segment).normalize();
            pins.add(pinDirectory(current));
        }
        return List.copyOf(pins);
    }

    private static DirectoryIdentity pinDirectory(Path path) throws java.io.IOException {
        var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || !path.toRealPath().equals(path))
            throw new java.io.IOException("directory is missing, linked, or non-canonical");
        return new DirectoryIdentity(path, attributes.fileKey(), attributes.creationTime());
    }

    private static void requireDirectoryChain(List<DirectoryIdentity> pins) throws java.io.IOException {
        for (DirectoryIdentity expected : pins) {
            DirectoryIdentity current = pinDirectory(expected.path());
            if (!Objects.equals(expected.fileKey(), current.fileKey())
                    || !Objects.equals(expected.creationTime(), current.creationTime()))
                throw new java.io.IOException("directory identity changed");
        }
    }

    private static boolean targetMatches(Path target, boolean expectedExists, byte[] expectedBytes)
            throws java.io.IOException {
        boolean exists = Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (exists != expectedExists || Files.isSymbolicLink(target)) return false;
        if (!exists) return expectedBytes.length == 0;
        return Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && java.security.MessageDigest.isEqual(
                        readBoundedFile(target, MAX_EDIT_FILE_BYTES, "atomic publication check"), expectedBytes);
    }

    private static final long MAX_EDIT_FILE_BYTES = 8L * 1024 * 1024;

    /** Reads at most maxBytes+1 to enforce the edit budget even if the file grows after stat. */
    private static byte[] readBoundedFile(Path file, long maxBytes, String operation) throws java.io.IOException {
        var before = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (before.isSymbolicLink() || !before.isRegularFile()) {
            throw new java.nio.file.FileSystemException(file.toString(), null,
                    operation + " 仅支持普通文件，且不跟随符号链接");
        }
        if (before.size() > maxBytes) {
            throw new java.nio.file.FileSystemException(file.toString(), null,
                    operation + " 拒绝读取超过 " + maxBytes + " 字节的文件；请用更窄的 edit_file 锚点或专用大文件处理流程");
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(Math.toIntExact(maxBytes + 1));
        }
        if (bytes.length > maxBytes) {
            throw new java.nio.file.FileSystemException(file.toString(), null,
                    operation + " 文件在读取期间超过 " + maxBytes + " 字节上限，已拒绝继续处理");
        }
        var after = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (after.isSymbolicLink() || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new java.nio.file.FileSystemException(file.toString(), null,
                    operation + " 文件在读取期间发生变化，请重新读取后重试");
        }
        return bytes;
    }

    /**
     * 搜索/编辑专用路径解析。
     *
     * <p>与 write_file 不同，这里不要求落在 workspace（编码任务要操作真实项目源码），
     * 但也**不是无约束**：结果必须落在 {@link PathGuard} 允许的根内。
     * 此前这里是"绝对路径直接用"，等于把 {@code edit_file} 变成任意文件改写 ——
     * 写一行到 {@code ~/.ssh/authorized_keys} 就是主机长期驻留。</p>
     */
    private Path resolveSearchPath(String path) {
        String normalized = path.replace('\\', '/').trim();
        if (normalized.equalsIgnoreCase("workspace")
                || normalized.regionMatches(true, 0, "workspace/", 0, 10))
            return resolveWorkspacePath(path);
        Path p = Path.of(normalized);
        if (p.isAbsolute()) {
            return requireAllowed(p, "edit/search");
        }
        Path fromRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath()
                .resolve(normalized).normalize();
        if (Files.exists(fromRoot)) {
            return requireAllowed(fromRoot, "edit/search");
        }
        // 项目根下不存在就退回 workspace：agent 自己 write_file 产出的文件落在
        // workspace 根，否则 write → edit 这条链路会断在「文件不存在」。
        Path fromWorkspace = resolveWorkspacePath(path);
        return Files.exists(fromWorkspace) ? fromWorkspace : requireAllowed(fromRoot, "edit/search");
    }

    /** 统一的越界拒绝点：所有读/改/写路径都要经过它。 */
    private static Path requireAllowed(Path candidate, String purpose) {
        PathGuard.assertAllowed(candidate, purpose);
        return candidate;
    }

    /** 把 glob（*.java、*.{ts,tsx}）转成文件名正则；null/空返回 null（不过滤）。 */
    private static java.util.regex.Pattern globToRegex(String glob) {
        if (StringUtils.isBlank(glob)) {
            return null;
        }
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> re.append("[^/]*");
                case '?' -> re.append('.');
                case '.' -> re.append("\\.");
                case '{' -> re.append('(');
                case '}' -> re.append(')');
                case ',' -> re.append('|');
                default -> re.append(java.util.regex.Pattern.quote(String.valueOf(c)));
            }
        }
        try { return java.util.regex.Pattern.compile(re.toString()); }
        catch (Exception e) { return null; }
    }

    /** 跳过二进制文件和常见无关目录（target/.git/node_modules 等）。 */
    private static boolean isBinaryOrIgnored(Path f) {
        String s = f.toString().replace('\\', '/');
        if (s.contains("/target/") || s.contains("/.git/") || s.contains("/node_modules/")
                || s.contains("/.idea/") || s.contains("/build/") || s.contains("/dist/")) return true;
        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        String ext = n.substring(dot + 1);
        return Set.of("class","jar","war","zip","gz","tar","png","jpg","jpeg","gif","ico","pdf",
                "exe","dll","so","bin","mp4","mp3","woff","woff2","ttf","eot","lock").contains(ext);
    }

    private void registerExecTool() {
        // 这里刻意不再读 agent.tools.exec-enabled / exec-policy 来打"免批还是需批"的日志：
        // 策略的真正裁决点是 ExecPolicyService（mini-agent-planner），
        // 它已经在自己启动时打过 "exec_command 策略: 全局默认 = ..."。
        // 在 tools 模块再解析一遍配置就会出现两份解析逻辑，正是漂移的来源。
        // 而且 tools 依赖 common、不依赖 loop（反向依赖会成环），本来就拿不到那个服务。
        log.info("exec_command 已注册；执行策略由 ExecPolicyService 裁决（见其启动日志）");
        // 这里刻意用完整 builder 而不是便捷注册：exec_command 需要挂「按参数算超时」的函数，
        // 而便捷注册只能给一个注册期常量（git status 与 mvnw package 不该共用同一个预算）。
        registry.register(Tool.builder()
                .name("exec_command")
                .description("在 workspace 目录下执行一条 shell 命令并返回输出；当前是 Windows，用 cmd / PowerShell 语法。\n"
                        + "什么时候用：跑构建/测试/脚本、调用命令行工具、验证刚生成的产出物能否真正运行。\n"
                        + "什么时候不要用（改用专用工具，更快也更安全）：\n"
                        + "- 读文件 → read_file；写文件 → write_file；列目录 → list_files\n"
                        + "- 搜代码 → search_code（不要用 findstr / Select-String 全库扫）\n"
                        + "- 抓网页 → web_extract；请求接口 → http_get / http_post\n"
                        + "慢命令必须显式声明超时：默认 " + ExecCommandParams.DEFAULT_TIMEOUT_SECONDS
                        + " 秒，上限 " + ExecCommandParams.MAX_TIMEOUT_SECONDS
                        + " 秒（如 mvnw/npm 构建、跑测试、装依赖，请把 timeout 传到 300 以上）。\n"
                        + "命令返回非 0 退出码不一定是失败：grep/findstr 的 1 表示没匹配到，"
                        + "这类结果会带 [exit-note] 提示，不要重试同一条命令。\n"
                        + "若返回 [TEST_HARNESS_ERROR]，表示 Node.js 的运行时错误栈明确落在本工作区的 test_*.js / *.test.js / *.spec.js 自检脚本中；"
                        + "命令仍是失败，先修自检脚本并重新验证，不要仅凭它修改被测页面，也不能据此宣布验收通过。\n"
                        + "若返回 [TEST_ASSERTION_FAILURE]，独立 [FAIL] 断言确实失败且验收被阻断；这不能判断是断言写错还是产品有缺陷，"
                        + "要把断言和实际 DOM、原验收标准对照，并用独立证据复核。\n"
                        + "若没有项目测试框架，Node 自检应保存为 test_*.test.js 并用 `node --test test_*.test.js` 运行；"
                        + "直接执行 `node check.js` 不会被代码验证门禁视作可信测试回执。\n"
                        + "子进程输出默认按平台/命令编码解码；若已确认某程序使用其他编码，可通过 outputEncoding 指定。\n"
                        + "输出过长时只返回有界尾部并明确标记截断；不会自动在工作区创建日志文件。\n"
                        + "危险操作（递归删除、覆盖已有文件、格式化磁盘、git 强制推送或重置）执行前必须先向用户确认。\n"
                        + "不要跑交互式命令（会挂到超时）；需要确认时改用非交互参数（如 -y / --yes）。\n"
                        + "全局未开启时首次调用会请用户批准。")
                .parameters(ToolParams.generateSchema(ExecCommandParams.class))
                .sideEffect(ToolConcurrencyPolicy.sideEffectOf("exec_command"))
                .idempotent(ToolConcurrencyPolicy.isIdempotent("exec_command"))
                .streamPrefetchSafe(ToolConcurrencyPolicy.isStreamPrefetchSafe("exec_command"))
                .executionProfile(ToolConcurrencyPolicy.profileOf("exec_command"))
                .adaptiveTimeoutSeconds(ExecCommandParams::outerGateSecondsOf)
                .handler(json -> execCommand(ToolParams.fromJson(json, ExecCommandParams.class)))
                .build());
    }

    private void registerSandboxTool() {
        registry.register(Tool.builder().name(SandboxExecParams.TOOL_NAME)
                .description("使用本机Wasmtime + WASI执行完整Python源代码（command字段），无Docker和Guest OS。"
                        + "不接受shell命令，不挂载宿主工作区，不继承环境，不能联网、安装包或创建宿主进程。"
                        + "把代码和需要的数据显式放入Python源代码，使用print输出计算结果或JSON；异常和非零退出会返回真实错误以便纠错。"
                        + "需自动纠错时把固定验收程序放command，把可修正实现放candidate；command通过candidate命名空间调用其函数，重规划只能改变candidate。"
                        + "只证明本次传入代码已执行；不等于整个工作区已测试，也不等于业务验收。最终结果须独立校验。")
                .parameters(ToolParams.generateSchema(SandboxExecParams.class))
                .sideEffect(ToolSideEffect.WRITE).idempotent(false).streamPrefetchSafe(false).cancellable(true)
                .executionProfile(ToolConcurrencyPolicy.profileOf(SandboxExecParams.TOOL_NAME))
                .adaptiveTimeoutSeconds(SandboxExecParams::outerGateSecondsOf)
                .resultHandler(this::executeManagedSandbox)
                .build());
    }

    private ToolResult executeManagedSandbox(String json) {
        if (managedSandboxCoordinator == null || managedSandboxRequestFactory == null)
            return ToolResult.failure(ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                    "Wasmtime/WASI执行器尚未安装或配置，未派发；请配置受信运行时", false);
        final SandboxExecParams params;
        try { params = ToolParams.fromJson(json, SandboxExecParams.class); }
        catch (RuntimeException invalid) {
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, "沙箱参数无效", false);
        }
        if (params == null || StringUtils.isBlank(params.getCommand()))
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, "沙箱命令不能为空", false);
        SandboxInvocationContext.Invocation invocation = SandboxInvocationContext.current();
        if (invocation == null)
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    "沙箱缺少可信planner动作身份；未派发", false);
        final com.miniagent.agent.sandbox.spi.SandboxExecutionRequest request;
        try {
            request = managedSandboxRequestFactory.create(invocation.executionId(), invocation.actionId(),
                    params.getCommand(), params.getCandidate(), params.requestedTimeoutSeconds(), effectiveWorkspaceRoot());
        } catch (java.io.IOException | RuntimeException invalidSnapshot) {
            return ToolResult.failure(ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                    "无法安全冻结代码输入，已在沙箱派发前拒绝", false);
        }
        ManagedSandboxExecutionCoordinator.Result execution;
        try {
            com.miniagent.agent.sandbox.managed.SandboxDispatchContext.beforeDispatch(request);
            execution = managedSandboxCoordinator.execute(request, () -> Thread.currentThread().isInterrupted(),
                    sandboxWaitBudget(params.requestedTimeoutSeconds()));
            while (execution.state() == com.miniagent.agent.sandbox.spi.SandboxExecutionState.QUEUED
                    || execution.state() == com.miniagent.agent.sandbox.spi.SandboxExecutionState.RUNNING) {
                ToolExecutionDeadline.Deadline deadline = ToolExecutionDeadline.current();
                if (deadline == null) break;
                deadline.timeoutMillis(1_000L);
                try { Thread.sleep(100L); }
                catch (InterruptedException stopped) {
                    cancelManagedSandbox(request);
                    Thread.currentThread().interrupt();
                    return ToolResult.unknown("沙箱执行已请求取消；清理和结果仍需核验，禁止自动重派", null);
                }
                execution = managedSandboxCoordinator.resume(request.identity(), () -> Thread.currentThread().isInterrupted(),
                        sandboxWaitBudget(params.requestedTimeoutSeconds()));
            }
        } catch (ToolExecutionDeadline.Expired exhausted) {
            cancelManagedSandbox(request);
            return ToolResult.unknown("沙箱执行预算已耗尽；取消意图已请求持久化，结果需恢复核验", null);
        } catch (RuntimeException uncertain) {
            if (Thread.currentThread().isInterrupted()) cancelManagedSandbox(request);
            return ToolResult.unknown("本机沙箱执行或状态核验未知，已禁止自动重派", null);
        }
        if (Thread.currentThread().isInterrupted()) {
            cancelManagedSandbox(request);
            return ToolResult.unknown("沙箱执行已请求取消；清理和结果仍需恢复核验", null);
        }
        if (execution.completion().isPresent()) {
            var completed = execution.completion().orElseThrow();
            if (!sandboxSourceCurrent(request, params.getCommand(), params.getCandidate()))
                return ToolResult.unknown("验证期间工作区源码发生变化，完成凭据不适用于当前源码", null);
            return ToolResult.managedSandboxSuccess(sandboxResultText(true, completed.receipt().exitCode(),
                    request.input().sha256(), completed.outputSha256(), completed.outputByteCount(),
                    completed.receipt().cleanupState().name(), completed.outputPreview()), completed);
        }
        if (execution.failure().isPresent()) {
            var failed = execution.failure().orElseThrow();
            if (!sandboxSourceCurrent(request, params.getCommand(), params.getCandidate()))
                return ToolResult.unknown("失败结果对应的源码快照已变化，禁止基于过期错误自动修复", null);
            return ToolResult.managedSandboxFailure(sandboxResultText(false, failed.receipt().exitCode(),
                    request.input().sha256(), failed.outputSha256(), failed.outputByteCount(),
                    failed.receipt().cleanupState().name(), failed.outputPreview()), failed);
        }
        if (execution.state() == com.miniagent.agent.sandbox.spi.SandboxExecutionState.FAILED)
            return ToolResult.unknown("沙箱报告失败但失败输出未能独立核验，禁止自动修复或重试", null);
        return ToolResult.unknown("本机沙箱未返回已核验终态（" + execution.reasonCode() + "），需要恢复检查；禁止自动重派", null);
    }

    private void cancelManagedSandbox(com.miniagent.agent.sandbox.spi.SandboxExecutionRequest request) {
        boolean interrupted = Thread.interrupted();
        try { managedSandboxCoordinator.cancel(request.identity()); }
        catch (RuntimeException unknownCancellation) { /* no cancellation claim without a signed cleanup receipt */ }
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private boolean sandboxSourceCurrent(com.miniagent.agent.sandbox.spi.SandboxExecutionRequest request, String command, String candidate) {
        try { return managedSandboxRequestFactory.matchesCurrentSnapshot(request, command, candidate, effectiveWorkspaceRoot()); }
        catch (java.io.IOException | RuntimeException invalidSnapshot) { return false; }
    }

    private static java.time.Duration sandboxWaitBudget(int requestedSeconds) {
        long bounded = Math.max(1_000L, Math.min(60_000L, requestedSeconds * 1_000L));
        ToolExecutionDeadline.Deadline deadline = ToolExecutionDeadline.current();
        if (deadline != null) bounded = Math.min(bounded, deadline.timeoutMillis(1_000L));
        return java.time.Duration.ofMillis(bounded);
    }

    private static String sandboxResultText(boolean success, Integer exitCode, String inputDigest,
                                            String outputDigest, long outputBytes, String cleanup, String preview) {
        ObjectNode result = RESULT_JSON.createObjectNode();
        result.put("success", success).put("status", success ? "succeeded" : "failed")
                .put("errorCode", success ? "NONE" : "EXECUTION_FAILED");
        if (exitCode != null) result.put("exit_code", exitCode);
        result.put("source_snapshot_sha256", inputDigest);
        if (outputDigest != null) result.put("output_sha256", outputDigest);
        result.put("output_bytes", outputBytes).put("cleanup", cleanup);
        String boundedPreview = preview == null ? "" : preview;
        boolean truncated = boundedPreview.length() > 16_000;
        result.put("output", truncated ? boundedPreview.substring(0, 16_000) : boundedPreview);
        result.put("output_truncated", truncated);
        if (!success) result.put("retriable", false);
        return result.toString();
    }

    // ==================== 浏览器工具 ====================

    private void registerBrowserTools() {
        registry.register("browser_navigate",
                "打开公网 HTTP/HTTPS 网页并返回页面标题和无障碍树快照。不要用它预览本地文件、file://、localhost 或本机服务器；"
                        + "工作区生成的 HTML 请用 read_file 或 exec_command 做静态检查，不要更换端口反复尝试。",
                BrowserNavigateParams.class,
                params -> {
                    String blocked = networkGuard.validateUrl(params.getUrl());
                    if (Objects.nonNull(blocked)) {
                        return errorJson(ToolErrorCode.PERMISSION_DENIED,
                                "浏览器导航被安全策略拒绝：" + blocked
                                        + "。此工具仅用于公网 HTTP/HTTPS 网页，不能预览 file://、localhost 或工作区本地文件；"
                                        + "请停止更换端口重试，改用 read_file 或 exec_command 做静态验证。");
                    }
                    return withBrowserSession(params.getSessionId(), session -> browserService.navigate(session, params.getUrl()));
                });

        registry.register("browser_snapshot", "获取当前页面的无障碍树快照与观察标识。使用返回的完整 ref（如 b12.3）；页面改变后旧 ref 失效。",
                BrowserSnapshotParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> browserService.snapshot(session, params.isFullOrDefault())));

        registry.register("browser_form_inspect", "识别当前网页及嵌套/跨源iframe表单：返回字段ref、frame位置、类型、标签、必填、约束、选项、当前值和校验错误；最多64个frame共享200候选上限，truncated表示未完整扫描。包含隐藏上传控件，密码值不回显。每次填写或frame变化后重新识别获取最新ref。",
                BrowserFormInspectParams.class,
                params -> withBrowserSession(params.getSessionId(), browserService::formInspect));
        registry.register("browser_form_verify", "回读一个最新字段ref，检查实际值及页面约束。可传一种expected参数核对文本、勾选、选中value或文件名；核验通过不代表已提交。",
                BrowserFormVerifyParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> browserService.formVerify(session,
                        params.getRef(), params.getExpectedValue(), params.getExpectedChecked(), params.getExpectedValues(), params.getExpectedFiles())));
        registry.register("browser_select", "选择原生select（支持多选）或form_inspect中customSelectSupported=true的ARIA单选下拉；只用最新ref。values传value或by=label传精确名称，并回读实际选值。自定义下拉须有唯一关联listbox和明确aria-selected；懒加载选项先按快照展开后重新识别，不猜测全页列表。",
                BrowserSelectParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> browserService.select(session,
                        params.getRef(), params.getValues(), params.getByOrDefault())));
        registry.register("browser_set_checked", "将原生复选框/单选框或具有明确aria-checked=true/false的ARIA checkbox/radio/switch设为目标状态并回读，不进行盲目翻转；使用最新ref。mixed状态不能猜测，单选框不能直接取消，应选择同组其他项。",
                BrowserSetCheckedParams.class,
                params -> params.getChecked() == null ? errorJson(ToolErrorCode.INVALID_ARGUMENT, "checked必须明确为true或false")
                        : withBrowserSession(params.getSessionId(), session -> browserService.setChecked(session, params.getRef(), params.getChecked())));
        registry.register("browser_upload", "给表单文件字段上传附件，会向网站传输文件。使用browser_form_inspect返回的file字段ref；paths仅限当前会话工作区或本人已上传附件，最多10个/总50MiB。操作前须在用户授权范围内。",
                BrowserUploadParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> {
                    try {
                        String dataDir = System.getProperty("miniagent.data.dir");
                        Long user = OwnerContext.currentUserId();
                        Path uploads = StringUtils.isBlank(dataDir) || user == null ? null : Path.of(dataDir, "media", "uploads", user.toString());
                        return browserService.upload(session, params.getRef(), BrowserUploadFiles.resolve(effectiveWorkspaceRoot(), uploads, params.getPaths()));
                    } catch (SecurityException denied) {
                        return errorJson(ToolErrorCode.PERMISSION_DENIED, denied.getMessage());
                    } catch (IllegalArgumentException invalid) {
                        return errorJson(ToolErrorCode.INVALID_ARGUMENT, invalid.getMessage());
                    } catch (java.io.IOException missing) {
                        return errorJson(ToolErrorCode.NOT_FOUND, "上传文件不存在或无法读取");
                    }
                }));

        registry.register("browser_click",
                "点击页面元素。默认使用最新快照完整 ref（如 b12.3），不能只传数字。STALE_OBSERVATION 时重新获取快照。"
                        + "也可明确选择 text=精确文本、role=button=名称、css=唯一选择器、aria=唯一标签。禁止结果未知后直接重试。",
                BrowserClickParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> browserService.click(session,
                                            params.getRef(), 
                                            params.getByOrDefault())));

        registry.register("browser_type", "在输入框中输入文字",
                BrowserTypeParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> browserService.type(session,
                                           params.getRef(), 
                                           params.getText())));

        registry.register("browser_press", "按下键盘按键（Enter, Tab, Escape, ArrowDown 等）",
                BrowserPressParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> browserService.press(session, params.getKey())));

        registry.register("browser_scroll", "滚动页面",
                BrowserScrollParams.class,
                params -> withBrowserSession(params.getSessionId(), session -> browserService.scroll(session, params.getDirection())));

        registry.registerPreparedEffect(
                "browser_screenshot",
                "截取当前页面截图，在最近点击位置添加蓝色光圈指针，并通过受控 prepared 写入保存到 workspace。",
                BrowserScreenshotParams.class,
                this::prepareBrowserScreenshot);

        if (browserEvaluateEnabled) {
            registry.register(BROWSER_EVALUATE, "在页面中执行 JavaScript 代码",
                    BrowserEvaluateParams.class,
                    params -> withBrowserSession(params.getSessionId(), session -> browserService.evaluate(
                            session, params.getScript())));
        }

        registry.registerPreparedEffect("browser_extract_text",
                "抽取当前页正文并通过受控 prepared 写入文件。飞书/wiki 有侧栏目录时会按目录逐章抽取，"
                        + "一次调用覆盖全部章节。导航和滚屏受外部准备派发边界记录，超时结果保持未知、禁止自动重试。代码块写成 Markdown 围栏；正文保留来源图片 URL，"
                        + "不在抽取过程中创建未声明的 images/ 附带目录。"
                        + "新闻报道、电影/歌曲/视频名单的媒体卡片需由后续独立媒体工具处理。"
                        + "按交付对象选择卡片；电影应核验对应作品详情的海报，不把聚合片单或其他章节的封面套到多部作品。禁止 browser_evaluate 手动滚屏。",
                BrowserExtractTextParams.class,
                this::prepareBrowserExtractText);

        registry.register("browser_close", "关闭当前聊天的浏览器页面，保留已保存的登录态供下次恢复",
                BrowserCloseParams.class,
                params -> withBrowserSession(params.getSessionId(), browserService::close));
        registry.register("browser_clear_session", "显式清除当前聊天的浏览器登录态并关闭当前自动化页面，相当于退出此自动化会话；下次访问需要重新登录。仅在用户要求退出或清除损坏登录态时使用，不影响其他聊天。",
                BrowserClearSessionParams.class,
                params -> withBrowserSession(params.getSessionId(), browserService::clearSessionState));
    }

    private PreparedEffectAction prepareBrowserScreenshot(BrowserScreenshotParams params,
                                                           EffectExecutionContext context) {
        if (context.required()) return PreparedEffectAction.reject(context.observer(),
                ToolResult.failure(ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                        "严格文件安全模式缺少受支持的句柄相对写入后端，已在截图准备前拒绝", false));
        try {
            PreparedDocumentEffectSupport.requirePreparationScope(context);
            String session = BrowserSessionIdentity.resolve(params == null ? null : params.getSessionId());
            String safe = session.replaceAll("[^a-zA-Z0-9._-]", "_");
            String path = "screenshot_" + (safe.isBlank() ? "session" : safe)
                    + "_" + UUID.randomUUID() + ".png";
            var captured = new java.util.concurrent.atomic.AtomicReference<BrowserService.ScreenshotArtifact>();
            return PreparedDocumentEffectSupport.prepare(context, path, false,
                    original -> {
                        context.beginExternalPreparation();
                        BrowserService.ScreenshotArtifact artifact = browserService.screenshotArtifact(session);
                        if (artifact == null || artifact.bytes().length == 0)
                            throw new IllegalStateException("浏览器截图未能在内存中完成");
                        captured.set(artifact);
                        return artifact.bytes();
                    }, success -> {
                        try {
                            ObjectNode result = (ObjectNode) RESULT_JSON.readTree(success);
                            ObjectNode image = result.putArray("tool_images").addObject();
                            image.put("path", result.path("path").asText());
                            image.put("mimeType", "image/png");
                            if (StringUtils.isNotBlank(captured.get().url())) result.put("pageUrl", captured.get().url());
                            return RESULT_JSON.writeValueAsString(result);
                        } catch (Exception invalid) {
                            throw new IllegalStateException("截图结果格式化失败", invalid);
                        }
                    });
        } catch (ToolExecutionDeadline.Expired elapsed) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.TIMEOUT, "浏览器截图准备已超过执行预算，未派发写入", false));
        } catch (SecurityException denied) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "浏览器截图会话未通过认证", false));
        } catch (RuntimeException unavailable) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.DEPENDENCY_UNAVAILABLE, "浏览器截图执行器不可用，未派发写入", false));
        }
    }

    private PreparedEffectAction prepareBrowserExtractText(BrowserExtractTextParams params,
                                                            EffectExecutionContext context) {
        if (context.required()) return PreparedEffectAction.reject(context.observer(),
                ToolResult.failure(ToolErrorCode.DEPENDENCY_UNAVAILABLE,
                        "严格文件安全模式缺少受支持的句柄相对写入后端，已在正文抽取准备前拒绝", false));
        try {
            PreparedDocumentEffectSupport.requirePreparationScope(context);
            String session = BrowserSessionIdentity.resolve(params == null ? null : params.getSessionId());
            String path = StringUtils.isBlank(params == null ? null : params.getPath())
                    ? "_source.md" : params.getPath().trim();
            boolean append = params != null && "append".equalsIgnoreCase(params.getMode());
            var extractedResult = new java.util.concurrent.atomic.AtomicReference<BrowserService.ArticleExtractionResult>();
            return PreparedDocumentEffectSupport.prepare(context, path, false, original -> {
                context.beginExternalPreparation();
                BrowserService.ArticleExtractionResult extracted = browserService.extractArticleWithMetadata(session);
                if (extracted == null || !extracted.success())
                    throw new IllegalStateException("浏览器正文抽取未完成");
                extractedResult.set(extracted);
                String text = extracted.text();
                byte[] chunk = text.getBytes(StandardCharsets.UTF_8);
                if (!append) return DocumentResourceBudget.serialize(out -> out.write(chunk));
                String existing = DocumentResourceBudget.decodeText(original);
                byte[] prefix = existing.isEmpty() ? new byte[0]
                        : "\n\n".getBytes(StandardCharsets.UTF_8);
                return DocumentResourceBudget.serialize(out -> {
                    out.write(original);
                    out.write(prefix);
                    out.write(chunk);
                });
            }, success -> decorateBrowserSources(success, extractedResult.get().sources()));
        } catch (ToolExecutionDeadline.Expired elapsed) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.TIMEOUT, "正文抽取准备已超过执行预算，未派发写入", false));
        } catch (SecurityException denied) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.PERMISSION_DENIED, "正文抽取会话未通过认证", false));
        } catch (RuntimeException unavailable) {
            return PreparedEffectAction.reject(context.observer(), ToolResult.failure(
                    ToolErrorCode.DEPENDENCY_UNAVAILABLE, "正文抽取执行器不可用，未派发写入", false));
        }
    }

    private String decorateBrowserSources(String successJson,
                                          List<WebSearchService.PageMetadata> sources) {
        try {
            ObjectNode result = (ObjectNode) RESULT_JSON.readTree(successJson);
            ArrayNode metadata = result.putArray("source_page_metadata");
            for (WebSearchService.PageMetadata source : sources == null ? List.<WebSearchService.PageMetadata>of() : sources) {
                if (source == null || StringUtils.isBlank(source.sourceUrl())) continue;
                ObjectNode item = metadata.addObject().put("source_url", source.sourceUrl())
                        .put("url", source.sourceUrl());
                if (StringUtils.isNotBlank(source.title())) item.put("title", source.title());
                if (StringUtils.isNotBlank(source.publicationDate())) item.put("publication_date", source.publicationDate());
                if (StringUtils.isNotBlank(source.thumbnailUrl())) {
                    item.put("thumbnail_url", source.thumbnailUrl());
                    item.put("thumbnail_source_url", source.sourceUrl());
                }
                item.put("thumbnail_source", "source_page_metadata");
            }
            return RESULT_JSON.writeValueAsString(result);
        } catch (Exception invalid) {
            throw new IllegalStateException("正文来源元数据格式化失败", invalid);
        }
    }

    private String withBrowserSession(String requestedSession, java.util.function.Function<String, String> operation) {
        try {
            return operation.apply(BrowserSessionIdentity.resolve(requestedSession));
        } catch (SecurityException denied) {
            return errorJson(ToolErrorCode.PERMISSION_DENIED, denied.getMessage());
        }
    }

    // ==================== 云端图像生成（多后端自动降级） ====================

    private void registerImageGenerateTool() {
        registry.register(Tool.builder()
                .name("image_generate")
                .description("生成图片（云端多后端自动降级：ChatAnywhere/MiMo/FAL/SiliconFlow/智谱CogView）。\n" +
                        "适合快速生成概念图、插画等。英文 prompt 效果最好，中文也可以用。\n" +
                        "这是默认出图入口：架构图/流程图也先走它。后端全部失败时工具会被移除，\n" +
                        "届时架构图/流程图改走 render_diagram，插画类如实告知用户。\n" +
                        "后端由工具自动选择，无需关心细节；工具直接返回可渲染的图片链接（Markdown 格式）。\n" +
                        "用户只是要看图时：原样输出图片链接，不要额外解释、不要说\"图片已生成\"。\n" +
                        "用户要求把图写进文档时：先用 todo 拆成「生图 → 定位文档 → 写入图片链接」，\n" +
                        "在主循环里串行执行 image_generate 再写文件；不要派子 Agent，也不要用 ASCII 图凑数。")
                .parameters(Map.of(
                        "prompt", Map.of("type", "string", "description", "图片描述（英文效果最好，尽量详细描述画面内容、风格、光影）", "required", true),
                        "aspect_ratio", Map.of("type", "string", "description", "比例: landscape(横版) / square(方形) / portrait(竖版)，默认 landscape")
                ))
                .sideEffect(ToolConcurrencyPolicy.sideEffectOf("image_generate"))
                .idempotent(ToolConcurrencyPolicy.isIdempotent("image_generate"))
                .streamPrefetchSafe(ToolConcurrencyPolicy.isStreamPrefetchSafe("image_generate"))
                // 内层预算取配置（image.gen.total-budget-seconds，工具到点自己强杀并返回可控终态），
                // 外层闸门 = 预算 + REMOTE_GENERATION 档的 30s 余量。注册期从实际配置派生，
                // 配置调大时闸门自动跟着走 —— 「外层 = 内层 + 余量」不变式由此机械成立，
                // 不会再出现内层 500s / 外层 150s 的倒挂。
                .executionProfile(ToolConcurrencyPolicy.profileOf("image_generate")
                        .withBudget(imageGenerationService.totalBudgetSeconds()))
                .handler(args -> {
                    Map<String, Object> p = parseJson(args);
                    String prompt = (String) p.get("prompt");
                    String ratio = (String) p.getOrDefault("aspect_ratio", "landscape");
                    return imageGenerationService.generate(prompt, ratio);
                })
                .build());
    }

    // ==================== 云端生歌（SenseAudio） ====================

    /**
     * 生歌工具：整首歌由云端产出，本地只负责提交、续查、下载落盘。
     *
     * <p>超时闸门在 {@code ToolConcurrencyPolicy} 里按 {@link SongGenerateParams#outerGateSeconds()}
     * 登记。这个数字必须比工具内部的轮询预算宽 —— 外层先触发会被判成「终态未知」并中止整轮。
     */
    private void registerSongGenerateTool() {
        registry.register(SongGenerateParams.TOOL_NAME,
                "创作一整首歌（作词 + 作曲 + 演唱），走 SenseAudio 云端，约需 3 分钟。\n" +
                "不需要本地算力。成功后返回可直接播放的音频链接（Markdown 格式）；" +
                "音频已由工具下载到本地，不要自己再去下载或转存。\n" +
                "用户只是要听歌时：原样输出音频链接，不要额外解释、不要说「歌曲已生成」。\n" +
                "若返回 status=PENDING（歌还在生成）：先告诉用户还在生成中，" +
                "下一轮再调一次 song_generate 并把 taskId 原样传回来续查，不要重复提交。",
                SongGenerateParams.class,
                songGenerationService::generate);
    }

    private void registerMiniMaxMusicTool() {
        registry.register(MiniMaxMusicParams.TOOL_NAME,
                "用 MiniMax Music 生成一首带人声（或纯音乐）的歌，同步接口，约 1～3 分钟。\n" +
                "SenseAudio 的 song_generate 人声失败时改用本工具。\n" +
                "有歌词就传 lyrics；没有歌词只传 prompt，服务会先写词再作曲。\n" +
                "成功后返回可播放的 Markdown 音频链接，不要自己再下载。",
                MiniMaxMusicParams.class,
                miniMaxMusicService::generate);
    }

    private void registerLyriaMusicTool() {
        registry.register(LyriaMusicParams.TOOL_NAME,
                "用 Google Lyria 3.5 生成一首带人声（或纯音乐）的完整歌曲，同步接口，约 2～4 分钟。\n" +
                "SenseAudio 的 song_generate 人声失败时改用本工具。需要 GEMINI_API_KEY。\n" +
                "prompt 必填，可在文案里写时长；有歌词就传 lyrics。\n" +
                "成功后返回可播放的 Markdown 音频链接，不要自己再下载。",
                LyriaMusicParams.class,
                lyriaMusicService::generate);
    }


    private void registerSkillTools() {
        // skill_list - 列出所有已安装的 skill
        registry.registerStructured("skill_list",
                "List installed skills with name and description. Use this first to see what skills are available.",
                Map.of(),
                args -> {
                    String summary = skillStore.getSkillListSummary();
                    return ToolResult.success(summary.isEmpty() ? "No skills installed." : summary);
                });

        // skill_view - 加载 skill 完整内容
        registry.registerStructured("skill_view",
                "Load full content of a skill by name. Optionally load a sub-file (references, templates, scripts).",
                Map.of(
                        "name", Map.of("type", "string", "description", "Skill name", "required", true),
                        "file_path", Map.of("type", "string", "description", "Optional sub-file path like references/api.md")
                ),
                args -> {
                    Map<String, Object> p = parseJson(args);
                    String name = p.get("name") instanceof String value ? value.trim() : "";
                    String filePath = p.get("file_path") instanceof String value ? value.trim() : "";
                    if (name.isEmpty()) {
                        return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, "name is required", false);
                    }
                    if (!filePath.isEmpty()) {
                        SkillStore.SkillFileResult result = skillStore.readSkillFile(name, filePath);
                        return switch (result.status()) {
                            case FOUND -> ToolResult.success(result.content());
                            case PATH_REJECTED -> ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                                    "Skill file path is outside the skill directory", false);
                            case NOT_FOUND -> ToolResult.failure(ToolErrorCode.NOT_FOUND,
                                    "File not found: " + name + "/" + filePath, false);
                            case READ_FAILED -> ToolResult.failure(ToolErrorCode.INTERNAL_ERROR,
                                    "Unable to read skill file: " + name + "/" + filePath, false);
                        };
                    }
                    String content = skillStore.viewSkill(name);
                    return content == null
                            ? ToolResult.failure(ToolErrorCode.NOT_FOUND, "Skill not found: " + name, false)
                            : ToolResult.success(content);
                });

        // skill_manage - 创建/编辑/删除 skill. The mutation publisher is intentionally
        // unavailable until directory creation/deletion and the skill root are modeled
        // as one prepared, durably observed effect. Do not call SkillStore CRUD here:
        // a direct model-facing handler would bypass the effect journal even when the
        // registry is running in a non-strict compatibility profile.
        registry.registerStructured("skill_manage",
                "Skill mutation is temporarily unavailable: it requires a prepared, durably observed publisher. Listing and viewing skills remain available.",
                Map.of(
                        "action", Map.of("type", "string", "description", "create | edit | patch | delete", "required", true),
                        "name", Map.of("type", "string", "description", "Skill name (lowercase, hyphens)", "required", true),
                        "description", Map.of("type", "string", "description", "Brief description (for create)"),
                        "content", Map.of("type", "string", "description", "Full SKILL.md body (for create/edit)"),
                        "category", Map.of("type", "string", "description", "Optional category subfolder (for create)"),
                        "old_text", Map.of("type", "string", "description", "Text to find (for patch)"),
                        "new_text", Map.of("type", "string", "description", "Replacement text (for patch)")
                ),
                args -> {
                    Map<String, Object> input = parseJson(args);
                    try {
                        return skillMutationPublisher.publish(new SkillMutationIntent(
                                stringOrNull(input.get("action")), stringOrNull(input.get("name")),
                                stringOrNull(input.get("description")), stringOrNull(input.get("content")),
                                stringOrNull(input.get("category")), stringOrNull(input.get("old_text")),
                                stringOrNull(input.get("new_text"))));
                    } catch (IllegalArgumentException invalid) {
                        return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, invalid.getMessage(), false);
                    }
                });
    }

    private static String stringOrNull(Object value) {
        if (value == null || value instanceof String) return (String) value;
        throw new IllegalArgumentException("skill mutation arguments must be strings");
    }

    // ==================== 文件操作实现 ====================

    /** 默认 workspace：与 AgentDataPaths 对齐（miniagent.data.dir/workspace） */
    public static Path defaultWorkspaceRoot() {
        String data = System.getProperty("miniagent.data.dir");
        Path base = (StringUtils.isNotBlank(data))
                ? Path.of(data)
                : Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path workspace = base.resolve("workspace").toAbsolutePath().normalize();
        if (PathGuard.isLocalFilesystemAccess()) return workspace;
        Long user = OwnerContext.currentUserId();
        if (user == null || user <= 0) throw new IllegalStateException("服务端工具工作区需要已认证的用户上下文");
        return workspace.resolve(user.toString());
    }

    /** 有效 workspace 根：子 Agent 可覆盖为独立目录 */
    public static Path effectiveWorkspaceRoot() {
        Path override = WorkspaceContext.getRootOverride();
        return Objects.nonNull(override) ? override.toAbsolutePath().normalize() : defaultWorkspaceRoot();
    }

    /**
     * {@code exec_command} 的工作目录。
     *
     * <p>必须是"生效工作区"而不是默认工作区：会话绑定项目目录、子 Agent 隔离目录都通过
     * {@link WorkspaceContext#getRootOverride()} 生效，写死默认值会让命令跑在别处 ——
     * 文件写进项目、构建产物落在数据目录，且子 Agent 能在父工作区里互相踩（审计 CMD-05）。</p>
     *
     * <p>目录不存在时建出来：绑定目录在校验阶段已存在，但子 Agent 目录可能还没创建。</p>
     */
    static File execWorkingDirectory() {
        File dir = effectiveWorkspaceRoot().toFile();
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    /** 为子 Agent 准备独立写出目录：workspace/_sub/{safeId}/ */
    public static Path prepareSubagentWorkspace(String subSessionId) {
        String safe = Objects.isNull(subSessionId) ? "sub" : subSessionId.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 80) {
            safe = safe.substring(0, 80);
        }
        Path root = defaultWorkspaceRoot().resolve("_sub").resolve(safe).toAbsolutePath().normalize();
        try {
            java.nio.file.Files.createDirectories(root);
        } catch (Exception e) {
            throw new IllegalStateException("无法创建子 Agent workspace: " + root, e);
        }
        return root;
    }

    /**
     * 当前任务名（线程隔离，用于路由写文件到任务子目录）
     * AgentChatApplicationService 在每次用户消息时更新该值。
     */
    private static final ThreadLocal<String> currentTaskName = ThreadLocal.withInitial(() -> "default");

    public static void setCurrentTaskName(String name) {
        if (StringUtils.isBlank(name)) {
            currentTaskName.set("default");
            return;
        }
        // 1. 只取首行
        String slug = name.split("[\r\n]", 2)[0];
        // 2. 替换 Windows/Linux 非法路径字符、控制符和非 ASCII 字符。
        // Windows cmd/python 对中文路径容易乱码，工具工作目录统一用 ASCII slug。
        slug = slug.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_")
                .replaceAll("[^a-zA-Z0-9._-]", "_");
        // 3. 合并连续下划线，去首尾
        slug = slug.replaceAll("_{2,}", "_").replaceAll("^_|_$", "");
        // 4. 截断到 40 字符
        if (slug.length() > 40) {
            slug = slug.substring(0, 40);
        }
        currentTaskName.set(StringUtils.isBlank(slug) ? "task_" + Integer.toHexString(name.hashCode()) : slug);
    }

    public static String currentTaskName() {
        return currentTaskName.get();
    }

    public static void restoreTaskName(String name) {
        currentTaskName.set(StringUtils.isBlank(name) ? "default" : name);
    }

    public static void clearCurrentTaskName() {
        currentTaskName.remove();
    }

    private static final int READ_LINE_CAP = 4000;
    private static final int READ_CHAR_RANGE_CAP = 8000;
    private static final int READ_MAX_LINES = 200;
    // AgentLoop clamps read_file tool results at 10k chars. Leave room for line prefixes
    // and metadata so this tool's own continuation cursor is emitted before that clamp.
    private static final int READ_RESPONSE_CHAR_BUDGET = 8_000;
    private static final int READ_INDEX_TRIGGER_LINES = 128;
    private static final int READ_INDEX_TRIGGER_CHARS = 16_000;
    private static final int READ_INDEX_CACHE_ENTRIES = 16;
    private static final int READ_INDEX_MAX_CHECKPOINTS = 8192;

    private record ReadCheckpoint(int lineNo, long charOffset, long byteOffset) {}
    private record ReadFileState(long size, java.nio.file.attribute.FileTime modified, Object fileKey) {}
    private record ReadFileIndex(ReadFileState state, List<ReadCheckpoint> checkpoints,
                                 ReadCheckpoint coverage, boolean eof, int totalLines) {}

    /**
     * Bounded sparse UTF-8 position indexes. The index stores positions only, never file
     * contents, and is invalidated by ordinary file metadata changes.
     */
    private final Map<String, ReadFileIndex> readFileIndexCache =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ReadFileIndex> eldest) {
                    return size() > READ_INDEX_CACHE_ENTRIES;
                }
            });

    private record ReadLineSlice(String text, int startOffset, long totalChars,
                                 boolean truncatedBefore, boolean truncatedAfter) {
        boolean truncated() { return truncatedBefore || truncatedAfter; }
    }

    private String readFile(String path, int offset, int limit) {
        return readFile(path, offset, limit, false, 0, READ_CHAR_RANGE_CAP);
    }

    private String readFile(String path, int offset, int limit, boolean charRange,
                            int charOffset, int charLimit) {
        Path target = null;
        try {
            target = resolveReadPath(path);
            if (!Files.exists(target)) {
                return errorJson(ToolErrorCode.NOT_FOUND, "文件不存在: " + path);
            }
            if (offset < 1) {
                return errorJson(ToolErrorCode.INVALID_ARGUMENT, "offset 必须大于等于 1");
            }
            if (limit < 1 || limit > READ_MAX_LINES) {
                return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                        "limit 必须在 1 到 " + READ_MAX_LINES + " 之间（默认 200）");
            }
            if (charOffset < 0) {
                return errorJson(ToolErrorCode.INVALID_ARGUMENT, "char_offset 必须大于等于 0");
            }
            if (charRange && (charLimit < 1 || charLimit > READ_CHAR_RANGE_CAP)) {
                return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                        "char_limit 必须在 1 到 " + READ_CHAR_RANGE_CAP + " 之间");
            }
            int from = offset;
            int maxLines = limit;
            if (charRange && maxLines != 1) {
                return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                        "char_offset/char_limit 仅支持 limit=1；请用 offset 指定目标行号");
            }
            int requestedCharOffset = charOffset;
            int requestedCharLimit = charLimit;

            ReadFileIndex index = null;
            ReadCheckpoint checkpoint = new ReadCheckpoint(1, 0, 0);
            if (from > READ_INDEX_TRIGGER_LINES
                    || (charRange && requestedCharOffset >= READ_INDEX_TRIGGER_CHARS)) {
                index = readFileIndex(target, from, charRange, requestedCharOffset);
                checkpoint = nearestCheckpoint(index, from,
                        charRange ? requestedCharOffset : 0, charRange);
            }
            StringBuilder sb = new StringBuilder();
            int lineNo = checkpoint.lineNo() - 1;
            int written = 0;
            int returnedCharsTotal = 0;
            boolean hitLimit = false;
            boolean lineTruncated = false;
            boolean responseLimit = false;
            List<String> truncatedLines = new ArrayList<>();
            int returnedCharOffset = charRange ? requestedCharOffset : 0;
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            try (var channel = java.nio.channels.FileChannel.open(target, java.nio.file.StandardOpenOption.READ)) {
                channel.position(checkpoint.byteOffset());
                try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                        java.nio.channels.Channels.newInputStream(channel), decoder), 8192)) {
                while (lineNo + 1 < from) {
                    if (!skipPhysicalLine(reader)) break;
                    lineNo++;
                }
                while (true) {
                    if (lineNo + 1 < from) break;
                    if (written >= maxLines) {
                        reader.mark(1);
                        if (reader.read() >= 0) hitLimit = true;
                        reader.reset();
                        break;
                    }
                    if (returnedCharsTotal >= READ_RESPONSE_CHAR_BUDGET) {
                        reader.mark(2);
                        int next = reader.read();
                        reader.reset();
                        responseLimit = next >= 0;
                        break;
                    }
                    int sliceOffset = charRange && lineNo + 1 == from ? requestedCharOffset : 0;
                    int remainingBudget = READ_RESPONSE_CHAR_BUDGET - returnedCharsTotal;
                    int sliceLimit = charRange && lineNo + 1 == from
                            ? Math.min(requestedCharLimit, remainingBudget)
                            : Math.min(READ_LINE_CAP, remainingBudget);
                    ReadLineSlice line = readLineSlice(reader,
                            lineNo + 1 == checkpoint.lineNo() ? checkpoint.charOffset() : 0,
                            sliceOffset, sliceLimit);
                    if (line == null) break;
                    lineNo++;
                    if (charRange && lineNo == from && line.totalChars() >= 0
                            && requestedCharOffset > line.totalChars()) {
                        return errorJson(ToolErrorCode.INVALID_ARGUMENT,
                                "char_offset=" + requestedCharOffset + " 超出目标行长度 total_chars="
                                        + line.totalChars());
                    }
                    sb.append(lineNo).append('|').append(line.text());
                    int returnedChars = line.text().codePointCount(0, line.text().length());
                    returnedCharsTotal += returnedChars;
                    if (line.truncated()) {
                        lineTruncated = true;
                        sb.append(" [read_file 行内截断：char_offset=").append(line.startOffset())
                                .append("，已返回=").append(returnedChars)
                                .append("，total_chars=")
                                .append(line.totalChars() < 0 ? "unknown" : line.totalChars())
                                .append("，next_char_offset=")
                                .append(line.startOffset() + returnedChars).append(']');
                        truncatedLines.add(lineNo + ":" + line.startOffset() + ":"
                                + line.startOffset() + returnedChars);
                    }
                    sb.append('\n');
                    written++;
                    if (line.truncated()) {
                        responseLimit = returnedCharsTotal >= READ_RESPONSE_CHAR_BUDGET;
                        break;
                    }
                }
                }
            }
            boolean partial = from > 1 || hitLimit || lineTruncated || responseLimit;
            // A line cap is a partial read too. Never authorize whole-file overwrite based on a slice.
            rememberRead(target, partial);
            if (written == 0 && lineNo > 0 && from > lineNo) {
                return "{\"error\":\"起始行 " + offset + " 超出文件末尾，该文件共 "
                        + lineNo + " 行\"}";
            }
            if (written == 0 && lineNo == 0) {
                return "";
            }
            String metadata = "[read_file path=" + target.toAbsolutePath().normalize()
                    + " line_offset=" + from + " char_offset=" + returnedCharOffset
                    + " char_limit=" + (charRange ? requestedCharLimit : READ_LINE_CAP)
                    + " lines_returned=" + written
                    + " partial=" + partial
                    + (hitLimit ? " reason=line_limit next_line_offset=" + (lineNo + 1) : "")
                    + (responseLimit ? " reason=response_char_limit"
                            + (lineTruncated ? "" : " next_line_offset=" + (lineNo + 1)) : "")
                    + (truncatedLines.isEmpty() ? "" : " truncated_lines=" + String.join(",", truncatedLines))
                    + "]\n";
            return metadata + sb;
        } catch (CharacterCodingException invalidUtf8) {
            String diagnostic = target == null
                    ? "read_file 只支持 UTF-8 文本；请确认路径指向文本文件。"
                    : TextFileReadDiagnostic.forPath(target);
            return errorJson(ToolErrorCode.INVALID_ARGUMENT, diagnostic);
        } catch (SecurityException denied) {
            return errorJson(ToolErrorCode.PERMISSION_DENIED, denied.getMessage());
        } catch (java.nio.file.InvalidPathException invalidPath) {
            return errorJson(ToolErrorCode.INVALID_ARGUMENT, "文件路径无效: " + invalidPath.getMessage());
        } catch (Exception e) {
            return errorJson(ToolErrorCode.EXECUTION_FAILED,
                    "读取文件失败: " + Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()));
        }
    }

    private ToolResult inspectWorkspaceImage(String argumentsJson) {
        try {
            var arguments = RESULT_JSON.readTree(argumentsJson);
            WorkspaceImageInspection.Descriptor image = WorkspaceImageInspection.inspect(
                    effectiveWorkspaceRoot(), arguments == null ? "" : arguments.path("path").asText(""));
            ObjectNode result = RESULT_JSON.createObjectNode();
            result.put("success", true);
            result.put("message", "图片已验证并作为本轮视觉观察提供给模型；这不替代交互验收。 ");
            result.put("width", image.width());
            result.put("height", image.height());
            result.put("sizeBytes", image.sizeBytes());
            ArrayNode images = result.putArray("tool_images");
            ObjectNode descriptor = images.addObject();
            descriptor.put("path", image.path().toString());
            descriptor.put("mimeType", image.mimeType());
            return ToolResult.success(RESULT_JSON.writeValueAsString(result));
        } catch (Exception invalid) {
            String detail = invalid instanceof IllegalArgumentException
                    ? Objects.requireNonNullElse(invalid.getMessage(), "图片参数或格式无效")
                    : "图片读取/解码失败（" + invalid.getClass().getSimpleName() + "）";
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                    "image_inspect 无法检查图片：" + detail
                            + "。请确认文件位于当前 workspace、格式为有效 PNG/JPEG，且不超过大小/尺寸上限。",
                    false);
        }
    }

    /**
     * Reads at most {@code cap} Unicode code points from a physical line. It deliberately
     * stops after one look-ahead character instead of scanning the rest of a huge minified
     * line just to report its total length.
     */
    private static ReadLineSlice readLineSlice(java.io.BufferedReader reader, long baseOffset,
                                               int sliceOffset, int cap) throws java.io.IOException {
        reader.mark(4);
        int first = reader.read();
        reader.reset();
        if (first < 0) return null;

        StringBuilder sb = new StringBuilder(Math.min(cap, 4096));
        long totalChars = Math.max(0, baseOffset);
        int returnedChars = 0;
        while (true) {
            int ch = reader.read();
            if (ch < 0) {
                return new ReadLineSlice(sb.toString(), sliceOffset, totalChars,
                        sliceOffset > 0, false);
            }
            if (ch == '\n') {
                return new ReadLineSlice(sb.toString(), sliceOffset, totalChars,
                        sliceOffset > 0, false);
            }
            if (ch == '\r') {
                // Preserve the existing read_file normalization: CR is omitted and LF ends a line.
                continue;
            }

            int codePoint = ch;
            if (Character.isHighSurrogate((char) ch)) {
                reader.mark(1);
                int low = reader.read();
                if (low >= 0 && Character.isLowSurrogate((char) low)) {
                    codePoint = Character.toCodePoint((char) ch, (char) low);
                } else {
                    reader.reset();
                }
            }
            if (totalChars >= sliceOffset && returnedChars < cap) {
                sb.appendCodePoint(codePoint);
                returnedChars++;
            }
            totalChars++;

            if (returnedChars >= cap && totalChars >= (long) sliceOffset + cap) {
                reader.mark(4);
                int lookAhead = reader.read();
                while (lookAhead == '\r') lookAhead = reader.read();
                boolean hasMore = lookAhead >= 0 && lookAhead != '\n';
                reader.reset();
                if (hasMore) {
                    return new ReadLineSlice(sb.toString(), sliceOffset, -1,
                            sliceOffset > 0, true);
                }
                // The requested slice ended exactly at line end; consume the delimiter and
                // return a known line length rather than marking a false truncation.
            }
        }
    }

    private static boolean skipPhysicalLine(java.io.BufferedReader reader) throws java.io.IOException {
        boolean sawAny = false;
        int ch;
        while ((ch = reader.read()) >= 0) {
            sawAny = true;
            if (ch == '\n') return true;
        }
        return sawAny;
    }

    private ReadFileIndex readFileIndex(Path target, int targetLine, boolean charRange,
                                        int targetCharOffset) throws java.io.IOException {
        String key = observationKey(target);
        ReadFileState state = readFileState(target);
        ReadFileIndex cached;
        synchronized (readFileIndexCache) {
            cached = readFileIndexCache.get(key);
            if (cached != null && !cached.state().equals(state)) {
                readFileIndexCache.remove(key);
                cached = null;
            }
            if (cached != null && indexCovers(cached, targetLine, charRange, targetCharOffset)) return cached;
        }

        ReadFileIndex built = buildReadFileIndex(target, state, cached,
                targetLine, charRange, targetCharOffset);
        if (!state.equals(readFileState(target))) {
            throw new java.io.IOException("文件在建立读取索引时发生变化，请重新读取");
        }
        synchronized (readFileIndexCache) {
            readFileIndexCache.put(key, built);
        }
        return built;
    }

    private static boolean indexCovers(ReadFileIndex index, int targetLine,
                                      boolean charRange, int targetCharOffset) {
        if (index.eof()) return true;
        ReadCheckpoint coverage = index.coverage();
        if (coverage.lineNo() > targetLine) return true;
        if (coverage.lineNo() < targetLine) return false;
        return !charRange || coverage.charOffset() >= targetCharOffset;
    }

    private static ReadFileState readFileState(Path target) throws java.io.IOException {
        var attributes = Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class);
        return new ReadFileState(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey());
    }

    private static ReadFileIndex buildReadFileIndex(Path target, ReadFileState state,
                                                    ReadFileIndex previous, int targetLine,
                                                    boolean charRange, int targetCharOffset)
            throws java.io.IOException {
        if (previous != null && previous.eof()) return previous;
        long stride = Math.max(READ_INDEX_TRIGGER_CHARS,
                (state.size() + (READ_INDEX_MAX_CHECKPOINTS / 2L) - 1)
                        / (READ_INDEX_MAX_CHECKPOINTS / 2L));
        long lineStride = Math.max(64, stride);
        List<ReadCheckpoint> checkpoints = previous == null
                ? new ArrayList<>() : new ArrayList<>(previous.checkpoints());
        ReadCheckpoint start = previous == null ? new ReadCheckpoint(1, 0, 0) : previous.coverage();
        if (checkpoints.isEmpty()) checkpoints.add(start);
        long lineNo = start.lineNo();
        long lineChars = start.charOffset();
        boolean currentLineExists = lineChars > 0;
        int totalLines = 0;
        long[] position = {start.byteOffset()};
        try (var input = new java.io.BufferedInputStream(Files.newInputStream(target), 64 * 1024)) {
            input.skipNBytes(start.byteOffset());
            int codePoint;
            while (true) {
                long codePointStart = position[0];
                codePoint = readUtf8CodePoint(input, position);
                if (codePoint < 0) break;
                if (lineNo == targetLine && !currentLineExists
                        && (!charRange || targetCharOffset == 0)) {
                    ReadCheckpoint coverage = forceCheckpoint(checkpoints,
                            new ReadCheckpoint(Math.toIntExact(lineNo), 0, codePointStart));
                    return new ReadFileIndex(state, List.copyOf(checkpoints), coverage, false, 0);
                }
                if (codePoint == '\n') {
                    if (charRange && lineNo == targetLine && targetCharOffset > lineChars) {
                        ReadCheckpoint coverage = forceCheckpoint(checkpoints,
                                new ReadCheckpoint(Math.toIntExact(lineNo), lineChars, codePointStart));
                        return new ReadFileIndex(state, List.copyOf(checkpoints), coverage, false, 0);
                    }
                    lineNo++;
                    lineChars = 0;
                    currentLineExists = false;
                    if ((lineNo - 1) % lineStride == 0 && checkpoints.size() < READ_INDEX_MAX_CHECKPOINTS) {
                        addCheckpoint(checkpoints, new ReadCheckpoint(
                                Math.toIntExact(lineNo), 0, position[0]));
                    }
                } else {
                    currentLineExists = true;
                    if (codePoint == '\r') continue;
                    lineChars++;
                    if (lineChars % stride == 0 && checkpoints.size() < READ_INDEX_MAX_CHECKPOINTS) {
                        addCheckpoint(checkpoints, new ReadCheckpoint(
                                Math.toIntExact(lineNo), lineChars, position[0]));
                    }
                    if (charRange && lineNo == targetLine && lineChars >= targetCharOffset) {
                        ReadCheckpoint coverage = forceCheckpoint(checkpoints,
                                new ReadCheckpoint(Math.toIntExact(lineNo), lineChars, position[0]));
                        return new ReadFileIndex(state, List.copyOf(checkpoints), coverage, false, 0);
                    }
                }
            }
            totalLines = currentLineExists ? Math.toIntExact(lineNo) : Math.toIntExact(Math.max(0, lineNo - 1));
        } catch (ArithmeticException tooManyLines) {
            throw new java.io.IOException("文件行数超过 read_file 可索引范围", tooManyLines);
        }
        ReadCheckpoint coverage = forceCheckpoint(checkpoints,
                new ReadCheckpoint(Math.toIntExact(lineNo), lineChars, position[0]));
        return new ReadFileIndex(state, List.copyOf(checkpoints), coverage, true, totalLines);
    }

    private static void addCheckpoint(List<ReadCheckpoint> checkpoints, ReadCheckpoint next) {
        if (checkpoints.isEmpty() || checkpoints.get(checkpoints.size() - 1).byteOffset() != next.byteOffset()) {
            checkpoints.add(next);
        }
    }

    private static ReadCheckpoint forceCheckpoint(List<ReadCheckpoint> checkpoints, ReadCheckpoint next) {
        if (!checkpoints.isEmpty() && checkpoints.get(checkpoints.size() - 1).byteOffset() == next.byteOffset()) {
            return checkpoints.get(checkpoints.size() - 1);
        }
        if (checkpoints.size() >= READ_INDEX_MAX_CHECKPOINTS) {
            // Preserve the initial anchor and recent continuation points inside a hard memory cap.
            checkpoints.remove(Math.max(1, checkpoints.size() - 2));
        }
        checkpoints.add(next);
        return next;
    }

    private static ReadCheckpoint nearestCheckpoint(ReadFileIndex index, int lineNo,
                                                   long charOffset, boolean charRange) {
        ReadCheckpoint nearest = index.checkpoints().get(0);
        for (ReadCheckpoint candidate : index.checkpoints()) {
            if (candidate.lineNo() > lineNo) break;
            if (!charRange && candidate.lineNo() == lineNo && candidate.charOffset() > 0) continue;
            if (charRange && candidate.lineNo() == lineNo && candidate.charOffset() > charOffset) continue;
            if (candidate.lineNo() > nearest.lineNo()
                    || (candidate.lineNo() == nearest.lineNo()
                    && candidate.charOffset() > nearest.charOffset())) {
                nearest = candidate;
            }
        }
        return nearest;
    }

    /** Strictly validates UTF-8 while building byte-position checkpoints. */
    private static int readUtf8CodePoint(java.io.InputStream input, long[] position) throws java.io.IOException {
        int first = input.read();
        if (first < 0) return -1;
        position[0]++;
        if (first <= 0x7f) return first;
        if (first >= 0xc2 && first <= 0xdf) {
            int b2 = readUtf8Continuation(input, position);
            return ((first & 0x1f) << 6) | (b2 & 0x3f);
        }
        if (first >= 0xe0 && first <= 0xef) {
            int b2 = readUtf8Continuation(input, position);
            int b3 = readUtf8Continuation(input, position);
            if ((first == 0xe0 && b2 < 0xa0) || (first == 0xed && b2 >= 0xa0)) {
                throw new java.nio.charset.MalformedInputException(1);
            }
            return ((first & 0x0f) << 12) | ((b2 & 0x3f) << 6) | (b3 & 0x3f);
        }
        if (first >= 0xf0 && first <= 0xf4) {
            int b2 = readUtf8Continuation(input, position);
            int b3 = readUtf8Continuation(input, position);
            int b4 = readUtf8Continuation(input, position);
            if ((first == 0xf0 && b2 < 0x90) || (first == 0xf4 && b2 > 0x8f)) {
                throw new java.nio.charset.MalformedInputException(1);
            }
            return ((first & 0x07) << 18) | ((b2 & 0x3f) << 12)
                    | ((b3 & 0x3f) << 6) | (b4 & 0x3f);
        }
        throw new java.nio.charset.MalformedInputException(1);
    }

    private static int readUtf8Continuation(java.io.InputStream input, long[] position)
            throws java.io.IOException {
        int next = input.read();
        if (next < 0) throw new java.nio.charset.MalformedInputException(1);
        position[0]++;
        if ((next & 0xc0) != 0x80) throw new java.nio.charset.MalformedInputException(1);
        return next;
    }

    private static final int READ_PACKAGE_MAX_FILES = 24;
    private static final int READ_PACKAGE_MAX_FILE_CHARS = 4_000;
    private static final int READ_PACKAGE_MAX_RESPONSE_CHARS = 12_000;
    private static final int READ_PACKAGE_METADATA_RESERVE = 900;
    private static final int READ_PACKAGE_MAX_DIRECTORY_ENTRIES = 2_048;
    private static final int READ_PACKAGE_MAX_MODULE_ENTRIES = 1_024;
    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false",
            "null", "_");

    private record PackageSource(Path directory, String rootKind) {}
    private record PackagePrefix(String text, boolean truncated) {}

    private ToolResult readPackage(String packageName, int requestedMaxCharsPerFile) {
        if (!validJavaPackageName(packageName)) {
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                    "packageName 必须是合法的点分隔 Java 包名，例如 com.example.service；不接受路径、绝对路径或 ..", false);
        }
        if (requestedMaxCharsPerFile < 1) {
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                    "maxCharsPerFile 必须大于 0", false);
        }

        int perFileLimit = Math.min(requestedMaxCharsPerFile, READ_PACKAGE_MAX_FILE_CHARS);
        try {
            String userDir = System.getProperty("user.dir");
            if (StringUtils.isBlank(userDir)) {
                return ToolResult.failure(ToolErrorCode.NOT_FOUND, "项目根目录未配置，无法定位 Java 源码", false);
            }
            Path projectRoot = Path.of(userDir).toAbsolutePath().normalize();
            if (!Files.isDirectory(projectRoot)) {
                return ToolResult.failure(ToolErrorCode.NOT_FOUND, "项目根目录不存在", false);
            }

            List<PackageSource> matches = locatePackageSources(projectRoot, packageName);
            if (matches.isEmpty()) {
                return ToolResult.failure(ToolErrorCode.NOT_FOUND,
                        "未在项目根或直接子模块的 src/main/java 中找到包: " + packageName, false);
            }
            if (matches.size() > 1) {
                return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                        "包名在多个常规源码根中重复，无法安全选择: " + packageName, false);
            }

            PackageSource source = matches.get(0);
            List<Path> files = new ArrayList<>();
            boolean partial = false;
            int scannedEntries = 0;
            try (var entries = Files.newDirectoryStream(source.directory())) {
                for (Path entry : entries) {
                    if (++scannedEntries > READ_PACKAGE_MAX_DIRECTORY_ENTRIES) {
                        partial = true;
                        break;
                    }
                    if (Files.isSymbolicLink(entry)
                            || !Files.isRegularFile(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            || !entry.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".java")) {
                        continue;
                    }
                    try {
                        PathGuard.assertAllowed(entry, "read_package");
                    } catch (SecurityException sensitiveOrDenied) {
                        // Do not turn package listing into a route around the global
                        // credential deny rule. Other safe source files can still be read.
                        partial = true;
                        continue;
                    }
                    files.add(entry);
                    if (files.size() > READ_PACKAGE_MAX_FILES) {
                        partial = true;
                    }
                }
            }
            files.sort(Comparator.comparing(path -> path.getFileName().toString(), String.CASE_INSENSITIVE_ORDER));
            if (files.size() > READ_PACKAGE_MAX_FILES) {
                files = new ArrayList<>(files.subList(0, READ_PACKAGE_MAX_FILES));
            }

            int bodyBudget = READ_PACKAGE_MAX_RESPONSE_CHARS - READ_PACKAGE_METADATA_RESERVE;
            StringBuilder body = new StringBuilder(Math.min(bodyBudget, 4096));
            int filesReturned = 0;
            int truncatedFiles = 0;
            for (Path file : files) {
                String fileName = safePackageFileName(file.getFileName().toString());
                String heading = "=== " + fileName + " ===\n";
                int available = bodyBudget - body.length();
                if (available <= heading.length() + 1) {
                    partial = true;
                    break;
                }
                body.append(heading);
                available = bodyBudget - body.length();
                int fileLimit = Math.min(perFileLimit, Math.max(0, available - 1));
                if (fileLimit <= 0) {
                    body.setLength(body.length() - heading.length());
                    partial = true;
                    break;
                }
                PackagePrefix prefix;
                try {
                    prefix = readUtf8Prefix(file, fileLimit);
                } catch (java.nio.charset.CharacterCodingException malformedUtf8) {
                    return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                            "Java 源文件不是有效 UTF-8，已停止读取包内容", false);
                }
                body.append(prefix.text()).append('\n');
                filesReturned++;
                if (prefix.truncated()) {
                    truncatedFiles++;
                    partial = true;
                }
                if (body.length() >= bodyBudget) {
                    partial = true;
                    break;
                }
            }

            String metadata = "[read_package package=" + packageName
                    + " root=" + source.rootKind()
                    + " files_returned=" + filesReturned
                    + " truncated_files=" + truncatedFiles
                    + " partial=" + partial + "]\n";
            String result = metadata + body;
            if (result.length() > READ_PACKAGE_MAX_RESPONSE_CHARS) {
                // Metadata is deliberately reserved, but keep a final invariant in case
                // package/source names grow or the format changes later.
                int budget = Math.max(0, READ_PACKAGE_MAX_RESPONSE_CHARS - metadata.length());
                result = metadata + body.substring(0, Math.min(body.length(), budget));
            }
            return ToolResult.success(result);
        } catch (SecurityException denied) {
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    Objects.requireNonNullElse(denied.getMessage(), "源码包访问被拒绝"), false);
        } catch (java.nio.file.InvalidPathException invalid) {
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, "Java 包名无效", false);
        } catch (java.nio.file.AccessDeniedException denied) {
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, "无权读取该 Java 包源码", false);
        } catch (java.io.IOException failure) {
            return ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                    "读取 Java 包失败: " + Objects.requireNonNullElse(failure.getMessage(), "I/O error"), false);
        }
    }

    private static List<PackageSource> locatePackageSources(Path projectRoot, String packageName)
            throws java.io.IOException {
        List<PackageSource> sources = new ArrayList<>();
        Path projectSourceRoot = projectRoot.resolve("src").resolve("main").resolve("java");
        addPackageSource(sources, projectSourceRoot, "project", packageName);

        int inspected = 0;
        int moduleCount = 0;
        try (var children = Files.list(projectRoot)) {
            var iterator = children.iterator();
            while (iterator.hasNext()) {
                Path child = iterator.next();
                if (++inspected > READ_PACKAGE_MAX_MODULE_ENTRIES) {
                    throw new java.io.IOException("项目根直接子项超过 read_package 的发现上限");
                }
                if (Files.isSymbolicLink(child)
                        || !Files.isDirectory(child, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path moduleSourceRoot = child.resolve("src").resolve("main").resolve("java");
                if (Files.isDirectory(moduleSourceRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(moduleSourceRoot)) {
                    if (++moduleCount > READ_PACKAGE_MAX_FILES) {
                        throw new java.io.IOException("项目直接子模块源码根超过 read_package 的发现上限");
                    }
                    addPackageSource(sources, moduleSourceRoot, "module:" + safePackageFileName(
                            child.getFileName().toString()), packageName);
                }
            }
        }
        sources.sort(Comparator.comparing(PackageSource::rootKind, String.CASE_INSENSITIVE_ORDER));
        return sources;
    }

    private static void addPackageSource(List<PackageSource> matches, Path sourceRoot,
                                         String rootKind, String packageName) throws java.io.IOException {
        if (!Files.isDirectory(sourceRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(sourceRoot)) {
            return;
        }
        Path candidate = sourceRoot;
        for (String segment : packageName.split("\\.")) candidate = candidate.resolve(segment);
        if (!Files.isDirectory(candidate)) return;
        Path realSourceRoot = sourceRoot.toRealPath();
        Path realCandidate = candidate.toRealPath();
        if (!realCandidate.startsWith(realSourceRoot)) {
            throw new SecurityException("包路径通过符号链接越出常规 Java 源码根，已拒绝读取");
        }
        PathGuard.assertAllowed(realSourceRoot, "read_package source root");
        PathGuard.assertAllowed(realCandidate, "read_package");
        matches.add(new PackageSource(realCandidate, rootKind));
    }

    private static boolean validJavaPackageName(String packageName) {
        if (packageName == null || packageName.isBlank() || packageName.length() > 512) return false;
        String[] segments = packageName.split("\\.", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || JAVA_KEYWORDS.contains(segment)) return false;
            int offset = 0;
            int first = segment.codePointAt(offset);
            if (!Character.isJavaIdentifierStart(first)) return false;
            offset += Character.charCount(first);
            while (offset < segment.length()) {
                int codePoint = segment.codePointAt(offset);
                if (!Character.isJavaIdentifierPart(codePoint)) return false;
                offset += Character.charCount(codePoint);
            }
        }
        return true;
    }

    private static PackagePrefix readUtf8Prefix(Path file, int maxChars) throws java.io.IOException {
        StringBuilder prefix = new StringBuilder(Math.min(maxChars, 4096));
        boolean truncated;
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            char[] chunk = new char[Math.min(1024, Math.max(1, maxChars + 1))];
            while (prefix.length() <= maxChars) {
                int remaining = maxChars + 1 - prefix.length();
                int read = reader.read(chunk, 0, Math.min(chunk.length, remaining));
                if (read < 0) break;
                prefix.append(chunk, 0, read);
            }
            truncated = prefix.length() > maxChars;
        }
        if (truncated) prefix.setLength(maxChars);
        if (prefix.length() > 0 && Character.isHighSurrogate(prefix.charAt(prefix.length() - 1))) {
            prefix.setLength(prefix.length() - 1);
            truncated = true;
        }
        return new PackagePrefix(prefix.toString(), truncated);
    }

    private static String safePackageFileName(String value) {
        if (value == null) return "source.java";
        return value.replace('\r', '_').replace('\n', '_').replace('\t', '_');
    }

    private static final int KEEP_LARGE_FILE_MIN_BYTES = 10_000;
    private String writeFile(String path, String content) {
        return writeFile(path, content, false, false);
    }

    private String writeFile(String path, String content, boolean append) {
        return writeFile(path, content, append, false);
    }

    private String writeFile(String path, String content, boolean append, boolean force) {
        FileChangeLedger.Snapshot undoSnapshot = null;
        boolean undoRecorded = false;
        try {
            // 如果 path 只是文件名（无目录分隔符），默认写到 workspace 根；
            // 子 Agent 通过 WorkspaceContext.taskOverride 隔离。
            Path target = resolveWorkspacePath(path);
            Files.createDirectories(target.getParent());
            // 保留受保护的媒体 URL；不再把旧路径改写成匿名静态资源。
            String finalContent = content;
            byte[] incomingBytes = finalContent.getBytes(StandardCharsets.UTF_8);
            undoSnapshot = fileChangeLedger == null ? null : fileChangeLedger.capture(target);
            if (undoSnapshot != null && !undoSnapshot.accepted())
                return errorJson(ToolErrorCode.CONFLICT, undoSnapshot.error());
            long currentBytes = Files.exists(target) ? Files.size(target) : 0L;
            long resultingBytes = append ? currentBytes + incomingBytes.length : incomingBytes.length;
            if (resultingBytes > 8L * 1024 * 1024)
                return errorJson(ToolErrorCode.CONFLICT, "文件结果超过安全回滚快照上限 8 MiB");
            if (fileChangeLedger != null && undoSnapshot != null) {
                String conflict = fileChangeLedger.verifyUnchanged(undoSnapshot, null);
                if (conflict != null) return errorJson(ToolErrorCode.CONFLICT, conflict);
            }

            if (append) {
                byte[] before = Files.exists(target) ? readBoundedFile(target, MAX_EDIT_FILE_BYTES, "write_file append") : new byte[0];
                AtomicFiles.write(target, output -> {
                    output.write(before);
                    output.write(incomingBytes);
                });
            } else if (Files.exists(target)) {
                // 先过一致性闸门：覆盖一个「没读过」或「读过之后又被改过」的文件，
                // 会把别人的改动静默回滚掉。append 不需要（它不丢内容）。
                String refusal = checkOverwriteAllowed(target, path, force);
                if (Objects.nonNull(refusal)) {
                    return refusal;
                }
                long existing = Files.size(target);
                long incoming = finalContent.getBytes(StandardCharsets.UTF_8).length;
                if (existing >= KEEP_LARGE_FILE_MIN_BYTES && incoming * 2 < existing) {
                    return errorJson(ToolErrorCode.CONFLICT,
                            "拒绝用短文本覆盖已有大文件 " + target.getFileName()
                                    + "（现有 " + existing + " 字节，本次 " + incoming
                                    + "）。请改写其他文件名，或用 mode=append。");
                }
                AtomicFiles.write(target, output -> output.write(incomingBytes));
            } else {
                AtomicFiles.write(target, output -> output.write(incomingBytes));
            }
            if (fileChangeLedger != null && undoSnapshot != null) {
                byte[] incoming = finalContent.getBytes(StandardCharsets.UTF_8);
                byte[] expectedAfter = incoming;
                if (append) {
                    byte[] before = undoSnapshot.before();
                    expectedAfter = java.util.Arrays.copyOf(before, before.length + incoming.length);
                    System.arraycopy(incoming, 0, expectedAfter, before.length, incoming.length);
                }
                fileChangeLedger.record(undoSnapshot, expectedAfter);
                undoRecorded = true;
            }
            invalidateReadCache(path);
            rememberWrite(target);
            long totalBytes = Files.size(target);
            log.info("文件已{}: {} (本次 {} 字符, 当前共 {} 字节)",
                    append ? "追加" : "写入", target.toAbsolutePath(), finalContent.length(), totalBytes);
            String mediaUrl = workspaceMediaUrl(target);
            return "{\"success\":true,\"mode\":\"" + (append ? "append" : "overwrite")
                    + "\",\"path\":\"" + target.toString().replace("\\", "/")
                    + "\",\"bytes_written\":" + finalContent.getBytes(StandardCharsets.UTF_8).length
                    + ",\"total_bytes\":" + totalBytes
                    + (Objects.isNull(mediaUrl) ? "" : ",\"url\":\"" + mediaUrl + "\"")
                    + "}";
        } catch (Exception e) {
            return "{\"error\":\"写入文件失败: " + e.getMessage() + "\"}";
        } finally {
            if (!undoRecorded && fileChangeLedger != null) fileChangeLedger.cancel(undoSnapshot);
        }
    }

    /** 能在对话里内联回显的图片扩展名；与 {@code /api/workspace-media} 的放行集合一致。 */
    private static final Set<String> INLINE_IMAGE_EXTS = Set.of("svg", "png", "jpg", "jpeg", "gif", "webp");

    /**
     * 直接落在<b>工作区根目录</b>的图片 → 可回显 URL；其余情况返回 null。
     *
     * <h2>为什么工具结果里要塞这个字段</h2>
     *
     * <p>工作区没有静态资源映射，图片只有 {@code /api/workspace-media/{filename}} 这一个受控读端点。
     * 不把 URL 告诉模型，它就会自己拼一个相对路径写进 markdown（实证：
     * {@code write_file -> cyberpunk_city_night.svg}，最终回复里的图片地址既没有路由、前端也不认），
     * 结果就是"文件生成了但对话里什么都没有"。
     *
     * <p>只给根目录下的文件：端点是扁平的，子目录里的文件给了 URL 反而让模型拼错。
     * 文件名做百分号编码 —— 中文文件名（{@code 秋日不打烊-封面.svg}）直接塞进 URL 会被浏览器截断。
     *
     * <p><b>工作区被覆盖时追加 {@code ?sid=}</b>：会话绑定了自己的目录后文件不在
     * {@code {dataDir}/workspace} 下，端点按默认根去找必然 404。带上会话标识，端点才能
     * 按该会话的绑定目录解析。未覆盖工作区时不加参数，URL 形态与既有客户端保持一致。
     */
    static String workspaceMediaUrl(Path target) {
        try {
            Path root = effectiveWorkspaceRoot().toAbsolutePath().normalize();
            Path abs = target.toAbsolutePath().normalize();
            if (!root.equals(abs.getParent())) {
                return null;
            }
            String name = abs.getFileName().toString();
            int dot = name.lastIndexOf('.');
            if (dot <= 0 || !INLINE_IMAGE_EXTS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT))) {
                return null;
            }
            String url = "/api/workspace-media/" + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8)
                    .replace("+", "%20");
            String sessionId = WorkspaceContext.getSessionOverride();
            if (WorkspaceContext.getRootOverride() != null && sessionId != null && !sessionId.isBlank()) {
                url += "?sid=" + java.net.URLEncoder.encode(sessionId, StandardCharsets.UTF_8)
                        .replace("+", "%20");
            }
            return url;
        } catch (Exception e) {
            return null;
        }
    }

    private static final int LIST_FILES_MAX_ENTRIES = 200;
    private static final int LIST_FILES_MAX_METADATA_ENTRIES = 12;
    private static final int LIST_FILES_TEXT_CHAR_BUDGET = 1_700;

    private ToolResult listFiles(String path, boolean recursive, boolean includeMetadata, int limit) {
        try {
            if (limit < 1 || limit > LIST_FILES_MAX_ENTRIES) {
                return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                        "limit 必须在 1 到 " + LIST_FILES_MAX_ENTRIES + " 之间", false);
            }
            Path target = resolveReadPath(path);
            if (!Files.exists(target)) {
                return ToolResult.failure(ToolErrorCode.NOT_FOUND, "目录不存在: " + path, false);
            }
            if (!Files.isDirectory(target)) {
                return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                        "目标不是目录: " + path + "。如需读取文件内容，请使用 read_file。", false);
            }
            if (!Files.isReadable(target)) {
                return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, "目录不可读取: " + path, false);
            }

            List<Path> entries;
            boolean partial;
            try (var paths = recursive ? Files.walk(target) : Files.list(target)) {
                List<Path> bounded = paths.filter(p -> !p.equals(target))
                        .limit((long) limit + 1)
                        .toList();
                partial = bounded.size() > limit;
                entries = bounded.stream().limit(limit).sorted(Comparator.comparing(
                        p -> target.relativize(p).toString(), String.CASE_INSENSITIVE_ORDER)).toList();
            }

            if (includeMetadata) {
                int metadataCount = Math.min(entries.size(), LIST_FILES_MAX_METADATA_ENTRIES);
                partial |= metadataCount < entries.size();
                ObjectNode result = RESULT_JSON.createObjectNode();
                result.put("success", true);
                result.put("path", target.toAbsolutePath().normalize().toString());
                result.put("recursive", recursive);
                result.put("partial", partial);
                result.put("entriesReturned", metadataCount);
                ArrayNode items = result.putArray("entries");
                for (Path entry : entries.subList(0, metadataCount)) {
                    ObjectNode item = items.addObject();
                    item.put("path", target.relativize(entry).toString().replace('\\', '/'));
                    var attrs = Files.readAttributes(entry,
                            java.nio.file.attribute.BasicFileAttributes.class,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    String type = attrs.isSymbolicLink() ? "symlink"
                            : attrs.isDirectory() ? "directory"
                            : attrs.isRegularFile() ? "file" : "other";
                    item.put("type", type);
                    if (!attrs.isSymbolicLink()) {
                        item.put("sizeBytes", attrs.size());
                        item.put("modifiedAt", attrs.lastModifiedTime().toInstant().toString());
                    }
                }
                if (partial) result.put("continuationHint",
                        "目录结果超过 limit；请缩小 path 或增加 limit 后继续核验");
                return ToolResult.success(RESULT_JSON.writeValueAsString(result));
            }

            if (entries.isEmpty()) return ToolResult.success("（空目录）");
            StringBuilder output = new StringBuilder();
            int emitted = 0;
            for (Path entry : entries) {
                var attrs = Files.readAttributes(entry,
                        java.nio.file.attribute.BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                String line = target.relativize(entry).toString()
                        + (attrs.isDirectory() ? "/" : "") + "\n";
                int lineChars = line.codePointCount(0, line.length());
                if (emitted + lineChars > LIST_FILES_TEXT_CHAR_BUDGET) {
                    partial = true;
                    break;
                }
                output.append(line);
                emitted += lineChars;
            }
            if (partial) output.append("[list_files partial=true，已达到 limit=").append(limit)
                    .append("；请缩小目录范围或提高 limit 后继续]");
            return ToolResult.success(output.toString());
        } catch (SecurityException denied) {
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    Objects.requireNonNullElse(denied.getMessage(), "目录访问被拒绝"), false);
        } catch (java.nio.file.InvalidPathException invalid) {
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                    "目录路径无效: " + Objects.requireNonNullElse(invalid.getMessage(), ""), false);
        } catch (java.nio.file.NoSuchFileException missing) {
            return ToolResult.failure(ToolErrorCode.NOT_FOUND,
                    "目录不存在: " + Objects.requireNonNullElse(missing.getFile(), path), false);
        } catch (java.nio.file.AccessDeniedException denied) {
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    "无权读取目录: " + Objects.requireNonNullElse(denied.getFile(), path), false);
        } catch (java.nio.file.NotDirectoryException notDirectory) {
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                    "目标不是目录: " + Objects.requireNonNullElse(notDirectory.getFile(), path)
                            + "。如需读取文件内容，请使用 read_file。", false);
        } catch (Exception e) {
            return ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                    "列出目录失败: " + Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()), false);
        }
    }

    /**
     * 提示词 / done_when 里的 {@code workspace/} 是数据目录别名，
     * 不是进程 CWD 下的相对路径。
     */
    public static String stripWorkspaceAlias(String path) {
        if (path == null) {
            return "";
        }
        String n = path.replace('\\', '/').trim();
        while (n.startsWith("./")) {
            n = n.substring(2);
        }
        if (n.equalsIgnoreCase("workspace")) {
            return "";
        }
        if (n.regionMatches(true, 0, "workspace/", 0, 10)) {
            return n.substring(10);
        }
        return n;
    }

    /**
     * 解析路径（写入）：默认强制落在真实 workspace 根下。
     * {@code workspace/foo.md} → {@code {dataDir}/workspace/foo.md}。
     */
    private Path resolveWorkspacePath(String path) {
        Path resolved = resolveWritePath(
                effectiveWorkspaceRoot(), writeTaskDir(), path, allowAbsoluteWrite);
        // 词法前缀检查挡不住 junction/符号链接（workspace 里放一个指向 C:\Users 的
        // junction，前缀仍然"合法"而真实落点在根之外）。这里补一层真实路径判定。
        return requireAllowed(resolved, "write");
    }

    /** Office/文档工具统一落盘路径（对齐 AgentDataPaths workspace，禁止 user.dir/workspace）。 */
    public static Path resolveOutputPath(String path) {
        Path resolved = resolveWritePath(
                effectiveWorkspaceRoot(), writeTaskDir(), path, false);
        return requireAllowed(resolved, "write");
    }

    /** 主会话写根目录；仅子 Agent 的 taskOverride 才分子目录。 */
    public static String writeTaskDir() {
        String override = WorkspaceContext.getTaskOverride();
        return override == null ? "" : override;
    }

    static Path resolveWritePath(Path workspaceRoot, String task, String path,
                                 boolean allowAbsolute) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        if (StringUtils.isBlank(path)) {
            return StringUtils.isBlank(task) ? root : root.resolve(task).normalize();
        }
        String normalized = path.replace('\\', '/').trim();
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        boolean aliased = normalized.equalsIgnoreCase("workspace")
                || normalized.regionMatches(true, 0, "workspace/", 0, 10);
        Path resolved;
        if (aliased) {
            String rest = stripWorkspaceAlias(normalized);
            resolved = rest.isEmpty() ? root : root.resolve(rest).normalize();
        } else {
            Path p = Path.of(normalized);
            if (p.isAbsolute()) {
                resolved = p.toAbsolutePath().normalize();
            } else if (Objects.isNull(p.getParent())) {
                resolved = StringUtils.isBlank(task)
                        ? root.resolve(p).normalize()
                        : root.resolve(task).resolve(p).normalize();
            } else {
                resolved = root.resolve(p).normalize();
            }
        }
        if (!resolved.startsWith(root) && !allowAbsolute) {
            Path rebased = rebaseIntoWorkspace(root, resolved);
            if (Objects.isNull(rebased)) {
                throw new SecurityException("写入路径必须位于 workspace/ 内: " + resolved);
            }
            return rebased;
        }
        return resolved;
    }

    /**
     * read_file / search_code 按项目根解析，write_file 却锁在数据目录 workspace，
     * 模型顺着读链路会拼出 {projectDir}/workspace/xxx 再来写，直接拒会让
     * 多文件任务连续失败。这里把最后一个 workspace 段之后的部分重挂到真实根下。
     * 结果仍强制落在 root 内，不放宽写入边界。
     */
    private static Path rebaseIntoWorkspace(Path root, Path resolved) {
        int idx = -1;
        for (int i = resolved.getNameCount() - 1; i >= 0; i--) {
            if ("workspace".equalsIgnoreCase(resolved.getName(i).toString())) {
                idx = i;
                break;
            }
        }
        if (idx < 0 || idx == resolved.getNameCount() - 1) {
            return null;
        }
        Path tail = resolved.subpath(idx + 1, resolved.getNameCount());
        Path rebased = root.resolve(tail).normalize();
        return rebased.startsWith(root) ? rebased : null;
    }

    /**
     * 读取场景（read_file / list_files）的路径解析。
     *
     * 与 {@link #resolveWorkspacePath} 的区别：写文件要锁进 workspace，但读文件
     * 经常是顺着 search_code / edit_file 给出的「项目根相对路径」来的。若仍按
     * workspace 解析，search→read→edit 这条编程主链路会断（文件被解析到
     * workspace/任务名/... 而真实文件在项目根下，报「文件不存在」）。
     *
     * 解析顺序：
     *   1. 绝对路径 → 直接用；
     *   2. 相对路径先按项目根解析，真实存在就用它（与 search_code/edit_file 对齐）；
     *   3. 都不存在 → 退回 {@link #resolveWorkspacePath}，保留读取自身产出物的原有语义。
     */
    private Path resolveReadPath(String path) {
        if (StringUtils.isBlank(path)) {
            return resolveWorkspacePath(path);
        }
        String normalized = path.replace('\\', '/').trim();
        if (normalized.equalsIgnoreCase("workspace")
                || normalized.regionMatches(true, 0, "workspace/", 0, 10))
            return resolveWorkspacePath(path);
        Path p = Path.of(normalized);
        if (p.isAbsolute()) {
            // 读侧同样受限：read_file 是 PLAN_SAFE 工具，无需批准，
            // 直通绝对路径等于把"读主机任意文件"变成默认能力。
            return requireAllowed(p, "read");
        }

        // 相对项目根解析；命中真实文件/目录就用它，对齐 search_code/edit_file。
        Path fromRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath()
                .resolve(normalized).normalize();
        if (Files.exists(fromRoot)) {
            return requireAllowed(fromRoot, "read");
        }

        // 否则退回 workspace 语义（读取自身产出物）。
        return resolveWorkspacePath(path);
    }

    // ==================== HTTP 工具实现 ====================

    private String httpSend(String method, String url, String body, String contentType) {
        boolean dispatchAttempted = false;
        try {
            String blocked = networkGuard.validateUrl(url);
            if (Objects.nonNull(blocked)) {
                return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                        "POST".equals(method) ? "HTTP POST destination rejected by network policy" : blocked,
                        false).legacyText();
            }
            // 走 GuardedHttpClient：重定向每一跳都重新校验，响应体有硬上限，
            // 跨域自动剥离授权头。原先用静态 HTTP 客户端 + Redirect.NORMAL，
            // 一次 302 就能绕过这里的首跳校验打到内网。
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            headers.put("User-Agent", "MiniAgent/1.0");
            if ("POST".equals(method)) {
                headers.put("Content-Type", StringUtils.isBlank(contentType)
                        ? "application/json; charset=utf-8" : contentType);
            }
            dispatchAttempted = true;
            GuardedHttpClient.Response resp = "POST".equals(method)
                    ? guardedHttpClient.sendWithoutRedirects(method, url, body, headers, Duration.ofSeconds(20), 2 * 1024 * 1024)
                    : guardedHttpClient.send(method, url, body, headers, Duration.ofSeconds(20), 2 * 1024 * 1024);
            return HttpResponseReceipt.from(method, url, resp);
        } catch (Exception e) {
            if ("POST".equals(method) && dispatchAttempted) {
                ObjectNode diagnostic = RESULT_JSON.createObjectNode();
                diagnostic.put("kind", HttpResponseReceipt.POST_KIND);
                diagnostic.put("dispatchAttempted", true);
                return ToolResult.unknown("HTTP POST response unavailable after dispatch attempt; side effect outcome is unknown. "
                        + "Verify the remote result before retrying.", diagnostic.toString()).legacyText();
            }
            return ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                    "POST".equals(method) ? "HTTP POST request could not be prepared"
                            : "HTTP " + method + " 失败: " + e.getMessage(), false).legacyText();
        }
    }

    // ==================== 命令执行实现 ====================

    private static String redactSensitive(String s) {
        return SecurityUtils.redactSensitive(s);
    }

    private static final java.util.regex.Pattern DANGEROUS_PATTERN = java.util.regex.Pattern.compile(            "(rm\\s+-rf\\s+/|rm\\s+-rf\\s+\\*|/etc/(shadow|passwd)|"
                    + "cat.*/etc/|type.*\\\\Windows\\\\|"
                    + "curl.*\\$\\(|wget.*\\$\\(|"
                    + "python.*-c.*os\\.|python.*-c.*subprocess|"
                    + "powershell.*-enc|cmd.*\\/c.*echo|"
                    + ";\\s*rm|\\|\\s*rm|&&\\s*rm|"
                    + ";\\s*cat|\\|\\s*cat|&&\\s*cat)",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );

    /**
     * 常驻/前台服务器命令模式：这类命令永不退出，前台执行会一直阻塞读流，把工具线程挂死。
     * 智能体在前台跑服务器也没意义（它无法与服务器交互、也看不到浏览器）。直接拒绝并给出正确做法。
     */
    private static final java.util.regex.Pattern LONG_RUNNING_SERVER_PATTERN = java.util.regex.Pattern.compile(
            "(?i)("
            + "python\\s+-m\\s+http\\.server|python\\s+-m\\s+SimpleHTTPServer"
            + "|http-server\\b|\\bnpx\\s+serve\\b|\\bserve\\b\\s+-"
            + "|npm\\s+(run\\s+)?(start|dev|serve)|yarn\\s+(start|dev|serve)|pnpm\\s+(start|dev|serve)"
            + "|vite\\b|next\\s+dev|nuxt\\s+dev|ng\\s+serve|webpack\\s+serve|webpack-dev-server"
            + "|flask\\s+run|uvicorn\\b|gunicorn\\b|php\\s+-S\\b"
            + "|spring-boot:run|\\bnodemon\\b|\\bwatch\\b"
            + ")"
    );

    private static final Set<String> DANGEROUS_COMMANDS = Set.of(
            "rm -rf /", "rm -rf /*", "rm -rf ~", "rm -rf .",
            "rmdir /s /q", "del /f /s /q",
            "mkfs", "mkfs.ext4", "mkfs.ntfs",
            "dd if=", "dd of=/dev",
            "> /dev/sda", "> /dev/nvme",
            "chmod 777", "chmod -R 777", "chown root",
            "sudo su", "sudo -i",
            "shutdown", "reboot", "halt", "poweroff",
            "systemctl stop", "systemctl disable",
            "format c:", "format d:",
            "del /f /s /q C:\\", "rd /s /q C:\\",
            "nc -e", "ncat", "socat",
            "/etc/shadow", "/etc/passwd",
            "SAM", "SYSTEM", "SECURITY",
            "base64 -d", "certutil -decode",
            "powershell -enc", "cmd /c echo"
    );

    /** 单个工具结果内联给模型的字符上限；只回显末尾，不创建附带文件。 */
    private static final int MAX_INLINE_OUTPUT_CHARS = 6000;

    /** 超时场景回显的部分输出上限：够看清停在哪一步，又不至于把上下文吃满。 */
    private static final int MAX_TIMEOUT_PARTIAL_CHARS = 2000;

    /** 单次命令捕获的子进程输出上限（1 MiB）：够诊断，且不会把堆读爆。 */
    private static final int MAX_EXEC_CAPTURE_BYTES = 1024 * 1024;

    /** 输出硬上限（16 MiB）：超过即判定失控并强杀进程树（`yes` 之类）。 */
    private static final int MAX_EXEC_HARD_CAPTURE_BYTES = 16 * 1024 * 1024;

    private String execCommand(ExecCommandParams params) {
        // 是否允许执行由 AgentLoop 会话授权闸门决定；此处只做命令安全检查。
        String command = Objects.isNull(params) ? null : params.getCommand();
        if (StringUtils.isBlank(command)) {
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, "command 不能为空", false).legacyText();
        }
        int timeoutSeconds = params.requestedTimeoutSeconds();
        log.info("执行命令（timeout={}s, 描述={}）: {}", timeoutSeconds,
                Objects.isNull(params.getDescription()) ? "-" : params.getDescription(),
                redactSensitive(command));

        // 第1层：危险命令黑名单检查
        String lc = command.toLowerCase().trim();
        for (String bad : DANGEROUS_COMMANDS) {
            if (lc.contains(bad.toLowerCase())) {
                log.warn("安全拦截 - 黑名单命中: {}", redactSensitive(command));
                return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, "命令被安全策略拒绝：该命令包含危险操作。", false).legacyText();
            }
        }

        // 第2层：正则模式匹配（防止编码绕过）
        if (DANGEROUS_PATTERN.matcher(command).find()) {
            log.warn("安全拦截 - 危险模式命中: {}", redactSensitive(command));
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, "命令被安全策略拒绝：检测到危险操作模式。", false).legacyText();
        }

        // 第3层：命令注入防护（检测链式命令）
        if (containsCommandInjection(command)) {
            log.warn("安全拦截 - 命令注入检测: {}", redactSensitive(command));
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED, "命令被安全策略拒绝：检测到可能的命令注入。", false).legacyText();
        }

        // 第3.5层：常驻/前台服务器命令拦截。这类命令永不退出，前台跑会把工具线程挂死，
        // 且智能体也无法与服务器交互。直接拒绝并引导正确做法。
        if (LONG_RUNNING_SERVER_PATTERN.matcher(command).find()) {
            log.warn("安全拦截 - 常驻服务器命令: {}", redactSensitive(command));
            return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT,
                    "该命令会启动常驻服务器，不能在前台执行；请使用支持后台进程生命周期管理的执行方式。", false).legacyText();
        }

        Process process = null;
        Thread drainer = null;
        Set<ProcessHandle> descendants = new LinkedHashSet<>();
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("命令启动前已取消");
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
            final java.nio.charset.Charset cs;
            try {
                cs = ProcessOutputEncoding.resolve(params.getOutputEncoding(), command, isWindows);
            } catch (IllegalArgumentException unsupportedEncoding) {
                return ToolResult.failure(ToolErrorCode.INVALID_ARGUMENT, unsupportedEncoding.getMessage(), false).legacyText();
            }
            ProcessBuilder pb = isWindows
                    ? new ProcessBuilder("cmd.exe", "/c", command)
                    : new ProcessBuilder("bash", "-c", command);

            // 第4层：工作目录限制在工作区（避免扫用户主目录）。
            // 目录选择单独抽成 execWorkingDirectory()，因为它必须跟着"生效工作区"走，
            // 而这一点只有单元测试守得住（真实跑一次 agent 才能观察到）。
            File workDirFile = execWorkingDirectory();
            pb.directory(workDirFile);
            log.info("命令执行目录: {}", workDirFile.getAbsolutePath());

            // 环境变量沙箱：只继承启动进程必需的白名单变量。
            // 默认继承整份环境时，子进程能看到 LLM_API_KEY / 数据库口令 / 云凭证，
            // 一条 `echo %LLM_API_KEY%` 就能带走（而读环境还被判成"只读、幂等、可并行"）。
            int dropped = ProcessEnv.sanitize(pb);
            pb.environment().put("PYTHONUTF8", "1");
            pb.environment().put("PYTHONIOENCODING", "UTF-8");
            log.info("命令子进程环境已收敛: 丢弃 {} 个继承变量（需要放行用 agent.tools.env-passthrough）", dropped);
            pb.redirectErrorStream(true);
            final Process proc = pb.start();
            process = proc;

            // 关键修复：异步读流 + 主线程限时等待。
            // 旧实现先 readAllBytes() 再 waitFor()，而 readAllBytes() 会阻塞到进程关闭 stdout
            // （即进程退出）为止——对常驻/输出不止的进程永远读不到 EOF，超时形同虚设。
            // 现在用独立线程 drain 输出，主线程 waitFor(timeout)，超时即 destroyForcibly，超时真正生效。
            //
            // 这个预算必须【小于】外层闸门（ExecCommandParams.outerGateSeconds）：外层先触发会被
            // 判成「终态未知」并中止整轮，而这里能给出可控终态（强杀进程 + 部分输出）。
            // 改造前内外都是 30s，外层几乎总是先到，于是这套精细处理基本是死代码。
            // 有界捕获：旧实现把子进程输出**无上限**读进堆（截断发生在读完之后），
            // 于是 `yes` 或一个刷屏构建就能 OutOfMemoryError —— 拖垮的是整个应用进程，
            // 而不是只让这次调用失败。这里按上限截断：超过 MAX_CAPTURE 后继续读（必须继续读，
            // 否则子进程会因管道写满而阻塞），但不再累积；超过 MAX_HARD_CAPTURE 直接判为
            // 失控输出并强杀。
            final BoundedOutputCapture capture = new BoundedOutputCapture(
                    MAX_EXEC_CAPTURE_BYTES, MAX_EXEC_HARD_CAPTURE_BYTES, () -> killProcessTree(proc));
            final java.util.concurrent.atomic.AtomicReference<Exception> drainFailure = new java.util.concurrent.atomic.AtomicReference<>();
            drainer = new Thread(() -> {
                try (var in = proc.getInputStream()) {
                    byte[] chunk = new byte[8192];
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        capture.write(chunk, n);
                    }
                } catch (Exception failedRead) {
                    drainFailure.compareAndSet(null, failedRead);
                }
            }, "exec-cmd-drainer");
            drainer.setDaemon(true);
            drainer.start();

            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(timeoutSeconds);
            boolean finished = false;
            do {
                proc.descendants().forEach(descendants::add);
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                finished = proc.waitFor(Math.min(remaining, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100)),
                        java.util.concurrent.TimeUnit.NANOSECONDS);
            } while (!finished);
            if (!finished) {
                killProcessTree(proc);
                proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                drainer.join(1000);
                String partial = capture.asString(cs);
                String shown = truncateTail(partial, MAX_TIMEOUT_PARTIAL_CHARS);
                ObjectNode timeout = RESULT_JSON.createObjectNode();
                timeout.put("success", false);
                timeout.put("status", "timeout");
                timeout.put("errorCode", ToolErrorCode.TIMEOUT.name());
                timeout.put("retriable", false);
                timeout.put("error", "命令执行超时（" + timeoutSeconds + "s），已请求终止进程树。命令可能已产生文件或外部状态变更，请检查现状后再决定是否重试。"
                        + "构建或测试可按需调整 timeout（上限 " + ExecCommandParams.MAX_TIMEOUT_SECONDS + " 秒）。");
                timeout.put("exit_code", -1);
                timeout.put("partial_output", shown);
                timeout.put("output_truncated", partial.length() > MAX_TIMEOUT_PARTIAL_CHARS || capture.truncated());
                return timeout.toString();
            }
            drainer.join(2000);
            // The output drainer terminates the process immediately on overflow, independently of waitFor.
            if (capture.overflowed()) {
                killProcessTree(proc);
                return ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                        "命令输出超过硬上限 " + MAX_EXEC_HARD_CAPTURE_BYTES
                                + " 字节，已请求终止进程树；命令可能已产生副作用，请检查现状并缩小输出范围。", false).legacyText();
            }
            if (drainer.isAlive()) {
                return ToolResult.failure(ToolErrorCode.OUTCOME_UNKNOWN,
                        "命令已退出，但输出管道仍被子进程占用，无法确认完整执行结果；已请求清理进程树，请检查现状后再决定是否重试。", false).legacyText();
            }
            if (drainFailure.get() != null) {
                return ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                        "命令输出读取失败: " + drainFailure.get().getMessage()
                                + "；命令可能已产生副作用，请检查现状后再决定是否重试。", false).legacyText();
            }
            int exitCode;
            try {
                exitCode = proc.exitValue();
            } catch (IllegalThreadStateException stillRunning) {
                killProcessTree(proc);
                proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                exitCode = -1;
            }
            String out = capture.asString(cs);
            String formatted = formatExecResult(command, exitCode, out);
            if (capture.truncated()) {
                formatted += "\n[输出捕获上限] 子进程输出超过 " + MAX_EXEC_CAPTURE_BYTES
                        + " 字节，只保留了前 " + MAX_EXEC_CAPTURE_BYTES + " 字节（共 "
                        + capture.totalBytes() + " 字节）。请缩小命令的输出范围（如 grep/head）。";
            }
            if (CommandSemantics.isFailure(command, exitCode)) {
                ObjectNode failed = RESULT_JSON.createObjectNode();
                failed.put("success", false);
                failed.put("status", "failed");
                failed.put("errorCode", ToolErrorCode.EXECUTION_FAILED.name());
                failed.put("retriable", false);
                failed.put("exit_code", exitCode);
                failed.put("error", "命令退出码为 " + exitCode + "；请检查输出和已产生的状态变更后决定下一步。");
                failed.put("output", formatted);
                return failed.toString();
            }
            return formatted;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return ToolResult.failure(ToolErrorCode.CANCELLED,
                    process == null ? "命令启动前已取消，未启动子进程。"
                            : "命令执行已取消，已请求终止进程树；命令可能已产生文件或外部状态变更，请检查现状后再决定是否重试。",
                    false).legacyText();
        } catch (Exception e) {
            return ToolResult.failure(ToolErrorCode.EXECUTION_FAILED,
                    "命令执行失败: " + e.getMessage() + (process == null ? "；未启动子进程。"
                            : "；已请求终止进程树，命令可能已产生副作用，请检查现状后再决定是否重试。"), false).legacyText();
        } finally {
            // A cancelled future must not leave its shell, descendants or output reader running.
            // Clear interruption only while awaiting bounded cleanup, then restore the caller's signal.
            boolean interrupted = Thread.interrupted();
            if (process != null) {
                try { process.descendants().forEach(descendants::add); } catch (Exception ignored) { }
                List<ProcessHandle> handles = new ArrayList<>(descendants);
                Collections.reverse(handles);
                for (ProcessHandle handle : handles) {
                    try { if (handle.isAlive()) handle.destroyForcibly(); } catch (Exception ignored) { }
                }
                killProcessTree(process);
                try { process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException again) { interrupted = true; }
                try { process.getOutputStream().close(); } catch (Exception ignored) { }
                try { process.getInputStream().close(); } catch (Exception ignored) { }
                try { process.getErrorStream().close(); } catch (Exception ignored) { }
            }
            if (drainer != null && drainer.isAlive()) {
                drainer.interrupt();
                try { drainer.join(1000); } catch (InterruptedException again) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * 强杀整棵进程树。
     *
     * <p>{@code Process.destroyForcibly()} 只杀直接子进程：Windows 上那是 {@code cmd.exe}，
     * 孙进程（{@code mvnw.cmd → java.exe}、{@code npm.cmd → node.exe}）会继续跑、继续写盘、
     * 继续占端口 —— 而模型已经被告知"命令已超时终止"，于是重试时产生重复副作用。
     * 这里先按进程树自底向上杀，再兜底杀直接子进程。</p>
     */
    static void killProcessTree(Process proc) {
        if (Objects.isNull(proc)) {
            return;
        }
        try {
            proc.descendants().forEach(handle -> {
                try {
                    handle.destroyForcibly();
                } catch (Exception ignored) {
                    // 单个句柄杀不掉不影响其余
                }
            });
        } catch (Exception ignored) {
            // descendants() 在进程已退出时可能抛错
        }
        try {
            proc.destroyForcibly();
        } catch (Exception ignored) {
            // 已退出
        }
    }

    /**
     * 组装给模型看的命令结果。
     *
     * <p>三条约定（改造前只有第一条）：</p>
     * <ol>
     *   <li>{@code exit_code=N} 必须在首行 —— 规划器的 {@code command_success} 判据靠这个前缀取退出码。</li>
     *   <li>非错误退出码（grep/findstr 的 1、find/diff 的 1）补一行 {@code [exit-note]}：
     *       既让 {@code ToolResult.fromLegacy} 不把它读成失败，也直接告诉模型别重试同一条命令。</li>
     *   <li>超长输出只回显有界<b>末尾</b>并标明截断；归档必须由独立受控产物通道完成，不能作为命令的未声明工作区写入。</li>
     * </ol>
     */
    private String formatExecResult(String command, int exitCode, String output) {
        StringBuilder sb = new StringBuilder();
        sb.append("exit_code=").append(exitCode).append('\n');
        if (exitCode != 0) {
            SelfCheckScriptDiagnostic.classify(command, exitCode, output, effectiveWorkspaceRoot())
                    .ifPresent(diagnostic -> sb.append(diagnostic.asToolNote()).append('\n'));
        }
        if (exitCode != 0 && !CommandSemantics.isFailure(command, exitCode)) {
            sb.append(CommandSemantics.toleratedNote(command, exitCode)).append('\n');
        }
        if (output.length() > MAX_INLINE_OUTPUT_CHARS) {
            sb.append("（输出过长已截断：共 ").append(output.length()).append(" 字符，只显示末尾 ")
                    .append(MAX_INLINE_OUTPUT_CHARS).append(" 字符；未自动创建日志文件）\n");
            sb.append(truncateTail(output, MAX_INLINE_OUTPUT_CHARS));
        } else {
            sb.append(output);
        }
        return sb.toString();
    }

    /** 取末尾 N 个字符；截断说明由调用方在头部给出，这里不加噪声。 */
    private static String truncateTail(String text, int maxChars) {
        if (Objects.isNull(text)) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(text.length() - maxChars);
    }

    /** 把字符串安全编码为 JSON 字符串字面量（含引号），用于拼装错误返回。 */
    private static String jsonString(String s) {
        if (Objects.isNull(s)) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /**
     * 检测命令注入（链式命令、管道、子shell等）
     */
    private boolean containsCommandInjection(String command) {
        String trimmed = command.trim().toLowerCase();

        // 1. 真正危险的操作：删除系统文件、读取敏感文件、下载执行
        String[] dangerous = {
            "rm -rf /", "rm -rf *", "del /s /q ", "del /f /s /q",
            "/etc/shadow", "/etc/passwd", "c:\\windows\\system32",
            "format ", "shutdown", "reboot",
            "eval ", "exec ", "subprocess", "os.system"
        };
        for (String bad : dangerous) {
            if (trimmed.matches(".*" + bad + ".*")) {
                return true;
            }
        }

        // 2. 允许正常命令操作：管道 |、链接 && ||、分号 ; 都是正常语法
        //    只拦截重定向到项目外目录
        if (trimmed.contains(">") && !trimmed.contains("> workspace/")
                && !trimmed.contains("> ./")
                && !hasOnlyNulOutputRedirects(trimmed)) {
            return true;
        }
        return false;
    }

    /**
     * cmd.exe accepts the NUL device without a space after the redirection operator
     * (for example {@code 2>nul}). Allow only commands whose every output redirection
     * targets that exact device; keep file redirections subject to the workspace rule.
     */
    private static boolean hasOnlyNulOutputRedirects(String command) {
        boolean sawRedirect = false;
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                continue;
            }
            if (c != '>') continue;

            sawRedirect = true;
            int targetStart = i + 1;
            if (targetStart < command.length() && command.charAt(targetStart) == '>') targetStart++;
            while (targetStart < command.length() && Character.isWhitespace(command.charAt(targetStart))) {
                targetStart++;
            }
            if (targetStart >= command.length()) return false;

            String target;
            int targetEnd;
            char first = command.charAt(targetStart);
            if (first == '"' || first == '\'') {
                int closingQuote = command.indexOf(first, targetStart + 1);
                if (closingQuote < 0) return false;
                target = command.substring(targetStart + 1, closingQuote);
                targetEnd = closingQuote + 1;
                if (targetEnd < command.length()
                        && !Character.isWhitespace(command.charAt(targetEnd))
                        && "&|;<>".indexOf(command.charAt(targetEnd)) < 0) {
                    return false;
                }
            } else {
                targetEnd = targetStart;
                while (targetEnd < command.length()
                        && !Character.isWhitespace(command.charAt(targetEnd))
                        && "&|;<>".indexOf(command.charAt(targetEnd)) < 0) {
                    targetEnd++;
                }
                target = command.substring(targetStart, targetEnd);
            }
            if (!"nul".equalsIgnoreCase(target)) return false;
            i = targetEnd - 1;
        }
        return sawRedirect;
    }

    // ==================== JSON 解析 ====================

    @SuppressWarnings("unchecked")
    /** 工具参数 JSON 解析失败时的标记键。值为 true 表示传入的 arguments 不是合法 JSON
     *  （最常见原因：模型单轮输出被长度上限截断，tool_call 的 arguments 是半截 JSON）。
     *  各工具 handler 可据此回报"参数被截断"而不是把 null 当正常值写出去。 */
    static final String PARSE_ERROR_KEY = "__parse_error__";

    private Map<String, Object> parseJson(String json) {
        if (StringUtils.isBlank(json)) {
            return new HashMap<>();
        }
        try {
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            @SuppressWarnings("unchecked")
            Map<String, Object> m = om.readValue(json, Map.class);
            return m;
        } catch (Exception e) {
            // 不再静默吞掉：返回带错误标记的可变 Map，调用方可识别"参数 JSON 残缺/被截断"。
            log.warn("工具参数 JSON 解析失败（疑似输出被截断，长度={}）: {}",
                    json.length(), e.getMessage());
            Map<String, Object> err = new HashMap<>();
            err.put(PARSE_ERROR_KEY, Boolean.TRUE);
            return err;
        }
    }

    /** 截断超长字符串，附省略标记。供搜索结果控 token。 */
    private static String truncate(String s, int max) {
        return com.miniagent.common.StringUtils.truncate(s, max);
    }

    static String strArg(Map<String, Object> p, String key) {
        Object v = p.get(key);
        return Objects.isNull(v) ? "" : String.valueOf(v).trim();
    }

    static int intArg(Map<String, Object> p, String key, int defaultValue) {
        Object v = p.get(key);
        if (Objects.isNull(v)) {
            return defaultValue;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 工具失败结果。**带上 errorCode，上游就不必猜**。
     *
     * <p>{@code ToolResult.fromLegacy} 见到 {@code errorCode} 就直接采信，见不到才拿文案刮关键字
     * （timeout / 429 / 503）。像「安全策略拒绝」「文件不存在」这类文案里没有关键词的失败，
     * 刮不出来就一律降级成 {@code EXECUTION_FAILED}，而上游 {@code RecoveryEngine} 据此选恢复档 ——
     * 结果是「该换方案的被当成可重试」「该重试的被当成做不了」。</p>
     *
     * <p>顺带修掉一个隐患：旧写法把 message 直接拼进 JSON，
     * 路径或命令输出里出现引号就会产出坏 JSON
     * （{@code {"error":"路径不存在: C:\a"b.txt"}}）。</p>
     */
    static String errorJson(ToolErrorCode code, String message) {
        String codeName = (code == null ? ToolErrorCode.EXECUTION_FAILED : code).name();
        return "{\"errorCode\":\"" + codeName + "\",\"error\":\"" + jsonEscape(message) + "\"}";
    }

    /** JSON 字符串字面量转义：路径与命令输出里出现引号是常态。 */
    static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }
}
