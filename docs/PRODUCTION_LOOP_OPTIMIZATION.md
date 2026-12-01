# 生产闭环优化进度

> **最新真实模型端到端验收（2026-12-01）：通过。** `.verify/_wasmtime-acceptance/live-xDEFGQ/report.json` 验证了真实失败 → 错误诊断 → candidate 修复 → 重规划 → 原 command 重试 → 独立结果验收 → `DONE/SUCCESS`。验收脚本收尾会先停止新付费请求、等待在途请求完成用量结算，再关闭应用并重新计算总 verdict，避免后台记忆请求造成假 PASS。全量定向 Java 回归 **228 项通过**，Node 验收脚本 **23 项通过**。范围仍是 Windows 本机 Wasmtime/Python WASI；生产发布门禁保持关闭。

> **2026-12-01 候选绑定修复：** 最新真实调用中，被拒候选仅比已接受恢复图少末尾 LF；后一次完全一致的调用已成功。现对已校验的 compute 恢复节点直接派发冻结参数，不再要求模型重复生成；派发仍经工具管线、恢复守卫及签名回执验证，Hook 不得改写该绑定请求。裁判格式错误增加固定诊断码与使用同一冻结证据的有界重评。针对性离线回归 91 项通过，日志 `.verify/20261201-frozen-recovery-judge-tests-r2.log`；本次未调用真实模型，不能据此宣称生产闭环通过。

> **2026-12-01 分项复测：** 最新真实报告 `.verify/_wasmtime-acceptance/live-EXdN1j/report.json` 为 FAIL / WAITING。真实执行已观察到失败、恢复重规划和修复后重新执行成功，但裁判回复格式无效，重评触及 12 次请求上限；旧日志截断了原始回复，无法确定该次缺少哪一个字段。报告还提示 `SANDBOX_RECEIPT_INVALID`，最终闭环未通过。恢复、验收、动作日志离线测试分别为 20、23、14 项通过。本轮记录 78,796 tokens，美元费用未验证。

> **此前真实验收（2026-12-01）：未通过。** `.verify/_wasmtime-acceptance/live-iTgdZA/report.json` 为 `FAIL`，任务 `WAITING / RECOVERY_ANALYSIS_BLOCKED`：本机首次沙箱执行产生真实断言失败，恢复分析模型调用报 `InternalServerException`，尚未重规划或重新执行；当前信息不足以判定是服务方还是网络原因。最近定向 Java 测试 110 项通过、2 项跳过，Node 验收脚本测试 15 项通过，不构成生产闭环通过。Windows worker 仍以应用操作系统用户运行；macOS、Linux 和鸿蒙尚未完成实机执行验收，`prod` 门禁保持关闭。动作日志两组历史分别读取并复核，非原子快照，仍有并发窗口。

补充：计量代理已修复未收到可靠用量时未阻断后续请求的问题，Node 离线测试现为 17 项通过；历史报告不能证明失败请求的用量完整，修复后已运行上方记录的有界实测。

> **当前执行方案（2026-12-01）：** 用户已选择 **本机 Wasmtime + WASI** 作为智能体执行架构，不依赖 Docker、Guest OS 或远程 Linux runner。`sandbox_exec` 当前接入 `wasi-python-inline-v1`：`command` 是固定验收程序，可选 `candidate` 是可修正实现；DAG 重规划保留原验收程序，只改候选输入。CAS 与签名回执绑定两段源码，省略 `candidate` 仍支持旧式直接内联执行。独立 worker 不挂载宿主工作区。能力、安装方式、资源语义与剩余门槛以 [Wasmtime 执行方案](WASMTIME_EXECUTION.md) 为准。下文 VM/helper/guest 与旧 shell profile 的批次记录是迁移前历史，不代表当前选型或当前启动步骤。

先前报告 `.verify/_wasmtime-acceptance/live-labC7P/report.json` 同样为 **FAIL**：初始候选触发真实断言失败后，模型保留固定 `command`、修正 `candidate`，系统重规划并实际再次执行，第二次输出 `[1,0,-2,7,-120]`；但任务最终状态为 `WAITING`。该轮验收模型回复缺少必填 `schemaVersion`，严格解析未通过。旧验收脚本将合法 `todo` 记账误报，并混合了独立结果和最终答复诊断；现已分别检查。测试代码提供修正输入不能作为模型自主闭环证据。已有数据客户端测试与应用 smoke 也不替代任务多进程故障恢复、旧 worker fencing 或生产部署验收。`WasmtimeSandboxConfiguration` 仍拒绝 `prod` 启动；证据汇总见 [Wasmtime 执行方案](WASMTIME_EXECUTION.md#当前验证与剩余生产门槛)。

验证器重规划基于未见过的验证错误签名继续有界尝试，重复签名仍停止，每个候选都须通过完整校验。初始规划的瞬时格式错误可保留上一版真实图和校验报告，在既有预算内继续修正，坏图不能调度。运行时交付/命令/恢复策略从语义约束文本中分离为带来源标记的结构字段；WASI 纯计算使用 `compute` 工具面，执行工具为 `sandbox_exec` 并允许受控 `todo` 记账，与修改工作区代码的 `code` capability 分开。最近定向 Java 回归和应用打包见 `.verify/20261201-journal-receipt-recovery-build.log`；Node 验收脚本见 `.verify/20261201-wasi-acceptance-final-node.log`。真实模型报告中的源码、产物摘要限定了证据范围，生产门禁保持关闭。

生产目标保持 Windows、macOS、Linux 各自在本机运行隔离执行器，实施方式已收敛为 Wasmtime/WASI。候选与验收程序仍处于同一 WASI/Python 信任域，业务验收需要宿主独立预期值或隐藏检查。当前内联 Python profile 不提供 Java/Node 项目工具链或工作区测试能力，候选拆分不能解除项目代码测试门禁。后续实际报告由对应源码、平台、运行时摘要及独立预期结果共同限定范围。

## 已落地的第一批增量

- `LocalProcessSandboxProvider` 提供本机 VM 控制器的传输适配：固定绝对路径和 SHA-256 身份，无 shell 拼接，固定工作目录，清空继承环境，有界请求、响应和控制超时。控制请求一旦可能派发，传输丢失保留 UNKNOWN；终止控制器不代表虚拟机已停止。helper 的终态仍须经过 provider registry 的签名、请求绑定及平台验收证据检查。
- V58 与 `DbActionJournal` 为 prepared 文件操作增加持久目标占用，目标身份独立于工具名、任务和执行编号。前置观测与占用同事务提交；只有精确匹配的活动占用、成对权威 APPLIED 观测及双成功终态才能在同一事务释放。未知结果、缺少后置观测或提交失败不自动释放，重启和经过时间也不构成释放依据。
- V58 保守回填旧观测。重复或不确定目标保持隔离；无法可靠解析旧目标时设置全局隔离记录和 guard，拒绝所有新 prepared 文件写入。发布迁移前必须停止旧版本 writer，不能让不理解 V58 的旧实例继续执行。
- `FileTargetClaimMetrics` 输出活动/隔离占用数量、全局阻断、存储可用性和观测年龄。查询失败输出未知计数及不可用状态。指标不包含 owner、session、路径或动作编号。Prometheus 规则见 `scripts/monitoring/miniagent-execution.rules.yml`；仍需部署到实际监控系统并验证通知链。
- 自主验收文档删除了当前 CLI 已不接受的历史模型/Docker 参数，明确 live 入口仍为 NOT_RUN，不能用诊断命令获得发布资格。
- helper 进程已经启动后，未签名的 `REJECTED_BEFORE_DISPATCH` JSON 现在按 `UNKNOWN_AFTER_DISPATCH` 处理；只有 adapter 在启动 helper 前的固定身份/路径检查才能返回安全拒绝，避免把普通控制进程响应当成可重试证明。

这些增量没有解除 `prod` readiness 的安全阻断，没有恢复 Docker 任务沙箱，也没有把 fixture 或传输测试标为平台隔离通过。

## 2026-12-01 托管执行接线增量

- `sandbox_exec` 已切换到 `ManagedSandboxExecutionCoordinator` 路径。缺少本机 VM registry、持久账本、输入/输出 CAS 或可信 planner 动作身份时，入口在宿主派发前拒绝；不会回退到 `ContainerSandboxExecutor` 或宿主 shell。
- `ManagedSandboxRequestFactory` 从认证租户、用户、会话和当前规范工作区构造请求。命令只作为不超过 64 KiB 的 UTF-8 脚本进入 owner-scoped CAS，provider 只接收固定 `offline-shell-script-v1` profile 与工作区相对脚本引用；输入快照限制 64 MiB/1024 文件。Linux 原生描述符读取拒绝链接、硬链接、特殊文件、跨 mount 与目录或文件身份变化；常见敏感名称及构建目录被排除，名称过滤不保证发现任意文件内容中的秘密。
- 成功凭据与非零退出凭据均为协调器私有 capability。完成前必须重新读取并核对签名回执、输出字节摘要、清理状态和当前输入快照；文本/HMAC/模型回执不能铸造验收证明。持久任务图只保存严格编码的 proof selector，恢复时重新查询原操作，禁止重复派发。
- MySQL V59 账本增加并发 reserve、独立事务 dispatch intent、UNKNOWN/取消禁止重派及信任绑定冲突验收；现有数据集成脚本会自动发现这些测试。

本增量仍不解除 `prod` readiness：输入快照已由 Java 路径读取改为 Linux 原生 `openat/statx/read`，以同一文件描述符校验 inode、ctime、mtime、nlink、mount 和摘要，并在整次快照末尾复核目录与路径绑定。Windows/macOS 未实现同等安全句柄后端，创建快照时拒绝。尚无真实三平台 VM helper、guest appliance、输出 CAS 发布部署或生产平台签名证据。定向 fixture 证明协调器和失败关闭语义，不证明三平台隔离或真实任务执行。

- AgentLoop 到 PlanningLoop 的实际 `ToolResult` 通过不可序列化的运行时回执列表传递；调用 ID、名称、参数和可见输出精确配对后才保留 opaque capability。重复、缺失、错序或歧义命令对使整组投影拒收，防止新失败被旧成功覆盖。Ed25519 集成 fixture 验证协调器签名、规划节点验收和最终持久 selector 复查；源码或输出变化不再通过，也不会重派原操作。
- 当前 UNKNOWN 恢复存在本地实现缺口：持久沙箱协调器能观察原操作，但主工具管线与规划节点的隔离屏障会阻止该路径再次进入；文件/动作账本没有精确关联原沙箱 operation 的持久 join 和原子终态解除接口。因此不能声称丢回执后已能自动恢复。必须先实现可信绑定与只观察恢复，保持隔离，不允许模型提供 operation ID 或直接清除 UNKNOWN。

## 2026-12-01 第二批增量

- `undo_last_file_change` 改走 prepared-effect：直接 registry 执行拒绝；撤销计划由 ledger 创建并绑定认证会话、精确历史记录、目标、预期摘要和 postcondition，一次消费，无法由工具参数构造。恢复已有文件和删除本次新建文件共用前置提交/派发/后置观测通道。
- 撤销出现未知后置观测时保留进程内目标 fence 和历史；过期清理不能移除该 fence 所保留的容量账目。读取本身受 8 MiB 上限约束。此 fence 仍仅为进程内、按规范路径协调；不会替代 V58 的持久占用或物理文件 fencing。进程内撤销历史的 finalizer 先于持久 journal 终态提交；后者失败仍保留数据库目标占用，但不能声称撤销历史与数据库已同事务收口。严格模式仍拒绝撤销，Windows/macOS 没有权威本机文件观测时也拒绝准备撤销。
- Linux descriptor observer 要求 `statx` 提供链接计数，并拒绝链接数不为 1 的文件；哈希期间链接数变化也不能产生权威观测。新增真实 Linux hardlink 用例在 Windows 上是 skipped，模拟竞态测试不能替代 Linux 主机验收。
- 沙箱启动先校验所有 mode，未知、null 和已退役 Docker 模式不会被误报成正常 disabled；disabled 不接触运行后端。健康状态要求成功探针未过期，默认 120 秒；时间缺失、未来时间、过期或清理未知均不会宣称执行可用。
- 机械验收修复 Node 24 摘要解析：旧脚本会把人类可读测试摘要解析为 0 个并仍输出 PASS。现在兼容 TAP/当前摘要，要求非空完整结果、无失败/跳过和已退出的子进程；最新报告 26/26，`releaseEligible=false`，没有真实模型请求。
- 记忆索引 outbox 测试消除 H2 微秒舍入与 Windows 时间采样的竞态：重建事件仍必须为 DELETE，投递验证明确使用已到期事件，并在删除调用后断言 DONE。没有改动生产 claim 条件或调度逻辑。

## 2026-12-01 第三批增量

- `write_document`、`write_docx`、`write_xlsx`、`edit_document` 均改走 prepared-effect，旧可落盘 `handle()` 已移除。Word、HTML、Excel、PPT 和文本先在内存中生成受预算约束的冻结 bytes；编辑只接收准备时捕获的源 bytes。派发不重新渲染，只发布该快照。父目录必须预先存在，目标或目录身份、内容、用户及会话在准备/派发时重查；读状态未知不当作目标不存在。Java pathname publisher 仍有检查到 rename 的竞态，严格模式继续在渲染前拒绝，不能作为 native writer 验收。
- 同一工具时间预算现在覆盖准备、前置观测、持久提交和实际派发；审批、暂停检查及资源锁等待使用各自边界。超时/取消后的晚到准备不能再进入前置提交或派发；前置持久化可能开始时保留 RUNNING 与目标占用，不授予自动重试。XML/HTML/Word 的主要遍历和序列化循环检查 deadline 与取消；未退出的 worker 继续持有执行资源锁。
- `render_diagram` 纳入同一 prepared 发布路径，删除宿主 `npx`、子进程、临时 `.mmd` 及自动建目录。当前只接受内联静态 SVG（默认 `diagram.svg`），拒绝 Mermaid、PNG 和 source 文件路径。静态 profile 禁止 DTD、脚本、外部引用、动画、`use` 及复杂资源展开；仅允许无引用链的终端渐变，检查元素/深度、尺寸与面积预算。它没有恢复隔离渲染能力；Mermaid/位图须等待可信后端接入。
- 撤销的进程内历史/fence 不再在 registry 观测完成时提前清理。配对观测与一次性 registry completion handle 由 worker 作为一个结果发布，只有主管线成功保存双成功终态后才确认结清；数据库失败、非权威观测和超时后晚到结果均不确认。结清失败保留本地隔离并返回 UNKNOWN，不把已成功提交的终态改写成持久化失败。该 handle 是进程内协调能力，仍不是独立持久证明，也不使内存与数据库成为同一事务。

## 2026-12-01 第四批增量

- 浏览器截图改为内存 `ScreenshotArtifact`，旧路径截图入口失败关闭；截图最终 PNG 走 prepared publication，并恢复 `tool_images`/页面 URL 回执。正文抽取删除图片下载、元素截图、`images/` 目录和 `notes.md` 镜像写入，只发布一个 Markdown 文件，回执保留 `source_page_metadata`、缩略图来源和页面 URL。
- 浏览器产物准备前验证认证用户、租户、会话、工作区和 deadline；真正调用浏览器 actor 前进入外部准备边界。超时、取消、provider 异常或晚到结果保持 UNKNOWN，不能因为文件后置观测 APPLIED 就释放整个动作占用或自动重试。当前真实主管线对已开始外部准备的截图/正文抽取一律保留 UNKNOWN，且未知回执不交付 registry 成功结果中的媒体字段；并非端到端截图/抽取功能已验收。多章导航仍属于浏览器副作用，尚无独立权威动作回执；生产发布继续关闭。
- `skill_manage` 的 create/edit/patch/delete 改为不可配置的默认拒绝 publisher；SkillStore CRUD 仅保留同包兼容测试入口，skill list/view 只读可用。技能根授权、目录创建/树删除和审计的统一 prepared 模型仍缺，不允许通过配置开关放行。
- 图片、歌曲和上传提取侧车需要显式 `ControlledMediaPublisher`；生成入口在 publisher 或用户/租户缺失时于付费/网络请求前拒绝，发布异常或回执目标不匹配时保持 UNKNOWN，不自动切换第二个付费后端。默认没有生产 publisher，不能靠实现一个返回 URL 的普通 bean 获得生产资格，仍需独立可信派发、持久账本和后置观测。对话图片兼容路径限制 16 项、单项 16 MiB、总量 32 MiB，全部解码验证后才建目录；上传复制通过 `readNBytes(MAX+1)` 冻结有界源并检查前后版本。失败抛显式存储异常，避免部分写入返回空列表。它们仍为 Java pathname 兼容实现，不声称 prepared/native writer。
- `exec_command` 不再因超长输出自动在工作区创建 `_tool-output` 日志；只返回有界尾部并标明截断，避免命令结果携带未声明文件副作用。

## 2026-12-01 第五批增量

- 普通文本 `write_file`/`edit_file` 在准备时固定已存在的父目录链，拒绝不存在、symlink/junction 或非规范目录；在前置观测之后、派发之前及临时内容写完后复核目录身份和原文件状态。统一使用 `writeExistingParent`，不再隐式创建父目录。它仍是 Java pathname compatibility 保护，严格模式不因此开放。
- 上传文档提取要求正数 owner、规范上传根及逐段非链接目录，使用配置预算与 32 MiB 硬上限中较小者执行 `readNBytes(limit+1)`。读取前后及解析完成后复核文件和目录身份、大小与版本；源替换、owner 不匹配、非法引用及超大文件拒绝进入正文。缺少受控 sidecar publisher 时不再把未发布全文描述成可用的 `read_file` 产物。
- 会话图片使用唯一 UUID 批次前缀与不可覆盖发布；第二项冲突不会覆盖已有文件或返回空列表伪装成功。已发布证据保留，异常明确为批次 UNKNOWN，禁止自动重试；没有猜测式清理或宣称多文件事务已完成。
- 本批全仓验证 **1,111（1,041 passed、70 skipped）**、0 failures/errors，见 `.verify/20261201-batch5-verify-r1.log`；新增三类定向合约为 **20（19 passed、1 skipped）**，`.verify/20261201-targeted-boundaries-r1.log`。Windows 上跳过普通文件 symlink 测试，实际 junction 用例已执行。
- 本批 JAR 隔离启动 **13/13、0 模型请求**，`.verify/isolated-startup-zzjjfh/report.json`，SHA-256 `677cc9a82bf7dfab57805b1fbe15ea628bc47461d5862bd17b5223d48e6feefa`。本批 JAR 对应第五批源码，不代表后续第六批变更已打包验收。

## 2026-12-01 第六批增量

- 多模态音视频入口只接受正数 userId 的 `uploads/{userId}` 文件；删除整个 conversation 根均可读以及 null user 回退解析的权限。逐段校验真实路径、目录和普通文件身份，音视频发送模型采用配置预算与 32 MiB 硬上限中的较小者执行有界读取，读取前后复核。普通附件引用只核验 owner 与路径，不因音视频模型读取上限而错误拒绝大文件。
- 音视频复制先验证整批输入，缺少会话、非法路径或复制结果未知时抛显式 `MEDIA_COPY_OUTCOME_UNKNOWN`，不再吞异常返回部分列表。`MediaStorage` 复制目标改用完整 UUID 与不可覆盖发布；仍缺批次持久事务及统一效果账本，不能据此自动重试部分成功的请求。
- Multipart 上传只读取原始流一次，在既有 owner 目录下形成有界 staging，核验真实字节数与 SHA-256；类型检查、病毒扫描和最终发布均对同一冻结版本进行。扫描流不能超过冻结大小，发布时重算摘要并核验 staging 及父目录。上传使用完整 UUID 和不可覆盖发布；byte[] 文本在归一 UTF-8 后再次验预算并扫描最终字节。元数据存储失败保留已发布文件，返回 UNKNOWN 供核验。
- 上传目录只允许预先存在的规范根与单层 owner 目录，父目录身份变化拒绝发布。Java pathname 检查、临时文件清理及 Windows 缺失 `fileKey` 时的创建时间比较仍是 compatibility 行为，不能证明无竞态或旧 worker fencing；安全句柄 writer 与持久上传 saga 尚缺，生产 gate 不因此开放。
- 两类 app 定向测试为 **15（14 passed、1 skipped）**，0 failures/errors，`.verify/20261201-app-boundaries-r2.log`；第一轮因 Windows Java 缺少 `fileKey` 导致普通文件拒绝与 staging 保留，失败日志 `.verify/20261201-app-boundaries-r1.log` 不计通过。全仓、数据集成及最终 JAR 证据以本轮完成后的记录为准。

## 2026-12-01 第七批增量

修复了不确定发布的两条错误路径：`extractAndWriteSidecar` 对同一调用只选择一个 publisher 分支，写后丢回执不会触发第二次发布；`writeNewExistingParent` 目标名建立后若临时清理失败会抛出明确 `PublicationOutcomeUnknownException`，上传入口保留 UNKNOWN，不把可见目标当作未写入。新增失败注入验证目标 bytes 保留且重放不能覆盖。

本批四类定向合约 **31（29 passed、2 skipped）**，0 failures/errors，日志 `.verify/20261201-final-boundaries-r1.log`。上传文档普通文件 symlink 与上传服务的 Unix symlink 场景在 Windows 上 skipped；实际目录 junction 用例另已运行通过。全仓及当前源码绑定的最终证据见下文，旧批次只作为历史证据。

## 尚可在本地继续实现的工作

1. 为浏览器多章导航建立独立动作 receipt、取消/清理和权威回执，再与 Markdown prepared publication 关联；当前只能保守保留 UNKNOWN。技能变更仍缺 prepared publisher；对话图片/上传复制仍缺持久效果账本。
2. 将媒体/上传/Skill 与文件文档统一接入 prepared 能力和持久效果账本；已纳入 prepared 的文档、静态 SVG、截图、正文抽取与普通文本写入仍使用 Java pathname compatibility publisher，缺少 native handle writer、物理目标隔离和跨进程旧 worker fencing。
3. 完成 Windows/macOS/Linux 各自本机的安全句柄快照与发布器、guest 控制面、内容寻址输入/输出、可信 registry 与凭据签发；托管协调器及 `sandbox_exec` 已接线，但尚无可通过真实 VM 运行的三平台 guest/helper 与生产安装材料。Windows/macOS 无权威快照后端时入口按设计拒绝。
4. 已有本机双应用进程 smoke 验证共用 MySQL/Redis 后端的用户、会话、注销以及强杀和重启恢复；它不覆盖任务 claim 和 VM worker fencing。继续为任务执行与旧 worker 建立多进程故障注入、清理证明和隔离恢复工具。撤销历史仍需迁移到持久存储并解决数据库成功与本地/跨重启确认之间的恢复窗口；现有撤销与数据库 claim 并未统一在一个物理事务中。
5. 现有 `scripts/agent-eval/run-eval.mjs` 与内置 `miniagent-adapter.mjs` 提供真实模型隔离任务 runner（当前仅支持 UI artifact 样例）；继续完善恢复/重规划质量指标与成本证据。当前环境缺少专用端点、密钥和预算，本轮没有真实模型请求。机械 fixture 与启动 smoke 不计为真实模型验收。生产发布扫描、真实备份恢复与可信报告签名也仍待完成。

## 依赖目标平台或真实部署的验收

1. 在目标 Windows、macOS、Linux 主机/虚拟机上验收实际 VM backend、guest 镜像、资源隔离、网络策略、逃逸抵抗、取消、宿主崩溃和权威清理；当前 Windows 桌面环境及 transport 单测不能证明三平台执行隔离。
2. 在专用真实模型端点与获授权的冻结业务样本上运行 live eval，提供独立计量与人工盲评；无专用 endpoint/密钥/预算/样本时不发起付费请求，离线 fixture 不计生产模型验收。
3. 用至少两个独立应用进程连接 MySQL/Redis 实际部署，执行进程被杀、数据库断连、重启恢复、晚到 worker、迁移升级与回滚演练。当前 35 项报告证明真实隔离容器中的数据客户端契约，不是应用副本故障验收。
4. 在真实监控和通知渠道验证告警端到端送达、值守响应与恢复时限；用实际备份执行恢复和回滚。fixture、规则解析和合成 JSON 归档只能证明本地脚本契约，不能替代生产运行。
5. 对签名信任根、发布扫描器、生产 provider 凭据与升级恢复进行独立授权与验收，随后解除门禁前还须满足所有实现项并重新运行源码/产物绑定测试。

## 隔离目标处置

发现 `MiniAgentFileTargetQuarantined` 或全局阻断后，保留占用和动作回执，停止对应目标的新写入并检查旧 worker 是否仍存活。核对原始执行身份、前后观测和实际目标状态。当前没有接入可证明 worker 已退出的安全解除接口；不得用删除记录、重置租约、清理 Flyway 历史或等待超时的方式绕过隔离。

存储不可用时，计数为 NaN；先恢复连接并取得新的成功观测。部署方还应为缺失指标、抓取失败和应用不可用配置独立告警。规则文件通过本地契约校验不代表真实告警已送达。

## 验证证据

当前托管接线验证（2026-12-01，Asia/Shanghai）：

- 规划器/回执链定向 **48/48、0 skipped**，`.verify/20261201-managed-receipt-targeted-r1.log`。
- 托管接线全仓 `mvnw verify`：common **26**、tools **420（34 skipped）**、planner **388（3 skipped）**、app **278（39 skipped）**、account **123（5 skipped）**，合计 **1,235（1,154 passed、81 skipped）**，0 failures/errors；`.verify/20261201-managed-final-verify-r1.log`。跳过的平台/数据集成项不计验收通过。
- 当前 App JAR 隔离启动 **13/13、0 模型请求**，`.verify/isolated-startup-SgGVNM/report.json`；JAR SHA-256 `9728494118b5abbf372c1fd84cae5218ece3d88130618999c9c46d91b11c04ce`。
- 双应用进程验收首轮 `.verify/_data-integration/d2f7414a-0655-4b48-9416-42ea09ec7907`：38 项数据客户端测试执行通过，但应用启动退出，**整轮 FAIL**；两个应用进程已退出，MySQL/Redis 临时容器均 REMOVED。失败报告不能由独立 verifier 改写为 PASS，需修复后全新运行。

第七批历史证据（仅绑定当时源码）如下：

- 第七批全仓 `mvnw verify`：common **26**、tools **357（27 skipped）**、planner **373（3 skipped）**、app **249（36 skipped）**、account **123（5 skipped）**，合计 **1,128（1,057 passed、71 skipped）**，0 failures/errors；`.verify/20261201-batch7-verify-r1.log`。
- 第七批离线 Node 回归 **236/236**（`.verify/20261201-batch7-offline-r1.log`）；机械自主验收为 fixture，报告 `.verify/_autonomous-batch7-20261201/mechanical-spcLlZ/report.json`，`releaseEligible=false`，没有真实模型请求。
- 第七批最终 App JAR 隔离启动 **13/13、0 模型请求**，`.verify/isolated-startup-STMm0n/report.json`；JAR SHA-256 为 `5ac0decec2681a53ffd8d147c3325ab55177aac43df8424ff388cf2c4afe2db1`。
- 第七批 MySQL/Redis 当前源码重验 **35/35**，报告目录 `.verify/_data-integration/ff6e0a8c-2aae-4306-bab7-5d402d8bda50`，独立 verifier `.verify/20261201-batch7-data-verifier-r1.log` PASS，MySQL/Redis 临时容器均 REMOVED。

第四批历史证据（仅绑定当时源码）如下：

- 第四批全仓 `mvnw verify`：common 25、tools 341（26 skipped）、planner 373（3 skipped）、app 234（35 skipped）、account 123（5 skipped），合计 **1,096（1,027 passed、69 skipped）**，0 failures、0 errors；`.verify/20261201-batch4-verify-r2.log`。包含外部准备 UNKNOWN、浏览器单文件发布、媒体与 Skill 默认拒绝、上传有界读取等回归。以下历史记录只对应当时源码，不替代本批验证。
- 第四批离线 Node 回归 **236/236**（`.verify/20261201-batch4-offline-r1.log`）；机械自主验收 **26/26**，`.verify/_autonomous-batch4-20261201/mechanical-P0vh8R/report.json`，`releaseEligible=false`、0 模型请求。
- 第四批真实 MySQL 8.4 / Redis 7.4 **35/35**、独立 verifier PASS、两个临时容器均 REMOVED；报告 `.verify/_data-integration/dcbfd02b-e8cb-4ad1-89cb-2149a2a0e43c`。仍只证明双数据库客户端契约，不是两个应用进程故障演练。
- 第四批最终 App JAR 隔离启动 **13/13、0 模型请求**，`.verify/isolated-startup-9KL39w/report.json`；JAR SHA-256 为 `ce69009f5af34ea245a04ec1759721bc1ee6212744fb79d8d68f0bab7b13852b`，`gracefulShutdown=true`、`processExited=true`。默认内置 JRE 缺少 `jar` 工具时预检拒绝，显式使用本机 JDK 21 后通过。
- 本地 Chromium 合约 **8/8、0 skipped**（两类，`.verify/browser-contracts-batch4`）；浏览器 prepared 定向 **5/5**、外部准备与文件管线定向 **16/16**、媒体/Skill/音乐/图片定向 **26/26**（`.verify/20261201-media-r8.log`）。浏览器成功不构成多章导航的独立权威 receipt 或平台沙箱验收。
- 发布签名门禁回归 **57/57**（fixture），Schema 合约 **20/20**；分别记录于 `.verify/20261201-batch3-release-gate-r1.log`、`20261201-batch3-schema-r3.log`。Schema 首次因 Windows Python alias/缺少依赖失败，使用本机 Python 3.14 与声明的测试依赖重跑后通过；早期失败不计通过。备份 smoke 仅两个合成 JSON 文件归档往返成功（`20261201-batch3-backup-r1.log`），不证明数据库灾备或真实发布扫描/签名完成。

第二批验证证据（2026-12-01，Asia/Shanghai）如下：

- 全仓 `mvnw verify`：common 24、tools 300（26 skipped）、planner 361（3 skipped）、app 234（35 skipped）、account 123（5 skipped），合计 **1,042（973 passed、69 skipped）**，0 failures、0 errors；`.verify/20261201-verify-r2.log`。第一次运行的记忆 outbox 失败保留在 `20261201-verify-r1.log`，不计为通过。
- 离线 Node 回归 **236/236**；机械自主验收 **26/26**（fixture，releaseEligible=false）；报告 `.verify/_autonomous-20261201/mechanical-V3YU0s/report.json`。
- 真实隔离 MySQL 8.4 / Redis 7.4 **35/35**、独立 verifier PASS、临时容器均 REMOVED；报告 `.verify/_data-integration/c5f5d11b-46a9-42ca-b8e0-37c429bde9ee`。这是两个数据库客户端的并发契约，仍不是两个独立应用进程故障演练。
- 最新 App JAR 隔离启动 **13/13、0 模型请求**；`.verify/isolated-startup-n3VJIk/report.json`，其 JAR SHA-256 为 `b508016d9d3b9e96537bb682cf71658cb54fab6687c0085f8f595c478f6b9506`。

此前验证证据（2026-11-30，Asia/Shanghai，仅对应当时源码）如下：

- 全仓 `mvnw verify`：各模块构建成功；common 24、tools 284（25 skipped）、planner 361（3 skipped）、app 231（35 skipped）、account 123（5 skipped），合计 1,023（955 passed、68 skipped），0 failures、0 errors。日志：`.verify/production-loop-20261130-verify-final.log`。
- 离线 Node 回归：236/236 通过，日志：`.verify/production-loop-20261130-offline-final.log`。
- 本机 helper 传输回归：6/6 通过，包含未签名 helper 拒绝响应不得安全重试的用例。
- 真实隔离 MySQL 8.4 / Redis 7.4：35/35 通过、0 skipped/failures/errors；来源绑定报告为 `.verify/_data-integration/b1890137-6f75-4fb4-bad4-62b67ead34b9`，独立 verifier 为 PASS，两个临时容器均 `REMOVED`。
- 最终 App fat JAR 隔离启动 smoke：13/13 通过、0 模型请求；报告为 `.verify/isolated-startup-Jg1fCH/report.json`。迁移自检 9/9 通过，三条迁移链 shell 检查通过。
- 最终产物 SHA-256：App `0aef725733881ed95d8945a3e53e030b54c7205ea1af8eda1bb2b7b62f868dfa`；Account `7f5250307cebd87d433109b34dd884b3ff49a0b2673b7416da3a92adf30319e4`；Memory Service `8eb88a1e4d4b3f30fafd4968392d64adac579dfc7b821f65ad53592f59c03020`。

这些证据不等于三平台 VM 隔离通过。Spring/`sandbox_exec` 的托管接线已实现；真实模型、原生 helper、签名信任根、跨平台句柄式 writer、UNKNOWN 主任务恢复、至少两个应用副本的任务故障演练和生产告警/灾备/值守仍未完成，生产 GA 状态保持未通过。
