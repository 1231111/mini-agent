package com.miniagent.agent.planner;

import com.miniagent.agent.core.AgentLoop;
import com.miniagent.agent.core.ExecutionControl;
import com.miniagent.agent.core.ModelCallControl;
import com.miniagent.agent.todo.LlmJudgeTodoValidator;
import com.miniagent.agent.todo.AcceptanceEvidenceFiles;
import com.miniagent.agent.todo.AcceptanceFeedback;
import com.miniagent.agent.todo.TaskTodoStore;
import com.miniagent.agent.todo.TodoSemanticValidator;
import com.miniagent.agent.tool.BuiltinTools;
import com.miniagent.agent.tool.CapabilityRegistry;
import com.miniagent.agent.tool.CommandSemantics;
import com.miniagent.agent.tool.PathGuard;
import com.miniagent.agent.tool.ToolResult;
import com.miniagent.agent.tool.ToolStatus;
import com.miniagent.agent.sandbox.managed.ManagedSandboxProofRef;
import com.miniagent.agent.sandbox.managed.ManagedSandboxValidationVerifier;
import com.miniagent.agent.sandbox.managed.SandboxValidationContext;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 步骤始终按冻结的 doneWhen 验收；只有 llm_judge/带 criteria 的 validation 才调用评判模型。
 * 旧 strict-eval 配置不再控制验收，不能通过配置关闭证据检查。
 */
@Component
public class StepEvaluator {

    private static final Pattern EXIT_CODE =
            Pattern.compile("^\\s*exit_code\\s*=\\s*(-?\\d+)(?:\\s|$)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> FILE_READ_OBSERVATION_TOOLS =
            Set.of("read_file", "list_files", "read_package", "search_code", "image_inspect");

    public record EvalResult(boolean ok, String reason, SemanticAcceptanceReceipts.Proof acceptanceProof,
                             AcceptanceFeedback feedback) {
        public EvalResult(boolean ok, String reason) { this(ok, reason, null, null); }
        public EvalResult(boolean ok, String reason, SemanticAcceptanceReceipts.Proof proof) { this(ok, reason, proof, null); }
        public static EvalResult pass() { return new EvalResult(true, ""); }
        public static EvalResult fail(String r) { return new EvalResult(false, r == null ? "" : r); }
        public static EvalResult feedback(AcceptanceFeedback feedback) {
            return new EvalResult(feedback.passed(), feedback.passed() ? "" : feedback.legacyError(), null, feedback);
        }
    }

    /**
     * 图终验：不看节点 SUCCESS 戳，重跑冻结的 doneWhen；Goal.successCriteria
     * 只认文件名或与节点 doneWhen.criteria 对齐的评判句。
     * ponytail: 其余开放文本要隔离评判模型，现在拒绝而不是跳过。
     */
    public record GraphEval(boolean ok, String nodeId, String reason,
                            Map<String, ArtifactSnapshot> artifacts) {
        public GraphEval {
            artifacts = artifacts == null ? Map.of() : Map.copyOf(artifacts);
        }
        public GraphEval(boolean ok, String nodeId, String reason) {
            this(ok, nodeId, reason, Map.of());
        }
        public static GraphEval pass() {
            return new GraphEval(true, "", "");
        }

        static GraphEval pass(Map<String, ArtifactSnapshot> artifacts) {
            return new GraphEval(true, "", "", artifacts);
        }

        public static GraphEval fail(String nodeId, String reason) {
            return new GraphEval(false, nodeId == null ? "" : nodeId,
                    reason == null ? "" : reason);
        }
    }

    /** Process-local proof of the exact file examined during this graph evaluation. */
    record ArtifactSnapshot(String declaredPath, Path realPath, Object fileKey,
                            java.nio.file.attribute.FileTime created,
                            java.nio.file.attribute.FileTime modified, long size, String sha256) { }

    private final PlannerMetrics metrics;
    private final LlmJudgeTodoValidator llmJudge;
    private final boolean sourceEvidenceRequired;
    @Autowired(required = false)
    private ManagedSandboxValidationVerifier managedSandboxValidationVerifier;
    @Autowired(required = false)
    private com.miniagent.agent.execution.ActionJournal actionJournal;
    @Autowired(required = false)
    private com.miniagent.agent.sandbox.managed.ManagedSandboxExecutionCoordinator sandboxCoordinator;
    @Autowired(required = false)
    private com.miniagent.agent.sandbox.managed.ManagedSandboxRequestFactory sandboxRequestFactory;
    @Autowired(required = false)
    private ModelCallControl modelCallControl;

    /** PlannerProperties remains in the constructor for compatibility with existing callers. */
    public StepEvaluator(PlannerProperties ignoredProperties,
                         PlannerMetrics metrics,
                         @Autowired(required = false) LlmJudgeTodoValidator llmJudge) {
        this.metrics = metrics;
        this.llmJudge = llmJudge;
        this.sourceEvidenceRequired = ignoredProperties != null && ignoredProperties.isSourceEvidenceRequired();
    }

    public EvalResult evaluate(TaskNode node, String toolResult, String evidence) {
        return evaluate(node, toolResult, evidence, false);
    }

    /** A concrete ToolResult outranks heuristics over its human-readable payload. */
    public EvalResult evaluate(TaskNode node, ToolResult structuredResult, String evidence) {
        return evaluate(node, structuredResult, evidence, "", "");
    }

    /** Evaluate with the invocation identity captured by the scheduler, not supplied by the model. */
    public EvalResult evaluate(TaskNode node, ToolResult structuredResult, String evidence,
                               String toolName, String toolArguments) {
        return evaluate(node, structuredResult, evidence, StringUtils.isBlank(toolName) ? List.of()
                : List.of(new CommandReceipt(toolName, toolArguments, structuredResult)));
    }

    public EvalResult evaluate(TaskNode node, ToolResult structuredResult, String evidence,
                               List<CommandReceipt> commandReceipts) {
        return evaluate(node, structuredResult, evidence, commandReceipts, null);
    }

    /** Snapshot is runtime-owned: it binds user-input provenance to the same task and plan. */
    EvalResult evaluate(TaskNode node, ToolResult structuredResult, String evidence,
                        List<CommandReceipt> commandReceipts, StateSnapshot snapshot) {
        if (structuredResult == null) {
            return evaluate(node, "", evidence, false, snapshot, commandReceipts);
        }
        if (!structuredResult.isSuccess()) {
            return reject("tool error: " + abbreviate(
                    StringUtils.defaultIfBlank(structuredResult.message(), structuredResult.legacyText()), 400));
        }
        return evaluate(node, structuredResult.legacyText(), evidence, true, snapshot,
                commandReceipts);
    }

    record CommandReceipt(String toolName, String arguments, ToolResult result,
                          ManagedSandboxProofRef sandboxProof) {
        CommandReceipt(String toolName, String arguments, ToolResult result) {
            this(toolName, arguments, result, null);
        }
    }

    private EvalResult evaluate(TaskNode node, String toolResult, String evidence,
                                boolean structuredSuccess) {
        return evaluate(node, toolResult, evidence, structuredSuccess, null);
    }

    private EvalResult evaluate(TaskNode node, String toolResult, String evidence,
                                boolean structuredSuccess, StateSnapshot acceptedSnapshot) {
        return evaluate(node, toolResult, evidence, structuredSuccess, acceptedSnapshot, List.of());
    }

    private EvalResult evaluate(TaskNode node, String toolResult, String evidence,
                                boolean structuredSuccess, StateSnapshot acceptedSnapshot,
                                List<CommandReceipt> commandReceipts) {
        if (node == null) {
            return reject("missing node");
        }
        DoneWhen dw = node.doneWhen() == null ? DoneWhen.note() : node.doneWhen();
        String spec = dw.wire();
        String ev = StringUtils.isNotBlank(evidence) ? evidence.trim()
                : (toolResult == null ? "" : toolResult.trim());
        String acceptanceExecutionId = acceptedSnapshot == null ? "" : acceptedSnapshot.executionId();
        try { ev = ExecutionEvidence.resolveForAcceptance(node, acceptanceExecutionId, ev); }
        catch (EvidenceSnapshotStore.UnavailableException unavailable) {
            String criterion = dw.semanticChecks().isEmpty() ? dw.criteria() : dw.semanticChecks().getFirst();
            return EvalResult.feedback(AcceptanceFeedback.unavailable(criterion, unavailable.getMessage()));
        }
        if ("file_read".equalsIgnoreCase(node.capability()) && !dw.semanticChecks().isEmpty()
                && !hasCurrentFileReadObservation(node, ev, commandReceipts)) {
            return EvalResult.feedback(AcceptanceFeedback.missing(dw.semanticChecks().get(0),
                    "文件取证节点缺少当前已配对成功的读取或搜索回执；历史结论、模型自述和工具发现不能代替本次取证",
                    List.of("通过当前节点获准的文件读取或搜索工具取得与冻结验收条件对应的真实回执")));
        }
        if (sourceEvidenceRequired && FactualEvidencePolicy.applies(node)) {
            if (!dw.semanticChecks().contains(FactualEvidencePolicy.SOURCE_CRITERION)) {
                return reject("研究节点尚未保留来源核验条件，必须重新规划并冻结验收要求");
            }
            if (!FactualEvidencePolicy.hasCurrentSource(ev)) {
                return EvalResult.feedback(AcceptanceFeedback.missing(FactualEvidencePolicy.SOURCE_CRITERION,
                        "缺少当前节点取得的完整来源回执，文字自述或搜索摘要不能代替事实核验",
                        List.of("通过read_file/web_extract/http_get等工具取得与结论对应的可追溯原文片段")));
            }
        }
        if (looksLikeFileDelivery(node) && isHollowEvidence(ev)) {
            return reject("file delivery 节点不能用空洞 evidence 放行");
        }
        if (looksLikeAcquire(node) && isHollowEvidence(ev)) {
            return reject("获取类节点不能用空洞 evidence 放行");
        }
        if (!structuredSuccess && (looksLikeToolError(toolResult) || looksLikeToolError(ev))) {
            // 400 而不是 200：这条 reason 会被 RecoveryEngine 装进 FailureDiagnosis.reason，
            // 再原样拼进 tryLlmReplan 的重规划提示词 —— 它是模型唯一能看到的失败细节。
            // 200 字刚好卡掉服务端返回里靠后的关键字段（SongGenerationService 的
            // hint 自带 300 字响应体片段，加上 error 文案就超过 200 了）。
            return reject("tool error: " + abbreviate(ev, 400));
        }

        EvalResult structural;
        String artifactHash = "";
        if (dw.isJudge()) {
            structural = StringUtils.isBlank(ev) ? EvalResult.feedback(AcceptanceFeedback.missing(dw.criteria(),
                    "缺少语义验收 evidence", List.of("冻结验收条件对应的当前工具事实证据"))) : EvalResult.pass();
        } else if (dw.isCommand()) {
            structural = checkCommandEvidence(commandReceipts, dw.criteria());
        } else if (dw.isValidation()) {
            structural = dw.semanticChecks().isEmpty() ? checkValidation(ev, structuredSuccess)
                    : (StringUtils.isBlank(ev) ? reject("缺少验证 evidence") : EvalResult.pass());
        } else if (dw.isNote() && looksLikeFileDelivery(node)) {
            structural = evaluateFile(node, ev, dw.path());
        } else if (dw.isNote()) {
            if (StringUtils.isBlank(ev) || isHollowEvidence(ev)) {
                return reject("缺少 evidence");
            }
            structural = EvalResult.pass();
        } else if (dw.isFile() || dw.isMedia()) {
            TodoSemanticValidator.Result r = TodoSemanticValidator.validate(
                    node.name(), spec, ev);
            if (!r.ok()) {
                return reject(r.error());
            }
            artifactHash = r.contentHash();
            structural = EvalResult.pass();
        } else {
            return reject("未知 doneWhen.type: " + dw.type());
        }
        if (!structural.ok() || dw.semanticChecks().isEmpty()) return structural;
        // Structural guards inspect the restored observations; the judge receives
        // the same immutable reference and independently revalidates it before I/O.
        String semanticEvidence = ExecutionEvidence.hasSnapshotReference(evidence) ? evidence : ev;
        CommandReceipt managedCommand = null;
        if (dw.isCommand()) {
            CommandReceipt receipt = matchingCommandReceipt(commandReceipts, dw.criteria());
            if (receipt != null && "sandbox_exec".equals(receipt.toolName())) {
                // The command/receipt pair comes from the runtime, not the model's
                // evidence claim. checkCommandEvidence above already verified its
                // managed proof against the current execution and frozen command.
                semanticEvidence = managedCommandSemanticEvidence(node, receipt, acceptedSnapshot);
                if (semanticEvidence == null) return EvalResult.feedback(AcceptanceFeedback.unavailable(
                        dw.criteria(), "沙箱命令的完整输出或输入回执无法与已验证凭据核对，尚不能进行语义验收"));
                managedCommand = receipt;
            }
        }
        if (dw.isFile()) {
            semanticEvidence = fileContentForSemanticCheck(dw.path(), artifactHash);
            if (semanticEvidence == null) return reject("文件结构验收通过，但内容尚未验证：无法读取完整文本；请提供独立验证节点");
            if (sourceEvidenceRequired && FactualEvidencePolicy.applies(node)) {
                semanticEvidence = FactualEvidencePolicy.withArtifact(semanticEvidence, ev);
                if (semanticEvidence == null) return reject("文件与来源证据无法组成可信验收材料");
            }
        }
        // Reuse a command verdict only after reconstructing the same complete,
        // revalidated managed evidence in the same execution and plan. The
        // terminal CAS persists this proof alongside node success.
        SemanticAcceptanceReceipts.Proof proof = managedCommand == null
                ? fileAcceptanceProof(node, semanticEvidence)
                : commandAcceptanceProof(acceptedSnapshot, node, managedCommand, semanticEvidence);
        if (SemanticAcceptanceReceipts.matches(acceptedSnapshot, node, proof)) {
            boolean stable = managedCommand == null ? stableFileProof(node, semanticEvidence, artifactHash, proof)
                    : stableCommandProof(acceptedSnapshot, node, managedCommand, semanticEvidence, proof);
            return stable ? new EvalResult(true, "", proof)
                    : reject("复用语义验收期间输入、回执或评判模型发生变化，请重新验证");
        }
        // A command's output and its complete frozen checks describe one
        // acceptance decision. Review their conjunction once per acceptance
        // pass, rather than spending a separate model call for each item.
        // A graph final without a matching durable proof enters this path too.
        List<String> reviewCriteria = dw.isCommand()
                ? List.of(commandSemanticCriterion(dw)) : dw.semanticChecks();
        for (String criterion : reviewCriteria) {
            EvalResult checked;
            try (var ignored = EvidenceSnapshotStore.bindAcceptanceExecution(acceptanceExecutionId)) {
                checked = judge(node, criterion, semanticEvidence);
            } catch (Exception unavailable) {
                ModelCallControl.rethrowIfStopped(unavailable);
                return EvalResult.feedback(AcceptanceFeedback.unavailable(criterion, "验收执行身份无法保持，原始证据保留"));
            }
            if (!checked.ok()) return checked;
        }
        if (proof != null && !(managedCommand == null
                ? stableFileProof(node, semanticEvidence, artifactHash, proof)
                : stableCommandProof(acceptedSnapshot, node, managedCommand, semanticEvidence, proof))) {
            // A changing file/model cannot produce a reusable verdict, or certify stale file content.
            return reject("语义验收期间输入、回执、文件或评判模型发生变化，请重新验证");
        }
        return new EvalResult(true, "", proof);
    }

    private static boolean hasCurrentFileReadObservation(TaskNode node, String evidence,
                                                         List<CommandReceipt> receipts) {
        // NodeOutputBinder constructs this envelope from the current runtime
        // transcript. Submitted model JSON stays inside claims and is never
        // recursively parsed as observations. Truncated real receipts still
        // establish that an observation happened; the judge assesses sufficiency.
        for (ExecutionEvidence.Observation observation : ExecutionEvidence.fromEnvelope(evidence).observations()) {
            if (isFileReadObservationTool(node, observation.toolName()) && observation.success()
                    && ToolStatus.SUCCESS.name().equalsIgnoreCase(observation.status())
                    && StringUtils.isNotBlank(observation.receipt())) return true;
        }
        // Direct bound actions carry an invocation identity and concrete result
        // captured by the scheduler. A successful ToolResult or receipt-looking
        // string without that identity does not establish a file observation.
        if (receipts != null) for (CommandReceipt receipt : receipts) {
            if (receipt != null && isFileReadObservationTool(node, receipt.toolName())
                    && receipt.result() != null && receipt.result().isSuccess()
                    && StringUtils.isNotBlank(receipt.result().legacyText())) return true;
        }
        return false;
    }

    private static boolean isFileReadObservationTool(TaskNode node, String toolName) {
        return StringUtils.isNotBlank(toolName) && FILE_READ_OBSERVATION_TOOLS.contains(toolName)
                && !node.blockedTools().contains(toolName);
    }

    private SemanticAcceptanceReceipts.Proof commandAcceptanceProof(StateSnapshot snapshot, TaskNode node,
                                                                   CommandReceipt receipt, String evidence) {
        if (snapshot == null || snapshot.graph() == null || snapshot.planVersion() < 1
                || snapshot.sessionId() == null || snapshot.sessionId().isBlank()
                || snapshot.executionId() == null || snapshot.executionId().isBlank()
                || node == null || !node.equals(snapshot.graph().byId(node.id()))
                || node.status() == TaskNodeStatus.OUTCOME_UNKNOWN || node.status() == TaskNodeStatus.CANCELLED
                || node.toolStatus() == ToolStatus.UNKNOWN && node.status() != TaskNodeStatus.RUNNING
                || receipt == null || receipt.result() == null || !receipt.result().isSuccess()
                || !"sandbox_exec".equals(receipt.toolName()) || llmJudge == null) return null;
        try {
            ManagedSandboxProofRef reference = receipt.sandboxProof();
            if (reference == null && receipt.result().sandboxCompletion() != null)
                reference = ManagedSandboxProofRef.from(receipt.result().sandboxCompletion());
            if (reference == null || reference.outcome() != ManagedSandboxProofRef.Outcome.SUCCESS
                    || !SandboxValidationContext.matches(reference.identity())) return null;
            var identity = reference.identity();
            if (!SandboxValidationContext.executionId(identity.tenantId(), Long.valueOf(identity.ownerId()),
                    identity.sessionId(), snapshot.executionId()).equals(identity.executionId())) return null;
            String judgeIdentity = llmJudge.acceptanceIdentity();
            if (judgeIdentity == null || judgeIdentity.isBlank()) return null;
            // A separate domain prevents file-path proofs from authorizing a
            // command. Include the whole proof selector and declared inputs so
            // changing code, provider authority or input identity invalidates reuse.
            String namespace = PlannerStateJson.MAPPER.writer()
                    .with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(Map.of("domain", "managed-command-semantic-v1",
                            "sessionId", snapshot.sessionId(), "executionId", snapshot.executionId(),
                            "planVersion", snapshot.planVersion(), "request", reference,
                            "declaredArguments", node.toolArguments()));
            return SemanticAcceptanceReceipts.proof(node, evidence, namespace, judgeIdentity);
        } catch (Exception unavailable) {
            com.miniagent.agent.core.ModelCallControl.rethrowIfStopped(unavailable);
            return null;
        }
    }

    private boolean stableCommandProof(StateSnapshot snapshot, TaskNode node, CommandReceipt receipt,
                                       String evidence, SemanticAcceptanceReceipts.Proof proof) {
        if (!checkCommandEvidence(List.of(receipt), node.doneWhen().criteria()).ok()) return false;
        String currentEvidence = managedCommandSemanticEvidence(node, receipt, snapshot);
        return evidence.equals(currentEvidence)
                && proof.equals(commandAcceptanceProof(snapshot, node, receipt, currentEvidence));
    }

    /** Preserve a single criterion verbatim; multiple command checks remain an ordered conjunction. */
    private static String commandSemanticCriterion(DoneWhen done) {
        List<String> checks = done.checks();
        if (checks.size() == 1) return checks.getFirst();
        return "以下 JSON 数组是同一冻结验收契约的全部语义条件，必须按原顺序逐项核验。"
                + "只有每一项都被完整证据证明满足，才允许 PASS；任一项未满足、证据不足或无法核验，均不得 PASS。"
                + "不得删减、改写、忽略、合并或新增条件；FAIL 必须指出具体未满足项及缺少的事实。\n"
                + PlannerStateJson.MAPPER.valueToTree(checks).toString();
    }

    private boolean stableFileProof(TaskNode node, String evidence, String artifactHash,
                                    SemanticAcceptanceReceipts.Proof proof) {
        return proof.equals(fileAcceptanceProof(node, evidence))
                && FactualEvidencePolicy.artifactIn(evidence).equals(fileContentForSemanticCheck(node.doneWhen().path(), artifactHash));
    }

    private SemanticAcceptanceReceipts.Proof fileAcceptanceProof(TaskNode node, String evidence) {
        if (node.doneWhen() == null || !node.doneWhen().isFile() || llmJudge == null) return null;
        try {
            java.nio.file.Path file = AcceptanceEvidenceFiles.resolveDeclaredFile(node.doneWhen().path());
            return file == null ? null : SemanticAcceptanceReceipts.proof(node, evidence,
                    file.toRealPath().toString(), llmJudge.acceptanceIdentity());
        } catch (Exception unavailable) {
            com.miniagent.agent.core.ModelCallControl.rethrowIfStopped(unavailable);
            return null;
        }
    }

    private EvalResult evaluateFile(TaskNode node, String evidence, String pathHint) {
        String path = StringUtils.isNotBlank(pathHint) ? pathHint.trim() : "";
        String spec = DoneWhen.FILE + ":" + path;
        TodoSemanticValidator.Result r = TodoSemanticValidator.validate(
                node.name(), spec, evidence);
        if (!r.ok()) {
            return reject(r.error());
        }
        return EvalResult.pass();
    }

    /** 落盘/出图由 capability 或冻结的 worldCheck 决定，不刮节点名。 */
    static boolean looksLikeFileDelivery(TaskNode node) {
        if (node == null) {
            return false;
        }
        DoneWhen dw = node.doneWhen();
        if (dw != null && dw.worldCheck()) {
            return true;
        }
        return DataflowNormalizer.needsFileAcceptance(node);
    }

    static boolean looksLikeAcquire(TaskNode node) {
        return node != null && CapabilityRegistry.acquires(node.capability());
    }

    /** 循环结束后验收：不看 todo 勾选，只认证据与 doneWhen。 */
    public EvalResult evaluateAfterLoop(TaskNode node, String evidence) {
        return evaluate(node, evidence, evidence);
    }

    public GraphEval evaluateGraph(Goal goal, TaskGraph graph) {
        return evaluateGraph(goal, graph, null);
    }

    public GraphEval evaluateGraph(Goal goal, TaskGraph graph, StateSnapshot acceptedSnapshot) {
        if (graph == null || graph.isEmpty()) {
            return GraphEval.fail("", "eval: empty graph");
        }
        Map<String, ArtifactSnapshot> artifacts = new LinkedHashMap<>();
        for (TaskNode n : graph.nodes()) {
            if (n.status() != TaskNodeStatus.SUCCESS) {
                return GraphEval.fail(n.id(), "eval: unfinished node " + n.id());
            }
            if (n.toolStatus() != null && n.toolStatus() != ToolStatus.SUCCESS) {
                return GraphEval.fail(n.id(), "eval: unsuccessful tool status " + n.toolStatus());
            }
            if (!NodeOutputBinder.ofNode(n).complete(n)) {
                return GraphEval.fail(n.id(), "eval: outputs 未绑定");
            }
            ArtifactSnapshot before = n.doneWhen() != null && n.doneWhen().isFile()
                    ? snapshotArtifact(n.doneWhen().path()) : null;
            if (n.doneWhen() != null && n.doneWhen().isFile() && before == null)
                return GraphEval.fail(n.id(), "eval: 无法稳定读取声明的文件产物");
            EvalResult ev;
            if (n.doneWhen() != null && n.doneWhen().isCommand()) {
                CommandReceipt receipt = recordedCommandReceipt(n);
                if (receipt == null) return GraphEval.fail(n.id(), "command_success 缺少持久化工具回执");
                receipt = new CommandReceipt(receipt.toolName(), receipt.arguments(),
                        ToolResult.success(n.output()), receipt.sandboxProof());
                ev = evaluate(n, n.output(), n.output(), true, acceptedSnapshot, List.of(receipt));
            } else {
                ev = evaluate(n, n.output(), n.output(), n.toolStatus() == ToolStatus.SUCCESS, acceptedSnapshot);
            }
            if (!ev.ok()) {
                return GraphEval.fail(n.id(), ev.reason());
            }
            if (before != null) {
                if (!before.equals(snapshotArtifact(n.doneWhen().path())))
                    return GraphEval.fail(n.id(), "eval: 文件在验收期间发生变化");
                artifacts.put(n.id(), before);
            }
        }
        if (goal == null || goal.successCriteria() == null) {
            return GraphEval.pass(artifacts);
        }
        for (String c : goal.successCriteria()) {
            if (Goal.isPlaceholderCriterion(c)) {
                continue;
            }
            if (hasMatchingJudge(graph, c) || hasMatchingCommand(graph, c)) continue;
            String path = DataflowNormalizer.pathFromName(c);
            if (path.isBlank() || !path.equals(c.trim())) {
                return GraphEval.fail("", "eval: successCriteria 无法验收 " + c);
            }
            if (!hasFileDeliverable(graph, path)) {
                return GraphEval.fail("", "eval: successCriteria 缺少产物 " + path);
            }
        }
        return GraphEval.pass(artifacts);
    }

    /** Recheck every file after slow gates and before committing graph acceptance. */
    GraphEval revalidateArtifacts(TaskGraph graph, GraphEval evaluated) {
        if (graph == null || evaluated == null || !evaluated.ok())
            return GraphEval.fail("", "eval: 缺少已通过的文件验收快照");
        int checked = 0;
        for (TaskNode node : graph.nodes()) {
            if (node.doneWhen() == null || !node.doneWhen().isFile()) continue;
            ArtifactSnapshot previous = evaluated.artifacts().get(node.id());
            if (previous == null || !previous.equals(snapshotArtifact(node.doneWhen().path())))
                return GraphEval.fail(node.id(), "eval: 文件在最终验收期间发生变化或不可读取");
            checked++;
        }
        return checked == evaluated.artifacts().size() ? GraphEval.pass()
                : GraphEval.fail("", "eval: 文件验收快照与任务图不一致");
    }

    /** Stream a bounded-to-observed-size digest; no document content is retained. */
    private ArtifactSnapshot snapshotArtifact(String declaredPath) {
        try {
            artifactCheckpoint();
            Path candidate = AcceptanceEvidenceFiles.resolveDeclaredFile(declaredPath);
            if (candidate == null) return null;
            Path real = candidate.toRealPath();
            PathGuard.assertAllowed(real, "artifact acceptance snapshot");
            BasicFileAttributes before = Files.readAttributes(real, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile()) return null;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long count = 0;
            long nextCheckpoint = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200);
            try (InputStream input = Files.newInputStream(real, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted())
                        throw new ModelCallControl.StoppedException(ExecutionControl.StopReason.CANCELLED);
                    if (System.nanoTime() - nextCheckpoint >= 0) {
                        artifactCheckpoint();
                        nextCheckpoint = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200);
                    }
                    count = Math.addExact(count, read);
                    if (count > before.size()) return null;
                    digest.update(buffer, 0, read);
                }
            }
            artifactCheckpoint();
            BasicFileAttributes after = Files.readAttributes(real, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || count != before.size() || before.size() != after.size()
                    || !Objects.equals(before.fileKey(), after.fileKey())
                    || !before.creationTime().equals(after.creationTime())
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !real.equals(candidate.toRealPath())) return null;
            PathGuard.assertAllowed(real, "artifact acceptance snapshot");
            return new ArtifactSnapshot(declaredPath, real, after.fileKey(), after.creationTime(),
                    after.lastModifiedTime(), count, HexFormat.of().formatHex(digest.digest()));
        } catch (Exception failure) {
            com.miniagent.agent.core.ModelCallControl.rethrowIfStopped(failure);
            return null;
        }
    }

    private void artifactCheckpoint() {
        if (Thread.currentThread().isInterrupted())
            throw new ModelCallControl.StoppedException(ExecutionControl.StopReason.CANCELLED);
        String session = AgentLoop.getCurrentSession();
        if (modelCallControl != null && session != null && !session.isBlank())
            modelCallControl.checkpoint(session);
    }

    /** Final mechanical fence after slow review: never reuse a command proof for changed source. */
    GraphEval revalidateCommandEvidence(TaskGraph graph) {
        if (graph == null || graph.isEmpty()) return GraphEval.fail("", "eval: empty graph");
        for (TaskNode node : graph.nodes()) {
            if (node.doneWhen() == null || !node.doneWhen().isCommand()) continue;
            if (node.status() != TaskNodeStatus.SUCCESS) {
                return GraphEval.fail(node.id(), "eval: unfinished node " + node.id());
            }
            if (node.toolStatus() != null && node.toolStatus() != ToolStatus.SUCCESS) {
                return GraphEval.fail(node.id(), "eval: unsuccessful tool status " + node.toolStatus());
            }
            CommandReceipt receipt = recordedCommandReceipt(node);
            if (receipt == null) return GraphEval.fail(node.id(), "command_success 缺少持久化工具回执");
            EvalResult checked = checkCommandEvidence(List.of(receipt), node.doneWhen().criteria());
            if (!checked.ok()) return GraphEval.fail(node.id(), checked.reason());
        }
        return GraphEval.pass();
    }

    private EvalResult checkCommandEvidence(List<CommandReceipt> receipts, String expectedCommand) {
        EvalResult checked = checkCommand(receipts, expectedCommand);
        if (!checked.ok()) return checked;
        CommandReceipt receipt = matchingCommandReceipt(receipts, expectedCommand);
        if (receipt != null && CodeValidationPolicy.isTestCommand(expectedCommand)
                && !"sandbox_exec".equals(receipt.toolName())) {
            return reject("代码测试验收必须来自 sandbox_exec；宿主 exec_command 回执未绑定当前源码快照");
        }
        if (receipt != null && "sandbox_exec".equals(receipt.toolName())
                && !verifyManagedSandboxReceipt(receipt, expectedCommand)) {
            return reject("沙箱测试缺少可复核的托管隔离完成凭据或当前源码快照已变化；请对交付版本重新运行测试");
        }
        return checked;
    }

    private static CommandReceipt recordedCommandReceipt(TaskNode node) {
        String json = node.outputBindings() == null ? null : node.outputBindings().get("__command_receipt");
        JsonNode receipt = jsonObject(json);
        if (receipt == null) return null;
        String toolName = receipt.path("tool").asText("");
        String command = receipt.path("command").asText("");
        if (StringUtils.isBlank(toolName) || StringUtils.isBlank(command)) return null;
        try {
            ManagedSandboxProofRef proof = null;
            if ("sandbox_exec".equals(toolName)) {
                String proofJson = node.outputBindings() == null ? null : node.outputBindings().get("__sandbox_proof");
                if (proofJson != null) {
                    try { proof = ManagedSandboxProofRef.fromJsonStrict(proofJson); }
                    catch (RuntimeException malformed) { return null; }
                }
            }
            return new CommandReceipt(toolName,
                    PlannerStateJson.MAPPER.writeValueAsString(java.util.Map.of("command", command)),
                    ToolResult.success(node.output()), proof);
        } catch (Exception ignored) {
            return null;
        }
    }

    static boolean hasFileDeliverable(TaskGraph graph, String path) {
        if (graph == null || StringUtils.isBlank(path)) {
            return false;
        }
        Path want = fileDeliverableIdentity(path);
        if (want == null) return false;
        for (TaskNode n : graph.nodes()) {
            DoneWhen dw = n.doneWhen();
            if (dw == null || !dw.isFile() || StringUtils.isBlank(dw.path())) {
                continue;
            }
            if (want.equals(fileDeliverableIdentity(dw.path()))) {
                return true;
            }
        }
        return false;
    }

    /** Planning may precede file creation, but a same-name file in another directory is never proof. */
    private static Path fileDeliverableIdentity(String path) {
        if (StringUtils.isBlank(path)) return null;
        try {
            String normalized = path.replace('\\', '/').trim();
            while (normalized.startsWith("./")) normalized = normalized.substring(2);
            Path declared = Path.of(normalized);
            Path candidate;
            if (declared.isAbsolute()) {
                // Acceptance reads absolute declarations literally. The writer's legacy
                // external "workspace/..." rebase cannot change the requested identity.
                candidate = declared.toAbsolutePath().normalize();
            } else {
                // Reject traversal before the writer can rebase an escaped path. Preserve
                // its workspace alias and task-specific leaf-name resolution otherwise.
                String relative = normalized.regionMatches(true, 0, "workspace/", 0, 10)
                        ? normalized.substring(10) : normalized;
                Path relativePath = Path.of(relative);
                if (declared.getRoot() != null || relativePath.getRoot() != null
                        || relative.matches("^[A-Za-z]:.*")
                        || relativePath.normalize().startsWith("..")) return null;
                candidate = BuiltinTools.resolveOutputPath(normalized);
            }
            Path root = realDeliverablePath(BuiltinTools.effectiveWorkspaceRoot());
            Path identity = realDeliverablePath(candidate);
            return identity.startsWith(root) && PathGuard.isAllowed(candidate) ? identity : null;
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    /** Resolve existing ancestors as well, so a missing leaf through a link cannot escape the workspace. */
    private static Path realDeliverablePath(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path ancestor = absolute;
        while (ancestor != null) {
            try {
                return ancestor.toRealPath().resolve(ancestor.relativize(absolute)).normalize();
            } catch (NoSuchFileException missing) {
                if (Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) throw missing;
                ancestor = ancestor.getParent();
            }
        }
        throw new NoSuchFileException(absolute.toString());
    }

    static boolean hasMatchingJudge(TaskGraph graph, String criteria) {
        if (graph == null || StringUtils.isBlank(criteria)) {
            return false;
        }
        String want = criteria.trim();
        for (TaskNode n : graph.nodes()) {
            DoneWhen dw = n.doneWhen();
            if (dw != null && dw.valid() && dw.verifies(want)) {
                return true;
            }
        }
        return false;
    }

    /** An exact command success criterion is evaluated by the graph's persisted command receipt. */
    static boolean hasMatchingCommand(TaskGraph graph, String command) {
        if (graph == null || StringUtils.isBlank(command)) return false;
        String expected = command.trim();
        return graph.nodes().stream().anyMatch(node -> node.doneWhen() != null
                && node.doneWhen().isCommand() && expected.equals(node.doneWhen().criteria().trim()));
    }

    private EvalResult judge(TaskNode node, String criteria, String evidence) {
        if (llmJudge == null) {
            return EvalResult.feedback(AcceptanceFeedback.unavailable(criteria, "llm_judge 未启用"));
        }
        if (StringUtils.isBlank(criteria)) return EvalResult.feedback(AcceptanceFeedback.invalid(criteria, "语义验收缺少冻结条件"));
        if (StringUtils.isBlank(evidence)) return EvalResult.feedback(AcceptanceFeedback.missing(criteria,
                "语义验收缺少 evidence", List.of("冻结条件对应的可核验事实证据")));
        // AcceptanceEvidenceFiles bounds file reads at 48k bytes/chars.  Keep
        // the evaluator aligned with that bound; the LLM judge performs the
        // final context-window check using the active model's real budget.
        if (evidence.length() > 48000) return EvalResult.feedback(AcceptanceFeedback.unavailable(criteria,
                "语义验收 evidence 超出完整校验范围，尚未验证；请拆分验证材料"));
        String spec = DoneWhen.JUDGE + ":" + criteria;
        TaskTodoStore.TodoItem item = new TaskTodoStore.TodoItem(
                0, node.name(), TaskTodoStore.Status.in_progress, "",
                spec, evidence, "", List.of());
        AcceptanceFeedback feedback = llmJudge.validateFeedback(item, evidence);
        if (feedback == null) return reject("llm_judge 返回空的结构化判定，尚未验证");
        return EvalResult.feedback(feedback);
    }

    /** Read the declared artifact itself; a write receipt or filename is not its semantic content. */
    private static String fileContentForSemanticCheck(String declaredPath, String expectedSha256) {
        AcceptanceEvidenceFiles.TextSnapshot snapshot = AcceptanceEvidenceFiles.readSnapshot(
                declaredPath, expectedSha256);
        // Pass content and byte-level facts from one stable authorized read. The
        // judge can now assess exact-size/encoding/BOM/newline requirements
        // without trusting an executor's prose claim or rereading a raceable file.
        return snapshot == null ? null : snapshot.toEvidenceJson();
    }

    static EvalResult checkCommand(String evidence) {
        return checkCommand(evidence, false);
    }

    static CommandReceipt matchingCommandReceipt(List<CommandReceipt> receipts, String expectedCommand) {
        if (receipts == null || StringUtils.isBlank(expectedCommand)) return null;
        for (int i = receipts.size() - 1; i >= 0; i--) {
            CommandReceipt receipt = receipts.get(i);
            if (receipt == null || !("exec_command".equals(receipt.toolName())
                    || "sandbox_exec".equals(receipt.toolName()))) continue;
            if (!normalizeCommand(expectedCommand).equals(normalizeCommand(commandArgument(receipt.arguments())))) continue;
            // The last paired attempt of this exact command supersedes earlier
            // receipts, including on failure, timeout, unknown or malformed output.
            // Never search past it for a stale successful verification.
            return receipt.result() != null && receipt.result().isSuccess()
                    && checkCommand(receipt.result().legacyText(), true).ok() ? receipt : null;
        }
        return null;
    }

    private static EvalResult checkCommand(List<CommandReceipt> receipts, String expectedCommand) {
        CommandReceipt receipt = matchingCommandReceipt(receipts, expectedCommand);
        return receipt == null
                ? EvalResult.fail(StringUtils.isBlank(expectedCommand)
                    ? "command_success 缺少预期命令 criteria"
                    : "command_success 缺少与预期命令匹配的成功 sandbox_exec/exec_command 回执")
                : checkCommand(receipt.result().legacyText(), true);
    }

    private static String commandArgument(String arguments) {
        JsonNode root = jsonObject(arguments);
        return root == null ? "" : root.path("command").asText("");
    }

    /**
     * Construct evidence only after the managed verifier accepts the same receipt.
     * Never promote the model's todo submission to an observation; refuse partial,
     * oversized, or digest-mismatched output instead of guessing its contents.
     */
    private String managedCommandSemanticEvidence(TaskNode node, CommandReceipt receipt, StateSnapshot snapshot) {
        if (node == null || node.doneWhen() == null || !node.doneWhen().isCommand()
                || receipt == null || receipt.result() == null || receipt.arguments() == null) return null;
        try {
            ManagedSandboxProofRef proof = receipt.sandboxProof();
            if (proof == null && receipt.result().sandboxCompletion() != null)
                proof = ManagedSandboxProofRef.from(receipt.result().sandboxCompletion());
            if (proof == null || proof.outcome() != ManagedSandboxProofRef.Outcome.SUCCESS) return null;
            var json = new com.fasterxml.jackson.databind.ObjectMapper()
                    .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            JsonNode args = json.readTree(receipt.arguments());
            JsonNode output = json.readTree(receipt.result().legacyText());
            String expected = node.doneWhen().criteria();
            if (args == null || !args.isObject() || !args.path("command").isTextual()
                    || expected.isBlank() || !expected.equals(args.path("command").textValue())
                    || output == null || !output.isObject() || !output.path("success").isBoolean()
                    || !output.path("success").booleanValue() || !output.path("exit_code").isIntegralNumber()
                    || output.path("exit_code").intValue() != 0 || !output.path("output").isTextual()
                    || !output.path("output_truncated").isBoolean() || output.path("output_truncated").booleanValue()
                    || !"CONFIRMED".equals(output.path("cleanup").asText())
                    || !proof.inputSha256().equals(output.path("source_snapshot_sha256").asText())
                    || !proof.outputSha256().equals(output.path("output_sha256").asText())) return null;
            byte[] bytes = output.path("output").textValue().getBytes(StandardCharsets.UTF_8);
            if (!output.path("output_bytes").isIntegralNumber() || output.path("output_bytes").longValue() != bytes.length
                    || !proof.outputSha256().equals(HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(bytes)))) return null;
            var observation = new LinkedHashMap<String, Object>();
            observation.put("toolName", "sandbox_exec");
            // The durable verifier above checks the command bytes against the
            // signed sandbox input. It does not independently compare a live
            // caller's optional candidate string; do not present that text as
            // verified evidence. The command alone is retained at graph final.
            observation.put("arguments", json.writeValueAsString(Map.of("command", expected)));
            observation.put("status", "SUCCESS");
            observation.put("receipt", receipt.result().legacyText());
            observation.put("sequence", 0);
            observation.put("batch", 0);
            observation.put("callMessageIndex", 0);
            observation.put("resultMessageIndex", 1);
            observation.put("success", true);
            observation.put("truncated", false);
            var envelope = new LinkedHashMap<String, Object>();
            envelope.put("schemaVersion", 1);
            envelope.put("kind", "EXECUTION_EVIDENCE");
            envelope.put("claims", "");
            // This is the accepted plan's criterion, not a claim that the
            // criterion came directly from the user's original request.
            boolean userBaseline = matchesExplicitUserCommand(snapshot, node, proof);
            envelope.put("commandContract", Map.of(
                    "baselineSource", "ACCEPTED_PLAN_COMMAND_SUCCESS",
                    "baselineCommand", expected,
                    "verifiedCommand", expected,
                    "comparison", "EXACT_BYTES",
                    "verification", "MANAGED_SANDBOX_PROOF",
                    "userInputProvenance", userBaseline ? "USER_MESSAGE_CODE_BLOCK" : "NOT_ESTABLISHED_BY_THIS_EVIDENCE"));
            if (userBaseline) {
                Map<String, Object> requestLabel = ExplicitSandboxInput.requestLabel(snapshot);
                if (!requestLabel.isEmpty()) envelope.put("userRequestMetadata", requestLabel);
            }
            Map<String, Object> recoveryProcess = ManagedSandboxRecoveryEvidence.verified(snapshot, node, receipt,
                    actionJournal, sandboxCoordinator, sandboxRequestFactory, managedSandboxValidationVerifier);
            List<?> observations = List.of(observation);
            if (recoveryProcess != null) {
                envelope.put("recoveryProcess", recoveryProcess);
                envelope.put("verifiedRecoveryInvocations", recoveryProcess.get("invocationObservations"));
                Object recovered = recoveryProcess.get("invocationObservations");
                if (!(recovered instanceof List<?> verified) || verified.size() != 2) return null;
                observations = verified;
                envelope.put("observationBasis", "VERIFIED_OPERATION_AND_EFFECT_JOURNAL_ORDER");
            } else {
                envelope.put("observationBasis", "CURRENT_TURN_PAIRED_ACTION_MESSAGES");
            }
            envelope.put("observations", observations);
            envelope.put("callCount", observations.size());
            envelope.put("pairedCount", observations.size());
            envelope.put("unpairedCallCount", 0);
            envelope.put("unpairedResultCount", 0);
            envelope.put("omittedObservationCount", 0);
            envelope.put("complete", true);
            String encoded = json.writeValueAsString(envelope);
            return encoded.length() <= LlmJudgeTodoValidator.MAX_EVIDENCE_CHARS
                    && encoded.getBytes(StandardCharsets.UTF_8).length <= LlmJudgeTodoValidator.MAX_EVIDENCE_CHARS
                    ? encoded : null;
        } catch (Exception malformed) {
            return null;
        }
    }

    /** The planner owns this metadata; never infer user provenance from a model criterion or a matching command alone. */
    static boolean matchesExplicitUserCommand(StateSnapshot snapshot, TaskNode node, ManagedSandboxProofRef proof) {
        if (snapshot == null || node == null || proof == null || snapshot.graph() == null
                || snapshot.executionId() == null || snapshot.executionId().isBlank()
                || !node.equals(snapshot.graph().byId(node.id())) || !"compute".equals(node.capability())) return false;
        try {
            var identity = proof.identity();
            if (!SandboxValidationContext.matches(identity)
                    || !SandboxValidationContext.executionId(identity.tenantId(),
                            Long.valueOf(identity.ownerId()), identity.sessionId(), snapshot.executionId())
                            .equals(identity.executionId())) return false;
            Object raw = snapshot.execution().get(ExplicitSandboxInput.STATE_KEY);
            if (!(raw instanceof Map<?, ?> input) || !Objects.equals(input.get("schemaVersion"), 1)
                    || !Objects.equals(input.get("planVersion"), 1)
                    || !(input.get("nodeId") instanceof String initialNode) || initialNode.isBlank()
                    || !(input.get("command") instanceof String command) || command.isBlank()
                    || !(input.get("candidate") instanceof String initialCandidate) || initialCandidate.isBlank()
                    || !command.equals(node.doneWhen().criteria())) return false;
            if (snapshot.planVersion() == 1) return initialNode.equals(node.id())
                    && command.equals(node.toolArguments().get("command"))
                    && initialCandidate.equals(node.toolArguments().get("candidate"));
            Object guards = snapshot.execution().get(RecoveryExecutionGuard.STATE_KEY);
            if (!(guards instanceof Map<?, ?> map)
                    || !(map.get(snapshot.planVersion() + ":" + node.id()) instanceof Map<?, ?> guard)
                    || !snapshot.executionId().equals(guard.get("executionId"))
                    || !(guard.get("targetPlanVersion") instanceof Number targetVersion)
                    || targetVersion.longValue() != snapshot.planVersion()
                    || !(guard.get("sourcePlanVersion") instanceof Number sourceVersion)
                    || sourceVersion.longValue() < 1 || sourceVersion.longValue() + 1 != targetVersion.longValue()
                    || !(guard.get("sourceNodeIds") instanceof List<?> sourceIds)
                    || sourceIds.isEmpty() || sourceIds.size() > 8 || !sourceIds.contains(initialNode)
                    || sourceIds.stream().anyMatch(id -> !(id instanceof String text) || text.isBlank())
                    || new java.util.HashSet<>(sourceIds).size() != sourceIds.size()
                    || !(guard.get("sourceEffects") instanceof List<?> effects)
                    || effects.size() != sourceIds.size()) return false;
            var effectNodeIds = new java.util.HashSet<String>();
            for (Object effect : effects) {
                if (!(effect instanceof Map<?, ?> source) || !(source.get("nodeId") instanceof String sourceNode)
                        || !sourceIds.contains(sourceNode) || !effectNodeIds.add(sourceNode)
                        || !"sandbox_exec".equals(source.get("tool"))
                        || !("FAILED".equals(source.get("status")) || "SUCCESS".equals(source.get("status")))) return false;
            }
            if (!effectNodeIds.equals(new java.util.HashSet<>(sourceIds))) return false;
            return snapshot.graph().nodes().stream().filter(other -> other != null
                    && "compute".equals(other.capability()) && other.doneWhen() != null
                    && other.doneWhen().isCommand() && command.equals(other.doneWhen().criteria())).count() == 1;
        } catch (RuntimeException invalid) { return false; }
    }

    private static String normalizeCommand(String command) {
        return command == null ? "" : command.replace("\r\n", "\n").trim();
    }

    /** Only the managed verifier can turn a proof selector into current acceptance evidence. */
    private boolean verifyManagedSandboxReceipt(CommandReceipt receipt, String expectedCommand) {
        if (receipt == null || receipt.result() == null || managedSandboxValidationVerifier == null) return false;
        ManagedSandboxProofRef reference = receipt.sandboxProof();
        if (reference == null && receipt.result().sandboxCompletion() != null) {
            try { reference = ManagedSandboxProofRef.from(receipt.result().sandboxCompletion()); }
            catch (RuntimeException invalid) { return false; }
        }
        if (reference == null || reference.outcome() != ManagedSandboxProofRef.Outcome.SUCCESS
                || !SandboxValidationContext.matches(reference.identity())) return false;
        try { return managedSandboxValidationVerifier.verify(reference, expectedCommand); }
        catch (RuntimeException unavailable) { return false; }
    }

    /** Returns an internal selector only from an unforgeable managed completion capability. */
    public static String managedSandboxProofJson(ToolResult result) {
        if (result == null || result.sandboxCompletion() == null) return null;
        try { return ManagedSandboxProofRef.from(result.sandboxCompletion()).toJson(); }
        catch (RuntimeException invalid) { return null; }
    }

    private static EvalResult checkCommand(String evidence, boolean structuredSuccess) {
        if (StringUtils.isBlank(evidence))
            return EvalResult.fail("command_success 缺少 evidence");
        if (!structuredSuccess && looksLikeToolError(evidence))
            return EvalResult.fail("command_success 命令失败");
        Integer code = exitCode(evidence);
        if (code == null)
            return EvalResult.fail("command_success 缺少 exit_code");
        if (code != 0 && !CommandSemantics.isToleratedExitText(evidence))
            return EvalResult.fail("command_success 退出码 " + code);
        return EvalResult.pass();
    }

    static EvalResult checkValidation(String evidence) {
        return checkValidation(evidence, false);
    }

    private static EvalResult checkValidation(String evidence, boolean structuredSuccess) {
        if (StringUtils.isBlank(evidence)) {
            return EvalResult.fail("validation_passed 缺少 evidence");
        }
        if (!structuredSuccess && looksLikeToolError(evidence)) {
            return EvalResult.fail("validation_passed 命令失败");
        }
        Integer code = exitCode(evidence);
        if (code != null) {
            if (code != 0 && !CommandSemantics.isToleratedExitText(evidence)) {
                return EvalResult.fail("validation_passed 退出码 " + code);
            }
            return EvalResult.pass();
        }
        JsonNode root = jsonObject(evidence);
        if (root != null && root.path("success").isBoolean() && root.path("success").asBoolean()) {
            return EvalResult.pass();
        }
        return EvalResult.fail("validation_passed 证据无法证明校验通过");
    }

    private EvalResult reject(String reason) {
        metrics.evalReject();
        return EvalResult.fail(reason);
    }

    static boolean looksLikeToolError(String s) {
        if (s == null || s.isBlank()) {
            return false;
        }
        String text = s.trim();
        JsonNode root = jsonObject(text);
        if (root != null) {
            String status = root.path("status").asText("");
            if ("failed".equalsIgnoreCase(status) || "failure".equalsIgnoreCase(status)
                    || "error".equalsIgnoreCase(status)) {
                return true;
            }
            JsonNode code = root.get("exit_code");
            if (code != null && code.canConvertToInt() && code.asInt() != 0) {
                return true;
            }
        }
        Integer code = exitCode(text);
        if (code != null && code != 0 && !CommandSemantics.isToleratedExitText(text)) {
            return true;
        }
        // Shared legacy protocol reads only top-level execution fields or known
        // error-response prefixes. Nested data and command stdout are ordinary content.
        return !ToolResult.fromLegacy(text).isSuccess()
                || text.startsWith("未知工具")
                || text.regionMatches(true, 0, "tool execution error:", 0, "tool execution error:".length());
    }

    private static Integer exitCode(String evidence) {
        if (StringUtils.isBlank(evidence)) {
            return null;
        }
        JsonNode root = jsonObject(evidence);
        if (root != null) {
            JsonNode code = root.get("exit_code");
            return code != null && code.canConvertToInt() ? code.asInt() : null;
        }
        Matcher matcher = EXIT_CODE.matcher(evidence);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Integer.valueOf(matcher.group(1));
        } catch (NumberFormatException invalid) {
            return Integer.MIN_VALUE;
        }
    }

    private static JsonNode jsonObject(String text) {
        try {
            JsonNode root = PlannerStateJson.MAPPER.readTree(text);
            return root != null && root.isObject() ? root : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    static boolean isHollowEvidence(String s) {
        if (StringUtils.isBlank(s)) {
            return true;
        }
        String t = s.trim();
        return t.equals(AgentLoop.STEP_SEGMENT_DONE)
                || t.equals("本步已完成")
                || t.startsWith("已按规划图推进任务");
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
