package com.miniagent.agent.tool;

import com.miniagent.agent.effect.EffectExecutionContext;
import com.miniagent.agent.effect.EffectObserver;
import com.miniagent.agent.effect.PreparedToolExecution;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;

/**
 * 工具注册表：统一注册、发现、调度所有可用工具。
 * Agent 循环通过此注册表执行工具调用。
 */
@Slf4j
@Component
public class ToolRegistry {

    private final boolean strictResourceBoundary;
    private final String instanceId = UUID.randomUUID().toString();

    public ToolRegistry() { this(false); }

    @Autowired
    public ToolRegistry(@Value("${agent.effects.file-verification-required:false}") boolean strictResourceBoundary) {
        this.strictResourceBoundary = strictResourceBoundary;
    }

    public boolean allowsExternalProcessStart() { return !strictResourceBoundary; }

    private boolean allowed(Tool tool) {
        // A capability supplied by a public registration caller is not an audit credential.
        // Strict mode remains fail-closed until trusted registration has an enforceable boundary.
        return !strictResourceBoundary;
    }

    public static final class Registration {
        private final ToolRegistry registry;
        private final Tool tool;
        private final ToolDescriptor descriptor;
        private final ToolSpecification specification;
        private final RegistrationIdentity identity;
        private Registration(ToolRegistry registry, Tool tool, ToolDescriptor descriptor, ToolSpecification specification) {
            this.registry = registry; this.tool = tool; this.descriptor = descriptor; this.specification = specification;
            this.identity = new RegistrationIdentity(registry.instanceId, UUID.randomUUID().toString());
        }
        public ToolDescriptor descriptor() { return descriptor; }
        public RegistrationIdentity identity() { return identity; }
    }

    public Registration capture(String name) {
        return tools.get(name);
    }

    private Tool registeredTool(Registration registration) {
        if (registration == null || registration.registry != this)
            throw new IllegalArgumentException("invalid tool registration");
        return registration.tool;
    }

    private final Map<String, Registration> tools = new ConcurrentHashMap<>();

    /** Admission and revocation linearize on the generation; admitted calls may finish. */
    private void admit(Registration registration) {
        registeredTool(registration);
        synchronized (registration) {
            if (tools.get(registration.tool.getName()) != registration)
                throw new IllegalStateException("TOOL_REGISTRATION_REVOKED");
        }
    }

    /**
     * 注册一个工具
     */
    public Registration register(Tool tool) {
        Objects.requireNonNull(tool, "tool");
        tool = tool.frozenCopy();
        if (StringUtils.isBlank(tool.getName())) {
            throw new IllegalArgumentException("工具名称不能为空");
        }
        ToolDescriptor descriptor = tool.descriptor();
        ToolSpecification specification = toSpecification(tool);
        Registration registration = new Registration(this, tool, descriptor, specification);
        Registration previous = tools.putIfAbsent(tool.getName(), registration);
        if (previous != null) {
            throw new IllegalStateException("工具重复注册: " + tool.getName());
        }
        log.debug("注册工具: {} - {}", tool.getName(), tool.getDescription());
        return registration;
    }

    /** 注销工具（MCP 热插拔 / 关闭时清理） */
    public void unregister(String name) {
        if (StringUtils.isBlank(name)) {
            return;
        }
        Registration registration = tools.get(name);
        if (registration != null) unregister(registration);
        log.debug("注销工具: {}", name);
    }

    /** Revoke exactly this generation; never remove a later registration with the same name. */
    public boolean unregister(Registration registration) {
        Tool tool = registeredTool(registration);
        synchronized (registration) { return tools.remove(tool.getName(), registration); }
    }

    public void unregisterByPrefix(String prefix) {
        if (StringUtils.isBlank(prefix)) {
            return;
        }
        List<Registration> captured = tools.values().stream()
                .filter(registration -> registration.tool.getName().startsWith(prefix)).toList();
        captured.forEach(this::unregister);
    }

    /**
     * 便捷注册（使用Map定义参数）
     */
    public void register(String name, String description,
                         Map<String, Object> parameters,
                         java.util.function.Function<String, String> handler) {
        register(Tool.builder()
                .name(name)
                .description(description)
                .parameters(parameters)
                .sideEffect(ToolConcurrencyPolicy.sideEffectOf(name))
                .idempotent(ToolConcurrencyPolicy.isIdempotent(name))
                .streamPrefetchSafe(ToolConcurrencyPolicy.isStreamPrefetchSafe(name))
                .executionProfile(ToolConcurrencyPolicy.profileOf(name))
                .handler(handler)
                .build());
    }

    /**
     * Register a tool whose result is already classified by its implementation.
     * Use this for tools returning arbitrary user/content text: legacy keyword
     * classification must never reinterpret successful data as an execution error.
     */
    public void registerStructured(String name, String description,
                                   Map<String, Object> parameters,
                                   java.util.function.Function<String, ToolResult> handler) {
        register(Tool.builder()
                .name(name)
                .description(description)
                .parameters(parameters)
                .sideEffect(ToolConcurrencyPolicy.sideEffectOf(name))
                .idempotent(ToolConcurrencyPolicy.isIdempotent(name))
                .streamPrefetchSafe(ToolConcurrencyPolicy.isStreamPrefetchSafe(name))
                .executionProfile(ToolConcurrencyPolicy.profileOf(name))
                .resultHandler(handler)
                .build());
    }

    /**
     * 类型安全注册：使用参数实体类定义参数
     *
     * @param name        工具名称
     * @param description 工具描述
     * @param paramsClass 参数实体类（继承自ToolParams）
     * @param handler     执行函数，接收参数实体类，返回结果字符串
     */
    public <T extends ToolParams> void register(String name, String description,
                                                 Class<T> paramsClass,
                                                 java.util.function.Function<T, String> handler) {
        Map<String, Object> schema = ToolParams.generateSchema(paramsClass);
        register(Tool.builder()
                .name(name)
                .description(description)
                .parameters(schema)
                .sideEffect(ToolConcurrencyPolicy.sideEffectOf(name))
                .idempotent(ToolConcurrencyPolicy.isIdempotent(name))
                .streamPrefetchSafe(ToolConcurrencyPolicy.isStreamPrefetchSafe(name))
                .executionProfile(ToolConcurrencyPolicy.profileOf(name))
                .handler(json -> {
                    T params = ToolParams.fromJson(json, paramsClass);
                    return handler.apply(params);
                })
                .build());
    }

    /** Register an exact prepared effect adapter; direct, unjournaled execution is denied. */
    <T extends ToolParams> void registerPreparedEffect(
            String name, String description, Class<T> paramsClass,
            java.util.function.BiFunction<T, EffectExecutionContext, PreparedEffectAction> factory) {
        Objects.requireNonNull(factory, "factory");
        Map<String, Object> schema = ToolParams.generateSchema(paramsClass);
        register(Tool.builder()
                .name(name)
                .description(description)
                .parameters(schema)
                .sideEffect(ToolConcurrencyPolicy.sideEffectOf(name))
                .idempotent(ToolConcurrencyPolicy.isIdempotent(name))
                .streamPrefetchSafe(false)
                .executionProfile(ToolConcurrencyPolicy.profileOf(name))
                .preparedEffectActionFactory((raw, context) -> {
                    ToolArgumentValidator.ValidationResult validation = ToolArgumentValidator.validate(schema, raw);
                    if (!validation.valid()) throw new IllegalArgumentException(validation.error().message());
                    return factory.apply(ToolParams.fromJson(raw, paramsClass), context);
                })
                .resultHandler(raw -> ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                        "该副作用工具必须通过带持久回执的受控执行管道派发", false))
                .build());
    }

    public PreparedHandle prepareEffect(String toolName, String argumentsJson,
                                        EffectExecutionContext context) throws Exception {
        Registration registration = capture(toolName);
        if (registration == null) throw new IllegalArgumentException("unknown prepared effect tool");
        return prepareEffect(registration, argumentsJson, context);
    }

    public PreparedHandle prepareEffect(Registration registration, String argumentsJson,
                                        EffectExecutionContext context) throws Exception {
        Tool tool = registeredTool(registration);
        if (!allowed(tool)) throw new SecurityException("tool resource capability is not authorized");
        admit(registration);
        PreparedEffectActionFactory factory = tool.getPreparedEffectActionFactory();
        if (factory == null) return null;
        PreparedEffectAction action = Objects.requireNonNull(factory.prepare(argumentsJson,
                Objects.requireNonNull(context, "context")), "prepared action");
        return new PreparedHandle(this, registration, action, context);
    }

    public boolean hasPreparedEffect(String toolName) {
        Registration registration = tools.get(toolName);
        return registration != null && registration.tool.getPreparedEffectActionFactory() != null;
    }

    public boolean hasPreparedEffect(Registration registration) {
        return registeredTool(registration).getPreparedEffectActionFactory() != null;
    }

    public void commitPrepared(PreparedHandle handle) throws Exception {
        Objects.requireNonNull(handle, "handle");
        synchronized (handle) {
            if (handle.registry != this || handle.state != PreparedState.PREPARED || handle.action.rejected()
                    || !allowed(handle.registration.tool)) throw new IllegalStateException("PREPARED_EFFECT_HANDLE_INVALID");
            handle.state = PreparedState.COMMITTING;
        }
        try {
            admit(handle.registration);
            handle.context.preObservationCommitter().commit(handle.action.contract(), handle.action.before());
            synchronized (handle) { handle.state = PreparedState.COMMITTED; }
        } catch (Exception | Error failure) {
            synchronized (handle) { handle.state = PreparedState.FAILED; }
            throw failure;
        }
    }

    public PreparedToolExecution executePrepared(PreparedHandle handle) throws Exception {
        try {
            admit(handle.registration);
        } catch (RuntimeException revoked) {
            discardPrepared(handle);
            throw revoked;
        }
        PreparedEffectAction action = consume(handle, true);
        if (action.rejected()) throw new IllegalArgumentException("rejected action cannot be dispatched");
        ToolResult result;
        try {
            result = Objects.requireNonNullElseGet(action.dispatch(),
                    () -> ToolResult.unknown("准备动作未返回结果", null));
        } catch (Exception uncertain) {
            result = ToolResult.unknown("文件副作用已派发但执行回执未知", null);
        } finally { action.discard(); }
        var after = action.observer().capture(action.contract());
        var observation = action.observer().classify(action.contract(), action.before(), after);
        if (!result.isSuccess() && observation.outcome() == com.miniagent.agent.effect.EffectObserver.Outcome.APPLIED) {
            observation = new EffectObserver.EffectObservation(
                    com.miniagent.agent.effect.EffectObserver.Outcome.INDETERMINATE,
                    observation.authority(), action.before(), after, "RESULT_UNCONFIRMED");
        }
        CompletionHandle completion = result.isSuccess()
                && observation.authority() == EffectObserver.Authority.AUTHORITATIVE
                && observation.outcome() == EffectObserver.Outcome.APPLIED
                ? new CompletionHandle(this, action, observation) : null;
        return new PreparedToolExecution(result, action.contract(), action.observer(),
                action.before(), after, observation, completion);
    }

    /**
     * Complete process-local bookkeeping only after the caller has durably
     * committed this exact execution's successful paired observations. The
     * opaque handle binds the original observation; it is not itself durable
     * proof and does not enable a strict or production writer.
     */
    public void acknowledgePreparedCompletion(CompletionHandle handle) {
        Objects.requireNonNull(handle, "handle");
        synchronized (handle) {
            if (handle.registry != this || handle.state != CompletionState.PENDING)
                throw new IllegalStateException("PREPARED_COMPLETION_HANDLE_INVALID_OR_CONSUMED");
            // A callback may partly complete before throwing. Never replay it.
            handle.state = CompletionState.ACKNOWLEDGING;
        }
        try {
            handle.action.finalizeObservation(handle.observation);
            synchronized (handle) { handle.state = CompletionState.ACKNOWLEDGED; }
        } catch (RuntimeException | Error failure) {
            synchronized (handle) { handle.state = CompletionState.FAILED; }
            throw failure;
        }
    }

    private enum CompletionState { PENDING, ACKNOWLEDGING, ACKNOWLEDGED, FAILED }

    /** Registry-issued, one-shot completion capability; exposes no callback. */
    public static final class CompletionHandle {
        private final ToolRegistry registry;
        private final PreparedEffectAction action;
        private final EffectObserver.EffectObservation observation;
        private CompletionState state = CompletionState.PENDING;

        private CompletionHandle(ToolRegistry registry, PreparedEffectAction action,
                                 EffectObserver.EffectObservation observation) {
            this.registry = registry;
            this.action = action;
            this.observation = observation;
        }
    }

    /** A registry-bound one-shot handle exposes observation metadata, never executable callbacks. */
    private enum PreparedState { PREPARED, COMMITTING, COMMITTED, FAILED, CONSUMED }

    public static final class PreparedHandle {
        private final ToolRegistry registry;
        private final Registration registration;
        private final PreparedEffectAction action;
        private final EffectExecutionContext context;
        private PreparedState state = PreparedState.PREPARED;
        private PreparedHandle(ToolRegistry registry, Registration registration, PreparedEffectAction action, EffectExecutionContext context) {
            this.registry = registry;
            this.registration = registration;
            this.action = action;
            this.context = context;
        }
        public boolean rejected() { return action.rejected(); }
        public ToolResult rejectedBeforeDispatch() { return action.rejection(); }
        public com.miniagent.agent.effect.EffectContract contract() { return action.contract(); }
        public com.miniagent.agent.effect.EffectObserver.Snapshot before() { return action.before(); }
    }

    public void discardPrepared(PreparedHandle handle) {
        PreparedEffectAction action = consume(handle, false);
        action.discard();
    }

    private PreparedEffectAction consume(PreparedHandle handle, boolean dispatch) {
        Objects.requireNonNull(handle, "handle");
        synchronized (handle) {
            if (handle.registry != this || handle.state == PreparedState.CONSUMED
                    || handle.state == PreparedState.COMMITTING
                    || (dispatch && (handle.state != PreparedState.COMMITTED || !allowed(handle.registration.tool))))
                throw new IllegalStateException("PREPARED_EFFECT_HANDLE_INVALID_OR_CONSUMED");
            handle.state = PreparedState.CONSUMED;
            return handle.action;
        }
    }

    /**
     * 执行工具调用
     * @param toolName 工具名称
     * @param argumentsJson 参数 JSON
     * @return 执行结果
     */
    public String execute(String toolName, String argumentsJson) {
        return executeResult(toolName, argumentsJson).legacyText();
    }

    public ToolResult executeResult(String toolName, String argumentsJson) {
        Registration registration = capture(toolName);
        if (registration == null) {
            return ToolResult.failure(ToolErrorCode.UNKNOWN_TOOL,
                    "未知工具: " + toolName + "。可用工具: " + availableToolNames(), false);
        }
        return executeResult(registration, argumentsJson);
    }

    public ToolResult executeResult(Registration registration, String argumentsJson) {
        Tool tool = registeredTool(registration);
        String toolName = tool.getName();
        if (!allowed(tool)) return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                "工具资源能力未经严格模式审计，已拒绝执行", false);
        try { admit(registration); }
        catch (IllegalStateException revoked) {
            return ToolResult.failure(ToolErrorCode.DEPENDENCY_UNAVAILABLE, "工具注册代次已撤销，请重新发起调用", false);
        }
        // Tool arguments can contain arbitrary private content, including
        // nested or encoded credentials. Never log their raw contents.
        if (log.isInfoEnabled()) {
            log.info("执行工具: {} 参数字符数: {}", toolName,
                    argumentsJson == null ? 0 : argumentsJson.length());
        }
        ToolResult result = tool.executeResult(argumentsJson);
        log.debug("工具执行完成: {} status={} errorCode={}",
                toolName, result.status(), result.errorCode());
        return result;
    }

    /**
     * 取某次调用的超时秒数：优先用参数算出来的自适应值，没有就用注册期的静态值。
     *
     * <p><b>注意</b>：这是 {@link Tool#getTimeoutSeconds()} / {@code adaptiveTimeoutSeconds}
     * 那套派生视图的读取口，<b>不在 AgentLoop 的闸门链路上</b> —— 闸门走
     * {@code ToolExecutionGuards.descriptor(...).timeoutSeconds()}（含
     * {@code agent.tools.timeout-overrides} 覆盖）。两条链取值可能不同，
     * 新代码不要用这个方法。</p>
     *
     * <p>返回的必须是<b>外层</b>预算（比工具自身宽），否则外层先触发会把超时升级成
     * 「终态未知」。</p>
     */
    public long timeoutSeconds(String toolName, String argumentsJson) {
        Registration registration = tools.get(toolName);
        if (registration == null) {
            return 60L;
        }
        Tool tool = registration.tool;
        Function<String, Long> adaptive = tool.getAdaptiveTimeoutSeconds();
        if (Objects.nonNull(adaptive)) {
            try {
                Long value = adaptive.apply(argumentsJson);
                if (Objects.nonNull(value) && value > 0) {
                    return value;
                }
            } catch (Exception e) {
                log.debug("自适应超时计算失败，回退静态值: {} - {}", toolName, e.getMessage());
            }
        }
        return tool.getTimeoutSeconds();
    }

    /**
     * 获取所有已注册工具的 ToolSpecification 列表（供 LangChain4j 使用）。
     *
     * 顺序固定：内置工具在前、MCP 工具在后，各自按名称排序。
     * 工具清单直接参与模型侧提示词前缀，顺序一旦抖动会整段击穿前缀缓存，
     * 所以这里不能直接暴露哈希表的迭代序。
     */
    public List<ToolSpecification> getSpecifications() {
        return stableOrder(tools.values().stream().map(registration -> registration.specification).toList());
    }

    public List<ToolSpecification> getSpecifications(Set<String> allowedToolNames) {
        if (Objects.isNull(allowedToolNames)) {
            return getSpecifications();
        }
        if (allowedToolNames.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> names = new LinkedHashSet<>(allowedToolNames);
        // 全工具面（含写文件+网页）时附带已注册 MCP，避免静态白名单漏掉 mcp__*
        List<ToolSpecification> result = new ArrayList<>();
        for (String name : names) {
            Registration registration = tools.get(name);
            if (registration != null) {
                result.add(registration.specification);
            }
        }
        return stableOrder(result);
    }

    /**
     * 工具清单定序：内置在前、MCP 在后，同类按名称排序。
     * 上层装配工具池时同样遵循「内置段 + MCP 段各自有序」的约定，这里保持一致。
     */
    private static List<ToolSpecification> stableOrder(Collection<ToolSpecification> specs) {
        List<ToolSpecification> out = new ArrayList<>(specs);
        out.sort(Comparator
                .comparingInt((ToolSpecification s) -> isMcpSpec(s) ? 1 : 0)
                .thenComparing(s -> Objects.toString(s.name(), ""), String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    private static boolean isMcpSpec(ToolSpecification spec) {
        String n = spec.name();
        return Objects.nonNull(n) && n.startsWith("mcp__");
    }

    /**
     * 获取所有工具
     */
    public Collection<ToolDescriptor> getAllTools() {
        return tools.values().stream().map(Registration::descriptor).toList();
    }

    /**
     * 检查工具是否存在
     */
    public boolean hasTool(String name) {
        return tools.containsKey(name);
    }

    public Optional<ToolDescriptor> getDescriptor(String name) {
        Registration registration = tools.get(name);
        return registration == null ? Optional.empty() : Optional.of(registration.descriptor());
    }

    /**
     * 获取可用工具名称集合（供构建系统提示词时判断注入哪些指导块）
     */
    public Set<String> getToolNames() {
        return Collections.unmodifiableSet(tools.keySet());
    }

    /**
     * 获取可用工具名称列表
     */
    public String availableToolNames() {
        return tools.keySet().stream().sorted().collect(Collectors.joining(", "));
    }

    /**
     * 将 Tool 转换为 LangChain4j 的 ToolSpecification。
     * LangChain4j 0.x 曾提供 {@code ToolParameters}；自 1.x 起改用 {@link JsonObjectSchema}（见 ToolSpecification.Builder#parameters）。
     */
    private ToolSpecification toSpecification(Tool tool) {
        ToolSpecification.Builder builder = ToolSpecification.builder()
                .name(tool.getName())
                .description(tool.getDescription());

        Map<String, Object> params = tool.getParameters();
        if (Objects.nonNull(params) && !params.isEmpty()) builder.parameters(ToolSchemaContract.modelSchema(params));

        return builder.build();
    }
}
