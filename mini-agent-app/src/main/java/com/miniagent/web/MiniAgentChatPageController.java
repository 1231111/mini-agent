package com.miniagent.web;

import com.miniagent.application.AgentChatApplicationService;
import com.miniagent.agent.core.TokenUsageTracker;
import com.miniagent.common.ApiResponse;
import com.miniagent.common.ErrorCode;
import com.miniagent.common.MessageConstants;
import com.miniagent.common.permission.ExecPolicy;
import com.miniagent.config.cloud.CloudAccountException;
import com.miniagent.config.cloud.CloudAccountService;
import com.miniagent.config.entity.User;
import com.miniagent.config.security.JwtSessionService;
import com.miniagent.config.security.AuthenticatedUser;
import com.miniagent.config.security.SessionAuthorizationService;
import com.miniagent.config.service.AuthService;
import com.miniagent.config.service.DatabaseConversationStore;
import com.miniagent.config.service.FileStorageService;
import com.miniagent.config.service.SystemAdminService;
import com.miniagent.config.service.UserModelConfigService;
import com.miniagent.config.storage.MediaStorage;
import com.miniagent.agent.permission.ConfirmPolicy;
import com.miniagent.agent.permission.PermissionMode;
import com.miniagent.agent.permission.PermissionPolicy;
import com.miniagent.agent.permission.SessionPermissionStore;
import com.miniagent.agent.planner.PlannerStateStore;
import com.miniagent.agent.planner.StateSnapshot;
import com.miniagent.agent.planner.TaskGraph;
import com.miniagent.agent.planner.TodoStateProjector;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.web.dto.ChatRequest;
import com.miniagent.web.dto.FileAttachment;
import com.miniagent.web.dto.FileRef;
import com.miniagent.web.dto.LoginRequest;
import com.miniagent.web.dto.MediaRef;
import com.miniagent.web.dto.RegisterRequest;
import lombok.extern.slf4j.Slf4j;
import com.miniagent.agent.web.MultimodalMedia;
import com.miniagent.web.dto.resp.AuthStatusDTO;
import com.miniagent.web.dto.resp.ConversationAbsentDTO;
import com.miniagent.web.dto.resp.ConversationMessagesDTO;
import com.miniagent.web.dto.resp.ConversationSummaryDTO;
import com.miniagent.web.dto.resp.McpStatusDTO;
import com.miniagent.web.dto.resp.NewConversationDTO;
import com.miniagent.web.dto.resp.TaskStatusDTO;
import com.miniagent.web.dto.resp.TodoConfirmDTO;
import com.miniagent.web.dto.resp.TokenUsageAllDTO;
import com.miniagent.web.dto.resp.TraceExecutionDTO;
import com.miniagent.web.dto.resp.InspectorSnapshotDTO;
import com.miniagent.web.dto.resp.TraceSummaryDTO;
import com.miniagent.web.dto.resp.UploadResultDTO;
import com.miniagent.web.dto.resp.UserDTO;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.data.domain.PageRequest;
import org.springframework.core.io.UrlResource;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;
import com.miniagent.agent.web.UploadedDocumentService;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import com.miniagent.config.repository.ChatMessageRepository;
import com.miniagent.config.repository.ChatTaskRepository;
import com.miniagent.config.entity.ChatTask;
import com.miniagent.config.entity.FileUpload;
import com.miniagent.config.repository.AgentTraceStepRepository;
import com.miniagent.config.entity.AgentTraceStep;
import org.apache.commons.lang3.StringUtils;

@Controller
@Slf4j
public class MiniAgentChatPageController {

    private static final int MAX_PAGE_INDEX = 10_000;
    private static final int MAX_MESSAGE_PAGE_SIZE = 100;
    private static final int MAX_TRACE_PAGE_SIZE = 500;

    private static final String MCP_REFRESH_AUDIT_ACTION = "MCP_REFRESH";
    private static final String MCP_SERVER_AUDIT_TARGET = "MCP_SERVER";
    private static final String ALL_MCP_SERVERS = "*";

    @Autowired
    private  AgentChatApplicationService agentService;
    @Autowired
    private  com.miniagent.application.ConversationService conversationService;
    @Autowired
    private  com.miniagent.application.ChatStreamingService streamingService;
    @Autowired
    private  AuthService authService;

    /**
     * 云端账号服务（{@code agent.auth.cloud.base-url}）。
     * 未配置时 {@code enabled()} 为 false，注册/登录自动退回本地账号流程 ——
     * 开发态和单机测试因此不需要为了登录一次去起第二份实例。
     */
    @Autowired
    private  CloudAccountService cloudAccountService;
    @Autowired
    private  FileStorageService fileStorageService;
    @Autowired
    private  UploadedDocumentService uploadedDocumentService;
    @Autowired
    private  ChatMessageRepository chatMessageRepository;
    @Autowired
    private  ChatTaskRepository chatTaskRepository;
    @Autowired(required = false)
    private com.miniagent.application.ConversationTaskProgressService taskProgressService;
    @Autowired
    private  AgentTraceStepRepository agentTraceStepRepository;
    @Autowired
    private SessionAuthorizationService sessionAuthorization;
    @Autowired
    private  com.miniagent.agent.trace.TraceSseHub traceSseHub;
    @Autowired
    private  com.miniagent.agent.core.SessionEventCenter eventCenter;
    @Autowired
    private  com.miniagent.agent.todo.TaskTodoStore taskTodoStore;
    @Autowired
    private  JwtSessionService jwtSessionService;
    @Autowired
    private  DatabaseConversationStore conversationStore;
    @Autowired
    private  UserModelConfigService userModelConfigService;
    @Autowired
    private SystemAdminService systemAdminService;
    @Autowired
    private MediaStorage mediaStorage;
    @Autowired
    private com.miniagent.application.ConversationWorkspaceService conversationWorkspaceService;

    @Value("${file.upload.max-size:734003200}")
    private long maxUploadSizeBytes;
    @Autowired
    private SessionPermissionStore permissionStore;
    @Autowired
    private com.miniagent.agent.permission.ExecPolicyService execPolicyService;
    @Autowired
    private TaskTodoStore todoStore;
    @Autowired
    private PlannerStateStore plannerStateStore;
    @Autowired
    private TodoStateProjector todoProjector;
    @Autowired(required = false)
    private com.miniagent.agent.mcp.McpToolBridge mcpToolBridge;
    @Autowired(required = false)
    private com.miniagent.agent.mcp.McpProperties mcpProperties;

    /**
     * 页面入口。无 cookie 之后，浏览器导航请求带不了 Authorization 头，服务端在这里拿不到
     * 任何身份信息，所以不再做服务端分流 —— 一律返回 chat 骨架，由 chat.html 启动时读
     * sessionStorage 决定「继续渲染」还是跳 {@code /login}。
     */
    @GetMapping("/")
    public String showChatPage() {
        return "chat";
    }

    /** 登录页。独立成路由，供未登录态跳转。 */
    @GetMapping("/login")
    public String showLoginPage() {
        return "login";
    }

    /**
     * 会员中心。与登录页同理：这里只返回页面骨架，
     * 真正的数据由页面向 {@code /api/membership/**} 取，那些端点要求 Bearer。
     */
    @GetMapping("/membership")
    public String showMembershipPage() {
        return "membership";
    }

    /** Public page shell only; all user data is loaded through SYSTEM_ADMIN-protected APIs. */
    @GetMapping("/admin/quota")
    public String showAdminQuotaPage() {
        return "admin-quota";
    }

    // ========== Login / Register / Auth endpoints ==========

    @PostMapping(value = "/api/tokens", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<UserDTO> login(@RequestBody LoginRequest req) {
        // 配了云端账号服务时，密码比对由云端完成 —— 本地根本拿不到用户的密码，
        // 库里影子用户的 password_hash 是一串只有系统自己知道、且随即丢弃的随机值。
        if (cloudAccountService.enabled()) {
            try {
                User user = cloudAccountService.login(req.getUsername(), req.getPassword());
                return ApiResponse.ok(toUserDto(user, jwtSessionService.issueToken(user.getId())));
            } catch (CloudAccountException e) {
                // 原样透传错误码，不归并成 AUTH_LOGIN_FAILED：
                // AUTH.01.01 才是"密码错"，AUTH.03.01 是"云连不上"。
                // 归并之后断网会显示成"用户名或密码错误"，用户会一直改密码。
                log.warn("云端登录失败: user={} code={} msg={}",
                        req.getUsername(), e.errorCode().getCode(), e.getMessage());
                return ApiResponse.fail(e.errorCode(), e.getMessage());
            }
        }
        return authService.login(req.getUsername(), req.getPassword())
                .map(user -> ApiResponse.ok(
                        toUserDto(user, jwtSessionService.issueToken(user.getId()))))
                .orElse(ApiResponse.fail(ErrorCode.AUTH_LOGIN_FAILED));
    }

    @PostMapping(value = "/api/users", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<UserDTO> register(@RequestBody RegisterRequest req) {
        // 账号落在云端，本地只建影子用户。刻意不在本地也存一份密码：
        // 那样同一台机器上会存在一个"可以绕过云端直接登录"的入口。
        if (cloudAccountService.enabled()) {
            try {
                User user = cloudAccountService.register(
                        req.getUsername(), req.getPassword(), req.getDisplayName());
                return ApiResponse.ok(toUserDto(user, jwtSessionService.issueToken(user.getId())));
            } catch (CloudAccountException e) {
                log.warn("云端注册失败: user={} code={} msg={}",
                        req.getUsername(), e.errorCode().getCode(), e.getMessage());
                return ApiResponse.fail(e.errorCode(), e.getMessage());
            }
        }
        AuthService.RegisterResult result = authService.register(
                req.getUsername(), req.getPassword(), req.getDisplayName());
        if (!result.success()) {
            // 按真实原因返回，不再把所有失败都说成「用户已存在」
            return ApiResponse.fail(result.error(), result.detail());
        }
        var user = result.user();
        return ApiResponse.ok(toUserDto(user, jwtSessionService.issueToken(user.getId())));
    }

    /**
     * 云端账号服务状态。供界面在用户还没输入账号时就说明「必须联网才能登录」，
     * 而不是让人输完密码再收到一条网络错误。
     */
    @GetMapping(value = "/api/auth/cloud-status", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<CloudAccountService.CloudStatus> cloudStatus() {
        CloudAccountService.CloudStatus status = cloudAccountService.status();
        // 未配置云端时返回 success=true + enabled=false：这是"本机走本地账号"这一正常状态，
        // 不是错误。回 fail 会让前端的错误处理把一个合法配置当成故障。
        return ApiResponse.ok(status);
    }

    /**
     * 云端网页注册成功后的自动登录。凭证由账号服务签发，用过即废。
     */
    @PostMapping(value = "/api/auth/desktop-login",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<UserDTO> desktopLogin(
            @RequestBody(required = false) DesktopLoginRequest req) {
        if (req == null || req.ticket() == null || req.ticket().isBlank()) {
            return ApiResponse.fail(ErrorCode.AUTH_SESSION_INVALID, "登录凭证无效");
        }
        if (!cloudAccountService.enabled()) {
            return ApiResponse.fail(ErrorCode.AUTH_CLOUD_NOT_CONFIGURED);
        }
        try {
            User user = cloudAccountService.loginWithTicket(req.ticket());
            return ApiResponse.ok(toUserDto(user, jwtSessionService.issueToken(user.getId())));
        } catch (CloudAccountException e) {
            log.warn("云端注册回跳登录失败: code={} msg={}",
                    e.errorCode().getCode(), e.getMessage());
            return ApiResponse.fail(e.errorCode(), e.getMessage());
        }
    }

    public record DesktopLoginRequest(String ticket) {
    }

    private static UserDTO toUserDto(User user, String token) {
        return UserDTO.builder()
                .userId(user.getId())
                .username(user.getUsername())
                .displayName(user.getDisplayName())
                .tenantId(user.getTenantId())
                .role(user.getRole())
                .token(token)
                .cloudTenantId(user.getCloudTenantId())
                .build();
    }

    /**
     * 登出。改成 POST + JSON：无 cookie 之后没有任何「浏览器自动清除」的环节，
     * 服务端只负责吊销 Redis 会话并摘掉该用户的 SSE 流，清 sessionStorage 与跳转由前端做。
     */
    @DeleteMapping("/api/tokens")
    @ResponseBody
    public ApiResponse<Void> logout(HttpServletRequest request) {
        jwtSessionService.logout(request);
        return ApiResponse.ok();
    }

    /**
     * 新建会话，返回服务端签发的 sessionId。
     *
     * <p>为什么 id 必须由服务端签发：会话作用域接口的归属判定是
     * {@code chat_conversations.id -> user_id}。id 若是客户端自造，那么「归属记录」只能等
     * 首条消息落库才出现，在那之前服务端无法区分「这是他的新会话」和「他在用别人的 id」，
     * 只能退化成「这个 id 被别人占了吗」的猜测式放行 —— 那就是越权口子。
     * 改成签发即认领：id 与 userId 同时写库，此后所有校验都是严格判等。
     */
    @PostMapping(value = "/api/conversations", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<NewConversationDTO> newConversation(HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        // 保留 s_ 前缀：只是可读性，代码里没有任何地方解析它。
        // UUID 去掉连字符后 32 位，加前缀 34 位，远低于 chat_conversations.id 的 100 上限。
        String sessionId = "s_" + UUID.randomUUID().toString().replace("-", "");
        if (!conversationStore.claim(userId, sessionId, null)) {
            // claim 只在 id 已存在且属主不同的时候返回 false。UUID 碰撞概率可忽略，
            // 走到这里说明是别的异常情况，直接报错比返回一个不可用的 id 好。
            log.error("新建会话认领失败 userId={} sessionId={}", userId, sessionId);
            return ApiResponse.fail(ErrorCode.CHAT_PERSIST_FAILED, "创建会话失败");
        }
        return ApiResponse.ok(new NewConversationDTO(sessionId));
    }


    @PostMapping(value = "/api/conversations/{sessionId}/files",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<UploadResultDTO> uploadFile(@RequestParam("file") MultipartFile file,
                                                       @PathVariable("sessionId") String sessionId,
                                                       HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        sessionAuthorization.requireOwner(userId, sessionId);
        if (Objects.isNull(file)) {
            return ApiResponse.fail(ErrorCode.FILE_EMPTY);
        }
        String originalName = file.getOriginalFilename();
        String contentType = file.getContentType();
        if (MultimodalMedia.looksLikeMediaButUnsupported(originalName, contentType)) {
            return ApiResponse.fail(ErrorCode.FILE_MEDIA_UNSUPPORTED,
                    "仅支持音频 mp3/wav/flac/m4a/ogg 与视频 mp4/mov/avi/wmv");
        }
        String mediaKind = MultimodalMedia.kindOf(originalName, contentType);
        if (file.getSize() > maxUploadSizeBytes) {
            return ApiResponse.fail(ErrorCode.FILE_TOO_LARGE,
                    "文件过大: " + (file.getSize() / 1024 / 1024) + "MB，上限 "
                            + (maxUploadSizeBytes / 1024 / 1024) + "MB");
        }
        try {
            var saved = fileStorageService.saveUploaded(
                    userId, sessionId, originalName, contentType, file);
            return ApiResponse.ok(new UploadResultDTO(
                    saved.getFilePath(),
                    saved.getOriginalFilename(),
                    Optional.ofNullable(saved.getMimeType()).orElse("application/octet-stream"),
                    saved.getFileSize(),
                    mediaKind,
                    saved.getExtractedTextPath()));
        } catch (Exception e) {
            return ApiResponse.fail(ErrorCode.FILE_UPLOAD_ERROR, e.getMessage());
        }
    }

    @GetMapping(value = "/api/tokens/current", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<AuthStatusDTO> authStatus(HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.ok(AuthStatusDTO.anonymous());
        }
        return authService.getUserById(userId)
                .map(user -> ApiResponse.ok(AuthStatusDTO.authenticated(
                        user.getId(), user.getUsername(), user.getDisplayName())))
                .orElse(ApiResponse.ok(AuthStatusDTO.anonymous()));
    }

    private Long resolveUserId(HttpServletRequest request) {
        Long fromAttr = JwtSessionService.userIdFromRequest(request);
        if (Objects.nonNull(fromAttr)) {
            return fromAttr;
        }
        return jwtSessionService.resolveUserIdAndRefresh(request);
    }

    /** Ensure session belongs to user. 判定逻辑只留 SessionAuthorizationService 一份。 */
    private boolean ownsSession(Long userId, String sessionId) {
        return sessionAuthorization.owns(userId, sessionId);
    }

    // ========== 执行中追加消息 ==========

    @PostMapping(value = "/api/conversations/{sessionId}/messages",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Void> appendUserMessage(@PathVariable("sessionId") String sessionId,
                                               @RequestBody Map<String, String> body,
                                               HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        String message = body == null ? null : body.get("message");
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(message)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId and message required");
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        }
        boolean ok = eventCenter.appendUserMessage(sessionId, message);
        if (!ok) {
            return ApiResponse.fail(ErrorCode.CHAT_SESSION_NOT_FOUND, "No active task for this session");
        }
        return ApiResponse.ok();
    }

    @DeleteMapping(value = "/api/conversations/{sessionId}/task",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Void> cancelChat(@PathVariable("sessionId") String sessionId,
                                        HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        }
        agentService.cancel(userId, sessionId);
        return ApiResponse.ok();
    }

    @PutMapping(value = "/api/conversations/{sessionId}/task/pause",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Void> pauseChat(@PathVariable("sessionId") String sessionId,
                                       HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        if (StringUtils.isBlank(sessionId))
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        if (!ownsSession(userId, sessionId)) return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        if (!streamingService.isTaskRunning(sessionId))
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "当前没有正在运行的任务");
        agentService.pause(sessionId);
        return ApiResponse.ok();
    }

    @PutMapping(value = "/api/conversations/{sessionId}/task/resume",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Void> resumeChat(@PathVariable("sessionId") String sessionId,
                                        HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        if (StringUtils.isBlank(sessionId))
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        if (!ownsSession(userId, sessionId)) return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        if (!streamingService.isTaskRunning(sessionId))
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "当前没有正在运行的任务");
        agentService.resume(sessionId);
        return ApiResponse.ok();
    }

    // ========== SSE streaming ==========

    @PostMapping(value = "/api/conversations/{sessionId}/messages/stream",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public SseEmitter chatStreamMultimodal(@PathVariable("sessionId") String sessionId,
                                           @Valid @NotNull @RequestBody ChatRequest req,
                                           HttpServletRequest request) {
        if (req != null) {
            req.setSessionId(sessionId);
        }
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            SseEmitter emitter = new SseEmitter(0L);
            try {
                emitter.send(SseEmitter.event().name("error").data("Not authenticated"));
                emitter.complete();
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
            return emitter;
        }
        String message = req.getMessage();
        String displayMessage = Objects.requireNonNullElse(message, "");
        // 归属校验。会话 id 现在由 POST /api/conversations 签发，签发时就已经把
        // userId 写进 chat_conversations，所以这里可以做严格判等：不是自己的会话一律拒。
        // 此前的放行条件里带了 occupiedByAnyone —— 那是「客户端自造 id」时代的补丁，
        // 副作用是把「id 还没被任何人占用」当成合法新会话，等于给抢注留门。已删除。
        if (StringUtils.isBlank(sessionId) || !ownsSession(userId, sessionId)) {
            log.warn("拒绝向非属主会话发问 userId={} sessionId={}", userId, sessionId);
            return streamingService.createErrorEmitter("error", MessageConstants.SSE_FORBIDDEN);
        }
        String role = req.getRole();  // 获取角色选择
        if (StringUtils.isNotBlank(sessionId)) {
            if (StringUtils.isNotBlank(req.getPermissionMode())) {
                permissionStore.setMode(sessionId, PermissionMode.from(req.getPermissionMode()));
            }
            if (StringUtils.isNotBlank(req.getConfirmPolicy())) {
                permissionStore.setConfirmPolicy(
                        sessionId, ConfirmPolicy.from(req.getConfirmPolicy()));
            }
            releaseAsksWhenFullAuto(sessionId);
        }
        List<String> images = Objects.isNull(req.getImages()) ? List.of() : req.getImages();
        List<FileAttachment> files = Objects.isNull(req.getFiles()) ? List.of() : req.getFiles();
        List<MediaRef> mediaRefs = Objects.isNull(req.getMediaRefs()) ? List.of() : req.getMediaRefs();
        List<com.miniagent.web.dto.FileRef> fileRefs = Objects.isNull(req.getFileRefs())
                ? List.of() : req.getFileRefs();
        StringBuilder queryTask = new StringBuilder(Optional.ofNullable(message).orElse(""));
        // 预上传附件：统一走安全提取 + 侧车 + 上下文预算（docx/pptx/pdf/md 等）
        if (Objects.nonNull(req.getFileRefs()) && !req.getFileRefs().isEmpty()) {
            String fileCtx = uploadedDocumentService.buildMessageContext(userId, req.getFileRefs());
            if (StringUtils.isNotBlank(fileCtx)) {
                queryTask.append(fileCtx);
            }
        }
        return agentService.chatStreamMultimodal(
                userId, sessionId, queryTask.toString(), displayMessage, images, files,
                mediaRefs, fileRefs, role);
    }

    /**
     * Authenticated generated-media boundary. Media is stored below an owner
     * directory and is never exposed through the generic static-resource chain.
     */
    @GetMapping("/api/generated-media/{owner}/{filename}")
    @ResponseBody
    public ResponseEntity<?> serveGeneratedMedia(@PathVariable("owner") String owner,
                                                 @PathVariable("filename") String filename,
                                                 HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (!safePathSegment(owner) || !safePathSegment(filename)) {
            return ResponseEntity.badRequest().body("Illegal path");
        }
        if (!Objects.equals(owner, String.valueOf(principal.userId()))
                && principal.role() != com.miniagent.config.entity.UserRole.SYSTEM_ADMIN) {
            return ResponseEntity.status(403).body("Forbidden");
        }

        try {
            Path root = mediaStorage.generatedRoot().toAbsolutePath().normalize();
            Path ownerRoot = root.resolve(owner).normalize();
            Path media = ownerRoot.resolve(filename).normalize();
            if (!ownerRoot.startsWith(root) || !media.startsWith(ownerRoot)) {
                return ResponseEntity.badRequest().body("Illegal path");
            }
            if (!Files.isRegularFile(media)) {
                return ResponseEntity.notFound().build();
            }
            String contentType = approvedInlineMediaType(filename, media);
            if (contentType == null) {
                return ResponseEntity.status(415).body("Unsupported media type");
            }
            // Range / If-Range / 206 / 416 全在共用出口里（音频拖进度条靠它），见 MediaResponses
            return MediaResponses.serve(media, filename, contentType, request);
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body("Failed to read media");
        }
    }

    /** 会话附件只能由会话 owner（或系统管理员）读取。 */
    @GetMapping("/api/conversation-media/{sessionId}/{filename}")
    @ResponseBody
    public ResponseEntity<?> serveConversationMedia(@PathVariable("sessionId") String sessionId,
                                                     @PathVariable("filename") String filename,
                                                     HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (!safePathSegment(sessionId) || !safePathSegment(filename)) {
            return ResponseEntity.badRequest().body("Illegal path");
        }
        if (principal.role() != com.miniagent.config.entity.UserRole.SYSTEM_ADMIN
                && !ownsSession(principal.userId(), sessionId)) {
            return ResponseEntity.status(403).body("Forbidden");
        }
        try {
            Path root = mediaStorage.conversationsDir().toAbsolutePath().normalize();
            Path sessionRoot = root.resolve(sessionId).normalize();
            Path media = sessionRoot.resolve(filename).normalize();
            if (!sessionRoot.startsWith(root) || !media.startsWith(sessionRoot)) {
                return ResponseEntity.badRequest().body("Illegal path");
            }
            if (!Files.isRegularFile(media)) {
                return ResponseEntity.notFound().build();
            }
            String contentType = approvedInlineMediaType(filename, media);
            if (contentType == null) {
                return ResponseEntity.status(415).body("Unsupported media type");
            }
            // Range / If-Range / 206 / 416 全在共用出口里（音频拖进度条靠它），见 MediaResponses
            return MediaResponses.serve(media, filename, contentType, request);
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body("Failed to read media");
        }
    }

    /** 会话附件下载口：图片/音视频走 inline 媒体口，其它上传文件作为附件下载。 */
    @GetMapping("/api/conversation-download/{sessionId}/{filename}")
    @ResponseBody
    public ResponseEntity<?> downloadConversationFile(@PathVariable("sessionId") String sessionId,
                                                      @PathVariable("filename") String filename,
                                                      HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (!safePathSegment(sessionId) || !safeFlatFileName(filename)) {
            return ResponseEntity.badRequest().body("Illegal path");
        }
        if (principal.role() != com.miniagent.config.entity.UserRole.SYSTEM_ADMIN
                && !ownsSession(principal.userId(), sessionId)) {
            return ResponseEntity.status(404).build();
        }
        try {
            Path root = mediaStorage.conversationsDir().toAbsolutePath().normalize()
                    .resolve(sessionId).normalize();
            Path file = resolveWorkspaceDownload(root, filename);
            if (file == null) return ResponseEntity.notFound().build();
            String contentType = Optional.ofNullable(Files.probeContentType(file))
                    .orElse(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(contentType));
            headers.setContentLength(Files.size(file));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(filename, StandardCharsets.UTF_8).build());
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
            return ResponseEntity.ok().headers(headers).body(new UrlResource(file.toUri()));
        } catch (Exception e) {
            log.warn("会话附件下载失败 sessionId={} filename={}", sessionId, filename, e);
            return ResponseEntity.internalServerError().body("Failed to read file");
        }
    }

    /** 已上传文档按上传用户归属提供下载，不复制大文件到每条会话目录。 */
    @GetMapping("/api/user-upload-download/{filename}")
    @ResponseBody
    public ResponseEntity<?> downloadUserUpload(@PathVariable("filename") String filename,
                                                @RequestParam(value = "name", required = false) String displayName,
                                                HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (!safeFlatFileName(filename)) {
            return ResponseEntity.badRequest().body("Illegal path");
        }
        try {
            Path uploads = mediaStorage.uploadsDir().toAbsolutePath().normalize();
            Path userRoot = uploads.resolve(String.valueOf(principal.userId())).normalize();
            Path file = resolveWorkspaceDownload(userRoot, filename);
            if (file == null) return ResponseEntity.notFound().build();
            String downloadName = safeDownloadName(displayName, filename);
            String contentType = Optional.ofNullable(Files.probeContentType(file))
                    .orElse(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(contentType));
            headers.setContentLength(Files.size(file));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(downloadName, StandardCharsets.UTF_8).build());
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
            return ResponseEntity.ok().headers(headers).body(new UrlResource(file.toUri()));
        } catch (Exception e) {
            log.warn("用户上传附件下载失败 userId={} filename={}", principal.userId(), filename, e);
            return ResponseEntity.internalServerError().body("Failed to read file");
        }
    }

    /** 历史消息中的用户上传图片使用 inline 媒体响应，避免把图片 URL 指向 attachment 下载端点。 */
    @GetMapping("/api/user-upload-media/{filename}")
    @ResponseBody
    public ResponseEntity<?> serveUserUploadedImage(@PathVariable("filename") String filename,
                                                     HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (!safeFlatFileName(filename) || !isInlineImageFilename(filename)) {
            return ResponseEntity.badRequest().body("Illegal image filename");
        }
        try {
            Path uploads = mediaStorage.uploadsDir().toAbsolutePath().normalize();
            Path userRoot = uploads.resolve(String.valueOf(principal.userId())).normalize();
            Path file = resolveWorkspaceDownload(userRoot, filename);
            if (file == null) return ResponseEntity.notFound().build();
            String contentType = approvedInlineMediaType(filename, file);
            if (contentType == null || !contentType.startsWith("image/")) {
                return ResponseEntity.status(415).body("Unsupported image type");
            }
            return MediaResponses.serve(file, filename, contentType, request);
        } catch (Exception e) {
            log.warn("用户上传图片预览失败 userId={} filename={}", principal.userId(), filename, e);
            return ResponseEntity.internalServerError().body("Failed to read image");
        }
    }

    private static boolean isInlineImageFilename(String filename) {
        String lower = Objects.requireNonNullElse(filename, "").toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".svg")
                || lower.endsWith(".bmp") || lower.endsWith(".avif");
    }

    private static String safeDownloadName(String requested, String fallback) {
        if (StringUtils.isBlank(requested)) return fallback;
        String basename = requested.replace('\\', '/');
        basename = basename.substring(basename.lastIndexOf('/') + 1);
        return safeFlatFileName(basename) ? basename : fallback;
    }

    /**
     * 工作区图片的受控读端点。
     *
     * <h2>为什么需要它</h2>
     *
     * <p>{@code write_file} 的相对路径落在 {@code workspace/}，而工作区<b>没有任何静态资源映射</b>
     * （{@code /api/generated-media/**} 只服务 {@code media/generated/<owner>/}，见
     * {@link MediaStorage#generatedRoot()}）。所以"模型手写一张 SVG 存成文件"这条降级路
     * 以前是完全看不见的：文件确实写成功了，对话里只剩一段文本 —— 图必然裂。
     *
     * <h2>边界</h2>
     *
     * <ul>
     *   <li>只认工作区<b>根目录下的扁平文件名</b>：解析后父目录必须就是根（{@link Path#getParent()}
     *       精确相等），{@code ../} 与子目录一律 404，端点不能被用来遍历目录树。</li>
     *   <li>只放行图片与视频，工作区里的 md / java / 配置文本一律 415。</li>
     *   <li>必须登录（{@code anyRequest().authenticated()}），响应仍走 {@link MediaResponses}，
     *       自带 {@code X-Content-Type-Options: nosniff} 与
     *       {@code Content-Security-Policy: default-src 'none'; sandbox}。</li>
     * </ul>
     *
     * <p><b>已知取舍：</b>工作区是单实例共享目录，没有 owner 维度，登录用户之间能互读对方工作区里的
     * 图片。这是 {@code write_file} 的落点决定的现状；本端点只把"图片"这一小类放开，不扩大到全文。
     */
    @GetMapping("/api/workspace-media/{filename}")
    @ResponseBody
    public ResponseEntity<?> serveWorkspaceMedia(@PathVariable("filename") String filename,
                                                 @RequestParam(value = "sid", required = false) String sid,
                                                 HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (!safeFlatFileName(filename)) {
            return ResponseEntity.badRequest().body("Illegal path");
        }
        Path root;
        try {
            root = workspaceRootForRequest(principal.userId(), sid);
        } catch (SecurityException e) {
            return ResponseEntity.notFound().build();
        }
        try {
            Path media = resolveWorkspaceMedia(root, filename);
            if (Objects.isNull(media)) {
                return ResponseEntity.notFound().build();
            }
            String contentType = approvedInlineMediaType(filename, media);
            if (contentType == null
                    || !(contentType.startsWith("image/") || contentType.startsWith("video/"))) {
                return ResponseEntity.status(415).body("Unsupported media type");
            }
            return MediaResponses.serve(media, filename, contentType, request);
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body("Failed to read media");
        }
    }

    /**
     * 登录后下载工作区根目录下的生成文件。
     *
     * <p>只接受扁平文件名，拒绝目录遍历、隐藏文件和越出工作区根的符号链接；
     * 不限制扩展名，因为模型可以生成 docx、xlsx、pdf、html 等交付物。
     * 响应使用 attachment，浏览器导航会触发保存而非把内容当页面打开。
     */
    @GetMapping("/api/workspace-download/{filename}")
    @ResponseBody
    public ResponseEntity<?> downloadWorkspaceFile(@PathVariable("filename") String filename,
                                                   @RequestParam(value = "sid", required = false) String sid,
                                                   HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (!safeFlatFileName(filename)) {
            return ResponseEntity.badRequest().body("Illegal path");
        }
        Path root;
        try {
            root = workspaceRootForRequest(principal.userId(), sid);
        } catch (SecurityException e) {
            return ResponseEntity.notFound().build();
        }
        try {
            Path file = resolveWorkspaceDownload(root, filename);
            if (file == null) {
                return ResponseEntity.notFound().build();
            }
            long size = Files.size(file);
            String contentType = Optional.ofNullable(Files.probeContentType(file))
                    .orElse(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(contentType));
            headers.setContentLength(size);
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(filename, StandardCharsets.UTF_8)
                    .build());
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
            if ("HEAD".equalsIgnoreCase(request.getMethod())) {
                return ResponseEntity.ok().headers(headers).build();
            }
            return ResponseEntity.ok().headers(headers).body(new UrlResource(file.toUri()));
        } catch (Exception e) {
            log.warn("工作区文件下载失败 filename={}", filename, e);
            return ResponseEntity.internalServerError().body("Failed to read file");
        }
    }

    /**
     * Resolve a concrete file reference inside the authenticated session workspace.
     * Query parameters preserve nested paths and Windows drive paths without turning
     * them into route segments. Absolute paths never grant access outside that root.
     */
    @GetMapping("/api/workspace-download")
    @ResponseBody
    public ResponseEntity<?> downloadWorkspaceReference(
            @RequestParam("path") String path,
            @RequestParam(value = "sid", required = false) String sid,
            HttpServletRequest request) {
        Object rawPrincipal = request == null ? null
                : request.getAttribute(JwtSessionService.ATTR_PRINCIPAL);
        if (!(rawPrincipal instanceof AuthenticatedUser principal)) {
            return ResponseEntity.status(401).body("Authentication required");
        }
        if (StringUtils.isBlank(sid) || !safeWorkspaceReferencePath(path)) {
            return ResponseEntity.badRequest().body("Invalid file reference");
        }
        Path root;
        try {
            root = workspaceRootForRequest(principal.userId(), sid);
        } catch (SecurityException e) {
            return ResponseEntity.notFound().build();
        }
        Path file = resolveWorkspaceReference(root, path);
        if (file == null) return ResponseEntity.notFound().build();
        try {
            String filename = file.getFileName().toString();
            String type = Optional.ofNullable(Files.probeContentType(file))
                    .orElse(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(type));
            headers.setContentLength(Files.size(file));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(filename, StandardCharsets.UTF_8).build());
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
            if ("HEAD".equalsIgnoreCase(request.getMethod())) {
                return ResponseEntity.ok().headers(headers).build();
            }
            return ResponseEntity.ok().headers(headers).body(new UrlResource(file.toUri()));
        } catch (Exception e) {
            log.warn("会话文件引用下载失败 sid={}", sid, e);
            return ResponseEntity.internalServerError().body("Failed to read file");
        }
    }

    /**
     * 媒体/下载端点该用哪个工作区根。
     *
     * <p><b>为什么要带 {@code sid}</b>：会话可以绑定自己的工作目录，文件落在那里之后，
     * 用固定的 {@code {dataDir}/workspace} 去找必然 404 —— 表现为"模型说写好了，页面全是裂图"。
     * 端点因此接受一个会话 id，按它的绑定目录解析。</p>
     *
     * <p><b>越权判定</b>：{@code sid} 来自查询串，可以随便填。所以必须先过
     * {@link SessionAuthorizationService#owns}；不通过统一抛 {@link SecurityException}
     * 由调用方转 404 —— 返回 403 等于告诉攻击者"这个会话存在但不是你的"。</p>
     *
     * <p>未绑定目录、或绑定目录已失效时退回默认工作区：这时文件本来就在默认工作区，
     * 而不是在某个外部目录。</p>
     */
    private Path workspaceRootForRequest(Long userId, String sid) {
        Path fallback = conversationWorkspaceService.defaultRoot(userId);
        if (StringUtils.isBlank(sid)) {
            return fallback;
        }
        String sessionId = sid.trim();
        if (sessionId.length() > 128) {
            throw new SecurityException("非法会话标识");
        }
        if (!sessionAuthorization.owns(userId, sessionId)) {
            throw new SecurityException("会话不属于当前用户");
        }
        return conversationWorkspaceService.effectiveRoot(sessionId, userId);
    }

    /**
     * 工作区文件名 → 图片文件；不满足图片白名单就返回 null。
     */
    static Path resolveWorkspaceMedia(Path workspaceRoot, String filename) {
        Path media = resolveWorkspaceDownload(workspaceRoot, filename);
        if (media == null) {
            return null;
        }
        try {
            return approvedInlineMediaType(filename, media) != null ? media : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /**
     * 工作区文件名 → 真实文件；不满足"根目录下的普通文件"就返回 null。
     * realpath 校验会拒绝符号链接指向根目录外的文件。
     */
    static Path resolveWorkspaceDownload(Path workspaceRoot, String filename) {
        if (Objects.isNull(workspaceRoot) || !safeFlatFileName(filename)) {
            return null;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path media = root.resolve(filename).normalize();
        if (!root.equals(media.getParent()) || !Files.isRegularFile(media)) {
            return null;
        }
        try {
            if (!root.toRealPath().equals(media.toRealPath().getParent())) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        return media;
    }

    static Path resolveWorkspaceReference(Path workspaceRoot, String value) {
        if (workspaceRoot == null || !safeWorkspaceReferencePath(value)) return null;
        try {
            Path root = workspaceRoot.toAbsolutePath().normalize();
            Path supplied = Path.of(value);
            Path file = (supplied.isAbsolute() ? supplied : root.resolve(supplied)).normalize();
            if (!file.startsWith(root) || file.equals(root)) return null;
            for (Path part : root.relativize(file)) {
                if (part.toString().startsWith(".")) return null;
            }
            if (!Files.isRegularFile(file)) return null;
            Path realRoot = root.toRealPath();
            Path realFile = file.toRealPath();
            return realFile.startsWith(realRoot) ? realFile : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean safeWorkspaceReferencePath(String value) {
        if (value == null || value.isBlank() || value.length() > 4000) return false;
        String normalized = value.replace('\\', '/');
        if (normalized.startsWith("//")) return false;
        String withoutDrive = normalized.replaceFirst("^[A-Za-z]:/", "");
        if (withoutDrive.chars().anyMatch(c -> c < 0x20 || "<>:\"|?*".indexOf(c) >= 0)) return false;
        return java.util.Arrays.stream(normalized.split("/")).noneMatch(".."::equals);
    }

    /**
     * 工作区文件名：允许中文（模型常按内容起名，如 {@code 秋日不打烊-封面.svg}），
     * 但禁止路径分隔符、{@code ..}、控制字符与隐藏文件。
     * 越界由 {@code 父目录 == 根目录} 精确比对兜底，不依赖这里。
     */
    private static boolean safeFlatFileName(String value) {
        if (value == null || value.isBlank() || value.length() > 180) {
            return false;
        }
        if (value.contains("..") || value.charAt(0) == '.') {
            return false;
        }
        if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || value.chars().anyMatch(c -> "<>:\"|?*".indexOf(c) >= 0)) {
            return false;
        }
        return value.chars().noneMatch(c -> c < 0x20);
    }

    private static boolean safePathSegment(String value) {
        return value != null && !value.isBlank()
                && value.length() <= 180
                && value.matches("[A-Za-z0-9][A-Za-z0-9._-]*")
                && !value.contains("..");
    }

    /**
     * 允许在对话区内联展示的媒体类型白名单。
     *
     * <p>{@code svg} 是 2026-10-22 加进来的：图片后端不可用时模型会降级成"手写 &lt;svg&gt; 存成文件"
     * （日志实证 {@code write_file -> workspace/cyberpunk_city_night.svg}），不放行它就永远只有裂图。
     * 风险面已被两层收住：{@link MediaResponses} 对每个响应下发
     * {@code X-Content-Type-Options: nosniff} 与 {@code Content-Security-Policy: default-src 'none'; sandbox}
     * —— {@code <img>} 上下文本来就不执行 SVG 里的脚本，直接打开 URL 也会被 sandbox 和 default-src 拦掉。
     *
     * <p>SVG 的系统 MIME 映射在不同机器上不一致（{@code image/svg+xml} / {@code text/plain} /
     * {@code application/xml}，取决于注册表），所以对 svg 只看扩展名、不信
     * {@link Files#probeContentType}：信它就等于在没装 SVG 关联的机器上随机 415。
     */
    static String approvedInlineMediaType(String filename, Path file) throws java.io.IOException {
        String lower = filename.toLowerCase(Locale.ROOT);
        String expected = lower.endsWith(".png") ? "image/png"
                : lower.endsWith(".jpg") || lower.endsWith(".jpeg") ? "image/jpeg"
                : lower.endsWith(".gif") ? "image/gif"
                : lower.endsWith(".webp") ? "image/webp"
                : lower.endsWith(".bmp") ? "image/bmp"
                : lower.endsWith(".avif") ? "image/avif"
                : lower.endsWith(".svg") ? "image/svg+xml"
                : lower.endsWith(".mp3") ? "audio/mpeg"
                : lower.endsWith(".wav") ? "audio/wav"
                : lower.endsWith(".mp4") ? "video/mp4"
                : lower.endsWith(".mov") ? "video/quicktime"
                : lower.endsWith(".avi") ? "video/x-msvideo"
                : lower.endsWith(".wmv") ? "video/x-ms-wmv"
                : null;
        if (expected == null || "image/svg+xml".equals(expected)) {
            return expected;
        }
        String probed = Files.probeContentType(file);
        return probed == null || expected.equalsIgnoreCase(probed) ? expected : null;
    }

    // ========== Session sync API ==========

    @GetMapping(value = "/api/conversations/{sessionId}/task",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<TaskStatusDTO> taskStatus(@PathVariable("sessionId") String sessionId,
                                                 HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.ok(new TaskStatusDTO(sessionId, false));
        }
        boolean running = streamingService.isTaskRunning(sessionId);
        com.miniagent.application.TaskProgressSnapshot progress = plannerStateStore.get(sessionId)
                .map(com.miniagent.application.TaskProgressSnapshot::fromActiveGraph).orElse(null);
        return ApiResponse.ok(new TaskStatusDTO(sessionId, running,
                running && agentService.isPauseRequested(sessionId),
                running && agentService.isPausedAtCheckpoint(sessionId), progress));
    }

    /**
     * 重连端点：刷新页面 / 新开浏览器后，挂载到正在运行（或刚结束仍在缓冲）的会话事件流，
     * 先重放已产出内容，再继续接收实时事件。无活动通道时发 "gone" 让前端回退到数据库加载。
     */
    @GetMapping(value = "/api/conversations/{sessionId}/messages/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter attachStream(@PathVariable("sessionId") String sessionId,
                                   HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            SseEmitter emitter = new SseEmitter(0L);
            try {
                emitter.send(SseEmitter.event().name("error").data("Not authenticated"));
                emitter.complete();
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
            return emitter;
        }
        // 归属判定只认 ownsSession。SessionAuthorizationService 已经用 AgentTaskRun 覆盖了
        // 「任务执行中、会话行与 ChatTask 都还没落库」这个窗口，不需要再靠 isTaskRunning 放宽。
        // 此前写成 !owns && !isTaskRunning：isTaskRunning 只看 sessionId、不看 userId，
        // 于是任何知道 sessionId 的登录用户，只要该会话正在跑，就能挂上别人的事件流，
        // 连 attachClient 的整段历史重放（提问原文 / 思考 / 已产出回答）一起读走。
        if (!ownsSession(userId, sessionId)) {
            SseEmitter emitter = new SseEmitter(0L);
            try {
                emitter.send(SseEmitter.event().name("error").data("Forbidden"));
                emitter.complete();
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
            return emitter;
        }
        // 服务层已处理：建 emitter、挂载（重放+实时）、无通道时发 gone
        return streamingService.attachStream(sessionId, userId);
    }

    @GetMapping(value = "/api/conversations", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<List<ConversationSummaryDTO>> listConversations(
            HttpServletRequest request,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "50") int size) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        var tasks = chatTaskRepository.findLatestTaskPerSession(userId,
                boundedPageRequest(page, size, MAX_MESSAGE_PAGE_SIZE));
        return ApiResponse.ok(tasks.stream().map(t -> new ConversationSummaryDTO(
                t.getSessionId(),
                t.getQuestion().length() > 40
                        ? t.getQuestion().substring(0, 40) : t.getQuestion(),
                Objects.nonNull(t.getCreatedAt()) ? t.getCreatedAt().toString() : ""
        )).toList());
    }

    @GetMapping(value = "/api/conversations/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> getConversation(@PathVariable("sessionId") String sessionId,
                                               HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        var conv = conversationService.getConversationForUser(userId, sessionId);
        if (Objects.isNull(conv)) {
            return ApiResponse.ok(new ConversationAbsentDTO(false, sessionId));
        }
        return ApiResponse.ok(conv);
    }

    @GetMapping(value = "/api/conversations/{sessionId}/messages",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<ConversationMessagesDTO> getConversationMessages(
            HttpServletRequest request,
            @PathVariable("sessionId") String sessionId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "10") int size) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        var tasks = chatTaskRepository.findByUserIdAndSessionIdAndDeletedFalseOrderByCreatedAtDesc(
                userId, sessionId, boundedPageRequest(page, size, MAX_MESSAGE_PAGE_SIZE));
        var list = new ArrayList<>(tasks.getContent());
        Collections.reverse(list);
        Map<Long, List<String>> legacyUploadsByTask = legacyUploadsByTask(list,
                fileStorageService.getUserSessionFiles(userId, sessionId));
        var progressByTask = taskProgressService == null ? Map.<Long, com.miniagent.application.TaskProgressSnapshot>of()
                : taskProgressService.forMessages(userId, sessionId, list);
        List<ConversationMessagesDTO.Task> mapped = new ArrayList<>();
        for (var t : list) {
            List<String> attachments = new ArrayList<>(toConversationImageUrls(sessionId, t.getImages()));
            attachments.addAll(legacyUploadsByTask.getOrDefault(t.getId(), List.of()));
            mapped.add(new ConversationMessagesDTO.Task(
                    t.getId(),
                    t.getQuestion(),
                    Optional.ofNullable(t.getAnswer()).orElse(""),
                    Objects.nonNull(t.getCreatedAt()) ? t.getCreatedAt().toString() : "",
                    attachments,
                    progressByTask.getOrDefault(t.getId(),
                            com.miniagent.application.TaskProgressSnapshot.fromJson(t.getTaskProgressJson()))));
        }
        return ApiResponse.ok(new ConversationMessagesDTO(mapped, tasks.hasNext()));
    }

    /**
     * 兼容旧版本：当时普通附件只写入 file_uploads.session_id，没有写入 chat_tasks.images。
     * 依据上传时间把它回挂到同会话中最近的后续消息；限制 30 分钟，避免把未发送的孤立上传
     * 错挂到很久之后的任务。新版本已经写入 images 的附件不会重复添加。
     */
    static Map<Long, List<String>> legacyUploadsByTask(List<ChatTask> tasks, List<FileUpload> uploads) {
        if (tasks == null || tasks.isEmpty() || uploads == null || uploads.isEmpty()) return Map.of();
        Map<Long, List<String>> result = new HashMap<>();
        Set<String> alreadyReferenced = new HashSet<>();
        for (ChatTask task : tasks) {
            String images = task.getImages();
            if (StringUtils.isBlank(images)) continue;
            for (String part : images.split(",")) {
                String key = part.trim().replace('\\', '/');
                if (key.startsWith("user-uploads/")) {
                    String filename = key.substring("user-uploads/".length()).split("\\?", 2)[0];
                    if (!filename.isBlank()) alreadyReferenced.add(filename);
                }
            }
        }
        for (FileUpload upload : uploads) {
            if (upload == null || StringUtils.isBlank(upload.getStoredFilename())
                    || StringUtils.isBlank(upload.getOriginalFilename())
                    || alreadyReferenced.contains(upload.getStoredFilename())
                    || !safeFlatFileName(upload.getStoredFilename())
                    || upload.getCreatedAt() == null) continue;
            ChatTask matched = tasks.stream()
                    .filter(task -> task.getCreatedAt() != null
                            && !task.getCreatedAt().isBefore(upload.getCreatedAt()))
                    .min(Comparator.comparing(task -> java.time.Duration.between(
                            upload.getCreatedAt(), task.getCreatedAt())))
                    .orElse(null);
            if (matched == null || java.time.Duration.between(upload.getCreatedAt(), matched.getCreatedAt())
                    .compareTo(java.time.Duration.ofMinutes(30)) > 0) continue;
            String mediaPath = isInlineImageFilename(upload.getStoredFilename())
                    ? "/api/user-upload-media/" : "/api/user-upload-download/";
            String url = mediaPath + upload.getStoredFilename()
                    + "?name=" + java.net.URLEncoder.encode(upload.getOriginalFilename(), StandardCharsets.UTF_8);
            result.computeIfAbsent(matched.getId(), ignored -> new ArrayList<>()).add(url);
            alreadyReferenced.add(upload.getStoredFilename());
        }
        return result;
    }

    /** chat_tasks.images 逗号分隔相对键 → 可回显的 HTTP 路径 */
    static List<String> toConversationImageUrls(String sessionId, String imagesCsv) {
        if (StringUtils.isBlank(imagesCsv)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : imagesCsv.split(",")) {
            String p = part == null ? "" : part.trim().replace('\\', '/');
            if (p.isEmpty()) {
                continue;
            }
            if (p.startsWith("user-uploads/")) {
                int query = p.indexOf('?');
                String key = query < 0 ? p : p.substring(0, query);
                String filename = key.substring("user-uploads/".length());
                String queryPart = query < 0 ? "" : p.substring(query);
                if (safeFlatFileName(filename)) {
                    out.add((isInlineImageFilename(filename)
                            ? "/api/user-upload-media/" : "/api/user-upload-download/") + filename + queryPart);
                }
                continue;
            }
            if (p.startsWith("http://") || p.startsWith("https://")
                    || p.startsWith("/api/generated-media/")) {
                out.add(p);
                continue;
            }
            if (p.startsWith("/conversation-images/")) {
                p = p.substring(1);
            }
            if (p.startsWith("conversation-images/")) {
                p = p.substring("conversation-images/".length());
            }
            String prefix = sessionId + "/";
            if (p.startsWith(prefix)) {
                p = p.substring(prefix.length());
            }
            if (safePathSegment(sessionId) && safePathSegment(p)) {
                out.add("/api/conversation-media/" + sessionId + "/" + p);
            }
        }
        return out;
    }

    @DeleteMapping(value = "/api/conversations/{sessionId}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Void> deleteConversationApi(
            HttpServletRequest request,
            @PathVariable("sessionId") String sessionId) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        }
        if (!conversationService.deleteConversationForUser(userId, sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "会话不存在或已删除");
        }
        return ApiResponse.ok();
    }

    @GetMapping(value = "/api/conversations/{sessionId}/token-usage",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> tokenUsage(@PathVariable("sessionId") String sessionId,
                                          HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        }
        return ApiResponse.ok(TokenUsageTracker.get(sessionId));
    }

    @GetMapping(value = "/api/token-usage", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> allTokenUsage(HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        // 按用户汇总还没做。返回空对象，避免把全站用量漏出去。
        return ApiResponse.ok(new TokenUsageAllDTO());
    }

    // ========== 轨迹监控 ==========

    /**
     * 轨迹页骨架。这里<b>不能</b>做服务端鉴权，原因见
     * {@link SecurityConfig#PUBLIC_PATHS} 的注释：去掉 cookie 之后，
     * 浏览器发起整页导航时不会携带 {@code Authorization: Bearer}，
     * 而 {@code resolveUserId(request)} 只认这个头（见
     * {@code JwtSessionService#extractBearerToken}）。
     *
     * <p>以前这里写了 {@code if (userId == null) return "login";}，
     * 结果就是：壳里 token 好好存着，点侧栏「轨迹」用
     * {@code window.location.href = '/trace'} 整页跳过去，服务端却拿不到任何身份，
     * 直接在 {@code /trace} 这个地址上渲染出登录页 —— 看起来像"被踢下线"，
     * 实际是一次必然发生的误判。登录页与会员页早就不做这个检查，只有这里漏改了。
     *
     * <p>放行骨架不等于放行数据：页面加载后 {@code /api/conversations}、
     * {@code /api/conversations/{sid}/executions}、{@code /api/executions/{id}/steps}
     * 每条都仍要 Bearer，由 {@code security.js} 统一注入；真没登录时第一个 401
     * 就会由它清凭证并跳 {@code /login}。
     */
    @GetMapping("/trace")
    public String showTracePage() {
        return "trace";
    }

    /** 轨迹页实时推送：落库一步推一步，替代前端轮询 */
    @GetMapping(value = "/api/conversations/{sessionId}/traces",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamTraces(@PathVariable("sessionId") String sessionId,
                                   HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId))
            return rejectTraceSse(MessageConstants.SSE_NOT_AUTHENTICATED);
        if (StringUtils.isBlank(sessionId) || !ownsSession(userId, sessionId))
            return rejectTraceSse(MessageConstants.SSE_FORBIDDEN);
        return traceSseHub.attach(sessionId);
    }

    private static SseEmitter rejectTraceSse(String message) {
        SseEmitter emitter = new SseEmitter(0L);
        try {
            emitter.send(SseEmitter.event().name("error").data(message));
            emitter.complete();
        } catch (Exception e) {
            emitter.completeWithError(e);
        }
        return emitter;
    }

    /** 当前任务的 todo 清单；会话所有权校验后才读取任务级状态。 */
    @GetMapping(value = "/api/conversations/{sessionId}/todos",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<List<TaskTodoStore.TodoItem>> listTodos(
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.ok(List.of());
        }
        return ApiResponse.ok(todoStore.get(sessionId));
    }

    /** Agent 节点全集目录（与 AgentStepNode 同步） */
    @GetMapping(value = "/api/trace-nodes", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Object getTraceNodeCatalog() {
        return com.miniagent.agent.trace.AgentStepNode.catalog();
    }

    @GetMapping(value = "/api/conversations/{sessionId}/steps",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> listSessionSteps(@PathVariable("sessionId") String sessionId,
                                                HttpServletRequest request,
                                                @RequestParam(value = "page", defaultValue = "0") int page,
                                                @RequestParam(value = "size", defaultValue = "200") int size) {
        return listSteps(request, sessionId, null, page, size);
    }

    @GetMapping(value = "/api/executions/{executionId}/steps",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> listExecutionSteps(@PathVariable("executionId") String executionId,
                                                  HttpServletRequest request,
                                                  @RequestParam(value = "page", defaultValue = "0") int page,
                                                  @RequestParam(value = "size", defaultValue = "200") int size) {
        return listSteps(request, null, executionId, page, size);
    }

    private ApiResponse<Object> listSteps(
            HttpServletRequest request,
            String sessionId,
            String executionId,
            int page,
            int size) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isNotBlank(sessionId) && !ownsSession(userId, sessionId)) {
            return ApiResponse.ok(List.of());
        }
        if (Objects.nonNull(executionId) && !executionId.isEmpty()) {
            if (!ownsExecution(userId, executionId)) {
                return ApiResponse.ok(List.of());
            }
            if (StringUtils.isNotBlank(sessionId) && !ownsSession(userId, sessionId)) {
                return ApiResponse.ok(List.of());
            }
            return ApiResponse.ok(agentTraceStepRepository
                    .findByExecutionIdOrderByTurnIndexAscIdAsc(executionId,
                            boundedPageRequest(page, size, MAX_TRACE_PAGE_SIZE)).getContent());
        }
        return ApiResponse.ok(agentTraceStepRepository
                .findBySessionIdOrderByTurnIndexAscIdAsc(sessionId,
                        boundedPageRequest(page, size, MAX_TRACE_PAGE_SIZE)).getContent());
    }

    /**
     * 规划决策轨迹（按 executionId）：GOAL_COMPILED / PROPOSAL / STATE_COMMIT / RECOVERY_* 等。
     */
    @GetMapping(value = "/api/executions/{executionId}/decisions",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> getPlannerDecisions(
            HttpServletRequest request,
            @PathVariable("executionId") String executionId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "200") int size) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(executionId))
            return ApiResponse.fail(ErrorCode.CHAT_MESSAGE_EMPTY);
        if (!ownsExecution(userId, executionId)) return ApiResponse.ok(List.of());
        List<AgentTraceStep> all = agentTraceStepRepository
                .findByExecutionIdOrderByTurnIndexAscIdAsc(executionId,
                        boundedPageRequest(page, size, MAX_TRACE_PAGE_SIZE)).getContent();
        if (all.isEmpty()) {
            return ApiResponse.ok(List.of());
        }
        return ApiResponse.ok(com.miniagent.agent.planner.PlannerDecisionNodes.filter(
                all, AgentTraceStep::getStepType));
    }

    /** 获取某 session 下所有执行任务的列表（按 executionId 分组） */
    @GetMapping(value = "/api/conversations/{sessionId}/inspector-snapshot",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<InspectorSnapshotDTO> inspectorSnapshot(
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.ok(new InspectorSnapshotDTO(List.of(), false, null, List.of()));
        }

        List<TaskTodoStore.TodoItem> todos = todoStore.get(sessionId);
        boolean running = streamingService.isTaskRunning(sessionId);
        List<AgentTraceStep> sessionSteps = new ArrayList<>(agentTraceStepRepository
                .findTop500BySessionIdOrderByIdDesc(sessionId));
        Collections.reverse(sessionSteps);
        Map<String, List<AgentTraceStep>> grouped = new LinkedHashMap<>();
        for (AgentTraceStep step : sessionSteps) {
            if (StringUtils.isBlank(step.getExecutionId())) continue;
            grouped.computeIfAbsent(step.getExecutionId(), ignored -> new ArrayList<>()).add(step);
        }
        Map.Entry<String, List<AgentTraceStep>> latest = grouped.entrySet().stream()
                .max(Comparator.comparingLong(entry -> entry.getValue().stream()
                        .map(AgentTraceStep::getId)
                        .filter(Objects::nonNull)
                        .mapToLong(Long::longValue)
                        .max().orElse(0L)))
                .orElse(null);
        if (latest == null) {
            return ApiResponse.ok(new InspectorSnapshotDTO(todos, running, null, List.of()));
        }

        List<AgentTraceStep> steps = latest.getValue();
        AgentTraceStep first = steps.get(0);
        AgentTraceStep last = steps.get(steps.size() - 1);
        String answerSummary = steps.stream()
                .filter(step -> "ANSWER".equals(step.getStepType()))
                .map(AgentTraceStep::getContent)
                .filter(Objects::nonNull)
                .findFirst().orElse("");
        if (answerSummary.length() > 100) answerSummary = answerSummary.substring(0, 100) + "...";
        TraceExecutionDTO execution = new TraceExecutionDTO(
                latest.getKey(), sessionId, Optional.ofNullable(first.getUserQuestion()).orElse(""),
                answerSummary, steps.size(), first.getCreatedAt(), last.getCreatedAt(), last.getStatus());
        return ApiResponse.ok(new InspectorSnapshotDTO(todos, running, execution, steps));
    }

    /** 获取某 session 下所有执行任务的列表（按 executionId 分组） */
    @GetMapping(value = "/api/conversations/{sessionId}/executions",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<List<TraceExecutionDTO>> getExecutions(
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId) || !ownsSession(userId, sessionId)) {
            return ApiResponse.ok(List.of());
        }
        List<AgentTraceStep> all = new ArrayList<>(agentTraceStepRepository
                .findTop500BySessionIdOrderByIdDesc(sessionId));
        Collections.reverse(all);
        // 按 executionId 分组，返回每个执行的摘要
        Map<String, List<AgentTraceStep>> grouped = new LinkedHashMap<>();
        for (AgentTraceStep s : all) {
            grouped.computeIfAbsent(s.getExecutionId(), k -> new ArrayList<>()).add(s);
        }
        List<TraceExecutionDTO> result = new ArrayList<>();
        for (var entry : grouped.entrySet()) {
            List<AgentTraceStep> steps = entry.getValue();
            AgentTraceStep first = steps.get(0);
            AgentTraceStep last = steps.get(steps.size() - 1);
            String question = first.getUserQuestion();
            // 尝试从 ANSWER 步骤获取答案摘要
            String answerSummary = steps.stream()
                    .filter(s -> "ANSWER".equals(s.getStepType()))
                    .map(s -> s.getContent())
                    .findFirst().orElse("");
            if (answerSummary.length() > 100) {
                answerSummary = answerSummary.substring(0, 100) + "...";
            }
            result.add(new TraceExecutionDTO(
                    entry.getKey(),
                    sessionId,
                    Optional.ofNullable(question).orElse(""),
                    answerSummary,
                    steps.size(),
                    first.getCreatedAt(),
                    last.getCreatedAt(),
                    last.getStatus()));
        }
        return ApiResponse.ok(result);
    }

    @GetMapping(value = "/api/conversations/{sessionId}/summary",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<TraceSummaryDTO> sessionSummary(@PathVariable("sessionId") String sessionId,
                                                       HttpServletRequest request) {
        return traceSummary(request, sessionId, null);
    }

    @GetMapping(value = "/api/executions/{executionId}/summary",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<TraceSummaryDTO> executionSummary(@PathVariable("executionId") String executionId,
                                                         HttpServletRequest request) {
        return traceSummary(request, null, executionId);
    }

    private ApiResponse<TraceSummaryDTO> traceSummary(
            HttpServletRequest request,
            String sessionId,
            String executionId) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isNotBlank(sessionId) && !ownsSession(userId, sessionId)) {
            return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        }
        long totalSteps, totalTurns;
        Long totalDuration;
        List<Object[]> toolStats;
        List<Object[]> slowestSteps = List.of();

        if (Objects.nonNull(executionId) && !executionId.isEmpty()) {
            if (!ownsExecution(userId, executionId)) {
                return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
            }
            if (StringUtils.isNotBlank(sessionId) && !ownsSession(userId, sessionId)) {
                return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
            }
            totalSteps = agentTraceStepRepository.countByExecutionId(executionId);
            totalTurns = agentTraceStepRepository.countDistinctTurnsByExecutionId(executionId);
            totalDuration = agentTraceStepRepository.sumDurationByExecutionId(executionId);
            toolStats = agentTraceStepRepository.toolStatsByExecutionId(executionId);
            slowestSteps = agentTraceStepRepository.slowestStepsPageByExecutionId(executionId,
                    PageRequest.of(0, 5));
        } else {
            totalSteps = agentTraceStepRepository.countBySessionId(sessionId);
            totalTurns = agentTraceStepRepository.countDistinctTurnsBySessionId(sessionId);
            totalDuration = agentTraceStepRepository.sumDurationBySessionId(sessionId);
            toolStats = agentTraceStepRepository.toolStatsBySessionId(sessionId);
        }

        List<TraceSummaryDTO.ToolStat> tools = new ArrayList<>();
        for (Object[] row : toolStats) {
            tools.add(new TraceSummaryDTO.ToolStat(
                    row[0] == null ? null : String.valueOf(row[0]),
                    ((Number) row[1]).longValue(),
                    Math.round(((Number) row[2]).doubleValue())));
        }
        List<TraceSummaryDTO.SlowStep> slowest = new ArrayList<>();
        for (Object[] row : slowestSteps) {
            if (slowest.size() >= 5) {
                break;
            }
            slowest.add(new TraceSummaryDTO.SlowStep(
                    row[0] == null ? null : String.valueOf(row[0]),
                    row[1] == null ? null : String.valueOf(row[1]),
                    row[2] instanceof Number n ? n : null));
        }
        return ApiResponse.ok(new TraceSummaryDTO(
                totalSteps,
                totalTurns,
                Optional.ofNullable(totalDuration).orElse(0L),
                tools,
                slowest));
    }

    private boolean ownsExecution(Long userId, String executionId) {
        var sessions = agentTraceStepRepository.findDistinctSessionIdsByExecutionId(
                executionId, PageRequest.of(0, 10));
        // Execution IDs should have one owner. Treat corrupt or unexpectedly
        // shared IDs as inaccessible instead of reading an unbounded owner set.
        return sessions.getTotalElements() <= 10 && !sessions.isEmpty()
                && sessions.getContent().stream().allMatch(id -> StringUtils.isNotBlank(id)
                && sessionAuthorization.owns(userId, id));
    }

    static PageRequest boundedPageRequest(int page, int size, int maxSize) {
        int boundedPage = Math.max(0, Math.min(page, MAX_PAGE_INDEX));
        int boundedSize = Math.max(1, Math.min(size, maxSize));
        return PageRequest.of(boundedPage, boundedSize);
    }

    // ========== 会话工作目录 ==========

    /**
     * 当前会话的工作目录。
     *
     * <p>返回的是<b>落库值</b>与<b>默认值</b>两个字段，不是一个"最终路径"：
     * 前端要能把"没绑定"和"绑定了但目录已被删掉"区分开，否则用户看到路径不变会以为没设成功。</p>
     */
    @GetMapping(value = "/api/conversations/{sessionId}/workspace",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> getConversationWorkspace(@PathVariable("sessionId") String sessionId,
                                                        HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        }
        sessionAuthorization.requireOwner(userId, sessionId);
        DatabaseConversationStore.Conversation conversation =
                conversationStore.getForUser(userId, sessionId);
        String bound = conversation == null ? null : conversation.workspaceRoot;
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("path", StringUtils.isBlank(bound) ? null : bound);
        view.put("defaultPath", conversationWorkspaceService.defaultRoot(userId).toString());
        view.put("effectivePath", conversationWorkspaceService.effectiveRoot(sessionId, userId).toString());
        view.put("missing", StringUtils.isNotBlank(bound)
                && conversationWorkspaceService.sessionRoot(sessionId, userId).isEmpty());
        return ApiResponse.ok(view);
    }

    /**
     * 绑定会话工作目录。校验规则全部在 {@link ConversationWorkspaceService}，
     * 这里只做身份与归属判定 —— 把规则写两遍必然会有一天两边不一致。
     */
    @PutMapping(value = "/api/conversations/{sessionId}/workspace",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> putConversationWorkspace(@PathVariable("sessionId") String sessionId,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        }
        sessionAuthorization.requireOwner(userId, sessionId);
        Object rawPath = body == null ? null : body.get("path");
        try {
            String stored = conversationWorkspaceService.bind(sessionId, userId,
                    rawPath == null ? null : String.valueOf(rawPath));
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("path", stored);
            view.put("effectivePath", stored);
            return ApiResponse.ok(view);
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, e.getMessage());
        }
    }

    /** 恢复默认工作区。 */
    @DeleteMapping(value = "/api/conversations/{sessionId}/workspace",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> deleteConversationWorkspace(@PathVariable("sessionId") String sessionId,
                                                           HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        }
        sessionAuthorization.requireOwner(userId, sessionId);
        try {
            conversationWorkspaceService.unbind(sessionId, userId);
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN, e.getMessage());
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("path", null);
        view.put("effectivePath", conversationWorkspaceService.defaultRoot(userId).toString());
        return ApiResponse.ok(view);
    }

    // ========== 权限模式（按会话） ==========

    @GetMapping(value = "/api/conversations/{sessionId}/permission",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> getPermissionMode(@PathVariable("sessionId") String sessionId,
                                                  HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        }
        sessionAuthorization.requireOwner(userId, sessionId);
        return ApiResponse.ok(permissionView(sessionId));
    }

    @PutMapping(value = "/api/conversations/{sessionId}/permission",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> putPermissionMode(@PathVariable("sessionId") String sessionId,
                                                 @RequestBody(required = false) Map<String, Object> body,
                                                 HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        }
        sessionAuthorization.requireOwner(userId, sessionId);
        if (body == null) {
            body = Map.of();
        }
        String action = Objects.isNull(body.get("action")) ? "set" : String.valueOf(body.get("action"));
        if ("approve_plan".equalsIgnoreCase(action)) {
            permissionStore.approvePlan(sessionId);
            eventCenter.appendUserMessage(sessionId,
                    com.miniagent.common.MessageConstants.SYSTEM_MESSAGE_PREFIX
                            + "用户已批准 Plan，请按 todo 开始执行写操作与交付。");
            return ApiResponse.ok(permissionView(sessionId));
        }
        if ("deny_ask".equalsIgnoreCase(action)) {
            String tool = Objects.isNull(body.get("tool")) ? "" : String.valueOf(body.get("tool"));
            String token = Objects.isNull(body.get("grantToken")) ? "" : String.valueOf(body.get("grantToken"));
            if (!permissionStore.denyAskToken(sessionId, token, tool)) {
                return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN,
                        "grantToken 无效、已过期或无活动等待调用");
            }
            return ApiResponse.ok(permissionView(sessionId));
        }
        if ("grant_ask".equalsIgnoreCase(action) || "grant_ask_and_always".equalsIgnoreCase(action)) {
            String tool = Objects.isNull(body.get("tool")) ? "" : String.valueOf(body.get("tool"));
            Object rawGrantToken = body.get("grantToken");
            if (rawGrantToken == null) {
                // `token` was used by an early preview client; retaining the
                // alias does not relax authorization because it is still
                // validated against the pending exact-invocation grant.
                rawGrantToken = body.get("token");
            }
            String grantToken = Objects.isNull(rawGrantToken)
                    ? "" : String.valueOf(rawGrantToken);
            // A tool name alone is deliberately insufficient. Older clients
            // may still send the action, but the server requires the opaque
            // token emitted for the exact invocation in permission_ask.
            if (StringUtils.isBlank(grantToken)) {
                return ApiResponse.fail(ErrorCode.CONFIG_INVALID,
                        "grantToken required; approval must be bound to the displayed invocation");
            }
            var owner = com.miniagent.common.context.OwnerContext.capture();
            var approved = "grant_ask_and_always".equalsIgnoreCase(action)
                    ? permissionStore.grantAskTokenAndAlwaysAllowForResume(sessionId, grantToken, tool, owner)
                    : permissionStore.grantAskTokenForResume(sessionId, grantToken, tool, owner);
            if (approved.isEmpty()) {
                return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN,
                        "grantToken 无效、已过期、无活动等待调用或不属于本会话");
            }
            return ApiResponse.ok(permissionView(sessionId));
        }

        // touched 用来区分"这次请求有没有显式改过任何一项"。
        // 原来的写法是 `else if (body.get("confirmPolicy") == null)`，只看 confirmPolicy 一项；
        // 加了 execPolicy 之后，只传 execPolicy 的请求会走到那个 else 里被强行重置成 default 模式 ——
        // 也就是"只想切执行策略，结果会话模式被悄悄改了"。这里改成显式记账。
        boolean touched = false;

        if (body.get("confirmPolicy") != null) {
            permissionStore.setConfirmPolicy(
                    sessionId, ConfirmPolicy.from(String.valueOf(body.get("confirmPolicy"))));
            touched = true;
        }
        if (body.get("execPolicy") != null) {
            String raw = String.valueOf(body.get("execPolicy")).trim();
            // 空串 / "default" / "inherit" 表示清除会话覆盖、跟随全局默认。
            if (raw.isEmpty() || "default".equalsIgnoreCase(raw) || "inherit".equalsIgnoreCase(raw)) {
                permissionStore.setExecPolicyOverride(sessionId, null);
            } else {
                ExecPolicy parsed = ExecPolicy.parse(raw);
                if (Objects.isNull(parsed)) {
                    // 刻意报错而不是兜底：静默兜底会让"我明明切到禁止了，怎么还在执行"极难查。
                    return ApiResponse.fail(ErrorCode.CONFIG_INVALID,
                            "execPolicy 取值无法识别: " + raw
                                    + "（可选 block / ask / allow，或 default 表示跟随全局）");
                }
                if (execPolicyService.isBlockLocked() && parsed != ExecPolicy.BLOCK) {
                    return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN,
                            "全局 execPolicy 为 block，生产安全策略禁止会话将其提升为 ask 或 allow");
                }
                permissionStore.setExecPolicyOverride(sessionId, parsed);
            }
            touched = true;
        }
        if (body.get("mode") != null) {
            permissionStore.setMode(sessionId, PermissionMode.from(String.valueOf(body.get("mode"))));
            touched = true;
        } else if (!touched) {
            // 一个字段都没传的请求保持原有行为：回到 default 模式。
            permissionStore.setMode(sessionId, PermissionMode.from("default"));
        }
        releaseAsksWhenFullAuto(sessionId);
        return ApiResponse.ok(permissionView(sessionId));
    }

    /**
     * 全自动生效的瞬间，把本会话已经挂住的两类人工确认一起撤掉。
     *
     * <p>后续步骤由 {@code PermissionPolicy} 与 {@code TaskTodoStore.needsConfirmGate}
     * 直接判定免批，不需要这里处理。这里处理的是**已经挂住**的那部分：</p>
     * <ul>
     *   <li>工具授权等待点 —— 工具线程还阻塞着，弹窗也已经显示；</li>
     *   <li>待办里因危险步闸门停在 {@code awaiting_confirm} 的条目 ——
     *       模型被告知"等用户在页面确认"，全自动下这一步永远不会有人点。</li>
     * </ul>
     *
     * <p>不放行的话，用户打开两个开关之后仍然要面对一个已经没必要的确认，
     * 也就仍然会认为「开了自动还在问」。放行是会话内的一次性动作，不写持久授权；
     * 同时推一条 SSE 事件让页面把弹窗收起来。</p>
     */
    private void releaseAsksWhenFullAuto(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            return;
        }
        if (!PermissionPolicy.isFullAuto(
                permissionStore.getMode(sessionId), permissionStore.getConfirmPolicy(sessionId))) {
            return;
        }
        int releasedAsks = permissionStore.releasePendingAsks(sessionId);
        // 待办放开后 persist() 会自己推一条 todo 事件，页面上的「待确认」随之变成「进行中」。
        int releasedItems = Objects.nonNull(taskTodoStore)
                ? taskTodoStore.releaseConfirmGatedItems(sessionId) : 0;
        if (releasedAsks <= 0 && releasedItems <= 0) {
            return;
        }
        log.info("全自动已生效，撤销已有确认 session={} 授权等待={} 待办确认={}",
                sessionId, releasedAsks, releasedItems);
        if (releasedAsks > 0) {
            eventCenter.publish(sessionId, "permission_ask_released",
                    "{\"released\":" + releasedAsks + "}");
        }
    }

    /**
     * 权限视图 = 会话态 + 全局 exec 策略 + 最终生效的 exec 策略。
     *
     * <p>为什么要把"全局"和"生效"都发给前端：用户看到"需批准"时得知道这是自己设的、
     * 还是全局默认带下来的 —— 否则改完全局配置发现某个会话没跟着变，
     * 只能靠猜（那个会话有会话级覆盖）。前端也能据此把"跟随全局"渲染成灰色占位。
     */
    private Map<String, Object> permissionView(String sessionId) {
        Map<String, Object> view = new java.util.LinkedHashMap<>(permissionStore.toView(sessionId));
        ExecPolicy global = execPolicyService.globalDefault();
        ExecPolicy effective = execPolicyService.effective(sessionId);
        view.put("execPolicyGlobal", global.wireName());
        view.put("execPolicyGlobalLabel", global.labelZh());
        view.put("execPolicyEffective", effective.wireName());
        view.put("execPolicyEffectiveLabel", effective.labelZh());
        view.put("execPolicyLocked", execPolicyService.isBlockLocked());
        view.put("execPolicyFollowsGlobal", Objects.isNull(permissionStore.getExecPolicyOverride(sessionId)));
        view.put("execPolicyOptions", java.util.Arrays.stream(ExecPolicy.values())
                .map(p -> Map.of("value", p.wireName(), "label", p.labelZh()))
                .toList());
        return view;
    }

    @PatchMapping(value = "/api/conversations/{sessionId}/todos/{id}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> confirmTodo(@PathVariable("sessionId") String sessionId,
                                           @PathVariable("id") int id,
                                           HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (StringUtils.isBlank(sessionId)) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "sessionId required");
        }
        if (!ownsSession(userId, sessionId)) {
            return ApiResponse.fail(ErrorCode.AUTH_FORBIDDEN);
        }
        if (id <= 0) {
            return ApiResponse.fail(ErrorCode.CONFIG_INVALID, "id required");
        }
        var snapOpt = plannerStateStore.get(sessionId);
        if (snapOpt.isPresent() && !snapOpt.get().graph().isEmpty()) {
            StateSnapshot snap = snapOpt.get();
            TaskGraph next = todoProjector.confirmByTodoId(snap.graph(), id);
            if (next == snap.graph()) {
                return ApiResponse.fail(ErrorCode.TODO_INVALID_STATE,
                        "图节点不是等待确认状态");
            }
            try {
                plannerStateStore.commit(
                        sessionId, snap.version(), snap.withGraph(next));
            } catch (PlannerStateStore.VersionConflictException e) {
                return ApiResponse.fail(
                        ErrorCode.TODO_INVALID_STATE, "状态已变更，请刷新后重试");
            }
            todoProjector.project(sessionId, next);
            return ApiResponse.ok(new TodoConfirmDTO(id, true));
        }
        String[] err = new String[1];
        List<TaskTodoStore.TodoItem> items = todoStore.confirm(sessionId, id, "CONFIRM: user", err);
        if (items == null) {
            String detail = err[0] == null ? "" : err[0];
            if (detail.contains("未找到")) {
                return ApiResponse.fail(ErrorCode.TODO_NOT_FOUND, detail);
            }
            return ApiResponse.fail(ErrorCode.TODO_INVALID_STATE,
                    StringUtils.isBlank(detail) ? ErrorCode.TODO_INVALID_STATE.getMessage() : detail);
        }
        return ApiResponse.ok(new TodoConfirmDTO(id, true));
    }

    // ========== MCP 状态 ==========

    @GetMapping(value = "/api/mcp", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<McpStatusDTO> mcpStatus(HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        boolean enabled = Objects.nonNull(mcpProperties) && mcpProperties.isEnabled();
        List<String> tools = Objects.isNull(mcpToolBridge) ? List.of() : mcpToolBridge.registeredToolNames();
        int serverCount = Objects.isNull(mcpProperties) || Objects.isNull(mcpProperties.getServers())
                ? 0 : mcpProperties.getServers().size();
        return ApiResponse.ok(new McpStatusDTO(
                enabled, serverCount, tools, tools.size()));
    }

    @PostMapping(value = "/api/mcp/servers", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> mcpRefreshAll(HttpServletRequest request) {
        return mcpRefresh(null, request);
    }

    @PostMapping(value = "/api/mcp/servers/{serverId}", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ApiResponse<Object> mcpRefreshOne(@PathVariable("serverId") String serverId,
                                             HttpServletRequest request) {
        return mcpRefresh(serverId, request);
    }

    private ApiResponse<Object> mcpRefresh(String serverId, HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return ApiResponse.fail(ErrorCode.AUTH_NOT_AUTHENTICATED);
        }
        if (Objects.isNull(mcpToolBridge)) {
            return ApiResponse.fail(ErrorCode.MCP_NOT_ENABLED);
        }
        try {
            String target = StringUtils.isNotBlank(serverId) && !"null".equals(serverId)
                    ? serverId : ALL_MCP_SERVERS;
            systemAdminService.recordAudit(
                    userId,
                    MCP_REFRESH_AUDIT_ACTION,
                    MCP_SERVER_AUDIT_TARGET,
                    target,
                    null,
                    Map.of("scope", ALL_MCP_SERVERS.equals(target) ? "all" : "single"));
            if (StringUtils.isNotBlank(serverId) && !"null".equals(serverId)) {
                return ApiResponse.ok(mcpToolBridge.refreshServer(serverId));
            }
            return ApiResponse.ok(mcpToolBridge.refreshAll());
        } catch (Exception e) {
            return ApiResponse.fail(ErrorCode.MCP_CONNECTION_FAILED, Objects.nonNull(e.getMessage()) ? e.getMessage() : "refresh failed");
        }
    }

    // ========== 模型配置（按用户） ==========

    @GetMapping(value = "/api/model", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> getModelConfig(HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return Map.of("success", false, "message", "Not authenticated");
        }
        return userModelConfigService.getView(userId);
    }

    @PutMapping(value = "/api/model", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> putModelConfig(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        Long userId = resolveUserId(request);
        if (Objects.isNull(userId)) {
            return Map.of("success", false, "message", "Not authenticated");
        }
        if (Objects.nonNull(body) && Boolean.TRUE.equals(body.get("reset"))) {
            return userModelConfigService.resetToDefault(userId);
        }
        String presetId = Objects.isNull(body) ? null : strOrNull(body.get("presetId"));
        String baseUrl = Objects.isNull(body) ? null : strOrNull(body.get("baseUrl"));
        String modelName = Objects.isNull(body) ? null : strOrNull(body.get("modelName"));
        String apiKey = Objects.isNull(body) ? null : strOrNull(body.get("apiKey"));
        Integer contextWindow = null;
        Object rawWindow = body == null ? null : body.get("contextWindowTokens");
        if (rawWindow != null) {
            try {
                if (!(rawWindow instanceof Number || rawWindow instanceof String)) throw new IllegalArgumentException();
                contextWindow = new java.math.BigDecimal(rawWindow.toString()).intValueExact();
            } catch (ArithmeticException | IllegalArgumentException invalid) {
                return Map.of("success", false, "errorCode", "INVALID_CONTEXT_WINDOW",
                        "message", "上下文窗口须为0（自动），或1024至10000000之间的整数；本次配置未保存。");
            }
        }
        return userModelConfigService.save(userId, presetId, baseUrl, modelName, apiKey, contextWindow);
    }

    private static String strOrNull(Object v) {
        if (Objects.isNull(v)) {
            return null;
        }
        return String.valueOf(v);
    }
}
