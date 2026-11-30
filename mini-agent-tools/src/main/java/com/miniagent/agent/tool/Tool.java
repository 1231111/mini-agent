package com.miniagent.agent.tool;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.AccessLevel;

import java.util.Collections;
import java.util.Map;
import java.util.function.Function;
import java.util.Objects;

/**
 * 工具抽象：一个可被 Agent 调用的外部能力。
 *
 * <p>执行契约（预算 / 闸门 / 锁 / 超时处置）集中在 {@link ToolExecutionProfile}，
 * 由 {@code ToolConcurrencyPolicy.profileOf(...)} 一处声明。下面的
 * {@code getTimeoutSeconds()} 等派生视图保持旧签名，调用方不必跟着改。</p>
 */
@Getter
@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public final class Tool {

    private final String name;
    private final String description;
    /** JSON Schema 格式的参数描述 */
    @Builder.Default
    private final Map<String, Object> parameters = Collections.emptyMap();
    @Builder.Default
    private final ToolSideEffect sideEffect = ToolSideEffect.EXTERNAL_WRITE;
    @Builder.Default
    private final ToolResourceCapability resourceCapability = ToolResourceCapability.UNCLASSIFIED;
    @Builder.Default
    private final boolean idempotent = false;
    @Builder.Default
    private final boolean streamPrefetchSafe = false;
    @Builder.Default
    private final boolean cancellable = false;
    /** 执行契约：预算 / 闸门 / 锁等待 / 并发范围 / 超时处置，一次声明。 */
    @Builder.Default
    private final ToolExecutionProfile executionProfile = ToolExecutionProfile.DEFAULT;

    /**
     * 按本次参数求外层闸门的函数（返回 0 或 null 表示回退到 {@link #executionProfile}）。
     *
     * <p>为什么闸门不能只在注册期定死：{@code exec_command} 跑 {@code git status} 和跑
     * {@code mvnw package} 需要的预算差三个数量级。注册只有工具名，没有参数，
     * 所以「随调用变化的闸门」只能由参数来算。</p>
     */
    @Getter(AccessLevel.PACKAGE)
    private final Function<String, Long> adaptiveTimeoutSeconds;
    /** 执行函数：接收参数 JSON 字符串，返回结果字符串 */
    @Getter(AccessLevel.NONE)
    private final Function<String, String> handler;
    /** 新执行器优先使用的结构化 handler；旧字符串 handler 继续兼容。 */
    @Getter(AccessLevel.NONE)
    private final Function<String, ToolResult> resultHandler;
    /** Typed prepare/dispatch adapter for file effects that require a durable journal boundary. */
    @Getter(AccessLevel.PACKAGE)
    private final PreparedEffectActionFactory preparedEffectActionFactory;

    // ─── 派生自 executionProfile 的执行契约视图（保持旧签名） ───

    /** 外层闸门秒数。随参数变化时看 {@link #adaptiveTimeoutSeconds}。 */
    public long getTimeoutSeconds() {
        return executionProfile.outerGateSeconds();
    }

    /** 自动重试次数。 */
    public int getMaxRetries() {
        return executionProfile.maxRetries();
    }

    /** 串行化范围。 */
    public ToolConcurrencyScope getConcurrencyScope() {
        return executionProfile.concurrencyScope();
    }

    /** {@code ARGUMENT} 范围的分锁参数键。 */
    public String getConcurrencyKeyArgument() {
        return executionProfile.concurrencyKeyArgument();
    }

    /**
     * 执行工具调用
     * @param argumentsJson LLM 返回的参数 JSON
     * @return 执行结果
     */
    String execute(String argumentsJson) {
        return executeResult(argumentsJson).legacyText();
    }

    ToolResult executeResult(String argumentsJson) {
        if (preparedEffectActionFactory != null) {
            return ToolResult.failure(ToolErrorCode.PERMISSION_DENIED,
                    "该副作用工具必须通过带持久回执的受控执行管道派发", false);
        }
        ToolArgumentValidator.ValidationResult validation =
                ToolArgumentValidator.validate(parameters, argumentsJson);
        if (!validation.valid()) {
            return validation.error();
        }
        if (Objects.isNull(handler) && Objects.isNull(resultHandler)) {
            return ToolResult.failure(ToolErrorCode.INTERNAL_ERROR,
                    "工具 " + name + " 未配置执行器", false);
        }
        try {
            if (Objects.nonNull(resultHandler)) {
                ToolResult result = resultHandler.apply(argumentsJson);
                return Objects.nonNull(result) ? result
                        : missingAcknowledgement(argumentsJson);
            }
            String raw = handler.apply(argumentsJson);
            return raw == null || raw.isBlank()
                    ? missingAcknowledgement(argumentsJson) : ToolResult.fromLegacy(raw);
        } catch (Exception e) {
            String message = "工具执行错误 [" + name + "]: " + e.getMessage();
            // Once a writing handler has started, an exception is not proof that
            // its side effects failed. A lost response after a remote commit must
            // enter the same UNKNOWN boundary as cancellation and timeout.
            return executionIsReadOnly(argumentsJson)
                    ? ToolResult.failure(ToolErrorCode.EXECUTION_FAILED, message, false)
                    : unconfirmedOutcome(message);
        }
    }

    private ToolResult missingAcknowledgement(String argumentsJson) {
        return executionIsReadOnly(argumentsJson)
                ? ToolResult.failure(ToolErrorCode.EMPTY_RESULT, "工具返回空结果", false)
                : unconfirmedOutcome("工具返回空结果，无法确认操作是否已生效");
    }

    private boolean executionIsReadOnly(String argumentsJson) {
        // exec_command is registered conservatively: the actual command decides
        // whether an exception can leave unconfirmed writes behind.
        ToolSideEffect actual = ToolConcurrencyPolicy.EXEC_TOOL.equals(name)
                ? ToolConcurrencyPolicy.sideEffectOf(name, argumentsJson) : sideEffect;
        return actual == ToolSideEffect.READ_ONLY;
    }

    private ToolResult unconfirmedOutcome(String message) {
        return ToolResult.unknown(message + "；操作可能已生效，请先核验实际状态，禁止直接重试", null);
    }

    public ToolDescriptor descriptor() {
        return new ToolDescriptor(name, description, parameters, sideEffect, idempotent,
                streamPrefetchSafe, cancellable, executionProfile);
    }

    Tool frozenCopy() {
        return Tool.builder().name(name).description(description)
                .parameters(freezeMap(parameters, 0)).sideEffect(sideEffect)
                .resourceCapability(Objects.requireNonNullElse(resourceCapability, ToolResourceCapability.UNCLASSIFIED))
                .idempotent(idempotent).streamPrefetchSafe(streamPrefetchSafe)
                .cancellable(cancellable).executionProfile(executionProfile)
                .adaptiveTimeoutSeconds(adaptiveTimeoutSeconds).handler(handler)
                .resultHandler(resultHandler).preparedEffectActionFactory(preparedEffectActionFactory).build();
    }

    private static Map<String, Object> freezeMap(Map<String, Object> input, int depth) {
        if (input == null) return Map.of();
        if (depth > 64) throw new IllegalArgumentException("tool schema nesting exceeds limit");
        Map<String, Object> copy = new java.util.LinkedHashMap<>();
        input.forEach((key, value) -> {
            if (key == null) throw new IllegalArgumentException("tool schema key cannot be null");
            copy.put(key, freezeValue(value, depth + 1));
        });
        return Collections.unmodifiableMap(copy);
    }

    private static Object freezeValue(Object value, int depth) {
        if (depth > 64) throw new IllegalArgumentException("tool schema nesting exceeds limit");
        if (value == null || value instanceof String || value instanceof Boolean
                || value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof Float || value instanceof Double
                || value instanceof java.math.BigInteger || value instanceof java.math.BigDecimal) return value;
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new java.util.LinkedHashMap<>();
            map.forEach((key, child) -> {
                if (!(key instanceof String name)) throw new IllegalArgumentException("tool schema keys must be strings");
                copy.put(name, freezeValue(child, depth + 1));
            });
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof java.util.List<?> list) {
            java.util.List<Object> copy = new java.util.ArrayList<>(list.size());
            for (Object child : list) copy.add(freezeValue(child, depth + 1));
            return Collections.unmodifiableList(copy);
        }
        throw new IllegalArgumentException("tool schema contains unsupported mutable value type");
    }
}
