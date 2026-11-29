# 工业级智能体验收记录与发布门槛

> **状态更新（2026-11-29）：Docker 已退役为沙箱，且当前没有可替代的生产隔离后端。** 应用拒绝旧 Docker 模式，不会启动 Docker；`sandbox_exec` 保持关闭，其他生产服务可以正常通过独立 readiness 检查。旧 Docker 测试结果只作历史证据，不代表当前代码执行能力或上线验收通过。

当前沙箱配置和验收状态见[Docker 沙箱退役记录](SANDBOX_RETIREMENT.md)。本文件后文中较早的 Docker 方案与验收结果是历史记录，不是当前可运行路径。

评估日期：2026-11-29。对象：当前工作区中的 mini-agent、mini-agent-account 及相关工具模块。本文件记录本轮整改后的代码边界、已经执行的测试与尚未完成的部署验收；最终发布必须关联实际提交、构建产物和部署配置。

**当前结论：已有多项生产可靠性机制及离线回归证据，仍不具备工业 GA 验收结论。** 定向测试通过只能证明其覆盖的契约；H2、Mockito、本地浏览器桩不能证明真实 MySQL、Redis、Milvus、受控出口、真实模型和长任务故障恢复全部成立。系统的目标是在授权范围和预算内完成任务，无法处理时保留证据并交由人处理，不承诺解决所有问题。

2026-11-29 03:01 最新复验：全仓 `verify` **781 total = 759 pass + 22 skipped，0 failures，0 errors**；实际新 JAR 的隔离启动检查 **13/13 PASS**。新增修复涵盖后台修复的当前执行授权、资源排队后的权限回收、完整交付路径和审查后最终源码/测试回执一致性；具体证据与局限见 [自主解题验收记录](AUTONOMOUS_PROBLEM_SOLVING_ACCEPTANCE.md#2026-11-29-执行授权与交付一致性复验)。本轮未运行 Docker 或真实模型，G1–G8 仍未完成。

## 1. 八个维度的整改与当前边界

| 维度 | 本轮代码中的机制 | 仍须验收的边界 |
| --- | --- | --- |
| 可靠记忆 | 关系数据库作为事实源；事实以 tenant/scope/subject/predicate 的稳定 SHA-256 身份串行写入，唯一当前版本与历史版本分离；来源引用与 UNVERIFIED 标记贯通写入、巩固和读取；Redis owner-token 租约续期、丢失后停止、提交前复核；索引 outbox 独立领取、租约完成、失败重放与分批重建。 | 真实 MySQL 并发冲突、死锁重试、事务回滚与升级数据迁移；Redis 故障与租约过期；Milvus 延迟 RPC 后的最终收敛。置信度只是排序信号，不能充当事实已核实的证明。云端原始证据哈希尚不完整。 |
| 环境观测 | 浏览器观测带身份与新鲜度；桌面观察绑定 owner/session、窗口、截图指纹、到期时间和一次性 observationId；动作边界重新检查观察，过期或窗口变化要求重新观察和审批；截图通过受控媒体路径交付。 | 真实 Windows 多窗口、DPI、焦点被审批 UI 切换、窗口关闭/替换和原生输入竞态；浏览器动态页面与网络重定向。桌面自动化需要专用执行环境与明确资源隔离。 |
| 工具编排 | 工具入口执行允许列表、权限、执行代际与资源锁复核；调用预算和超时受控；HTTP_GET 回执记录真实 status、requested/final URL，非 2xx 为失败；POST 408/5xx、已派发后失联或回执无法完整记录均保留 UNKNOWN，不自动重放；MCP owner 隔离、外部音乐调用的未知结果、文件分页/截断均有契约覆盖。 | 外部系统幂等键、实际到账/发信/提交记录与后验观测不能仅靠工具 success 或 HTTP 2xx 判断。不是所有外部工具都具备端到端 exactly-once 保证；UNKNOWN 必须先核对远端结果或交由人处理。 |
| 权限授权 | 服务端 ToolRiskPolicy 为高风险工具与 MCP 强制人工授权；会话 always-allow 和批量放行不得绕过强制审批；共享审批落库，绑定准确工具/参数与 waiter 租约，只有原执行者一次性消费；超时、取消和重启不继承历史执行授权；工作区按 owner 隔离。 | 多副本审批/撤销、参数篡改、审批后状态变化、主体删除和外部系统权限收回；需用实际部署的角色、反向代理和认证方式验证。生产关闭本机文件系统跨目录访问、任意命令及浏览器 evaluate 等功能，不能通过放宽生产配置规避失败。 |
| 事实核验 | research/web 节点冻结来源验收要求；证据必须来自当前节点成对工具回执，保留哈希、来源定位与真实原文范围；长来源可提交精确短摘录；带文件产物的研究验收同时提交产物与来源；生产必须显式声明独立 judge 的真实上下文容量，运行时对完整 UTF-8 包含提示/封装/输出预留计量；超限保留原证据并报告实际/可用预算。 | 引用真实性不等于每句话都被来源支持。真实 LLM 的事实覆盖、矛盾检测、时效性、引用归属和对抗网页仍需基准集与人工盲评。超过证据/文件边界或 judge 上下文不足时要求拆分文件或冻结判据，不截断证据来换取通过。 |
| 长期任务恢复 | 目标队列持久化 task/execution/round/workspace、领取 token、租约、期限与进展预算；领取后重读不能采用他人 token；有效租约才可完成；故障领取释放本机并发名额；旧 worker 仅条件移除自身记录；RUNNING orphan 周期 keyset 扫描，只有明确无 lease 才 CAS 为 INTERRUPTED；重启注册扫描向旧记录推进；原工作区在快照固定；人工新轮次与后台续跑的恢复额度分离。 | 当前自动续跑有界：默认 15 分钟窗口、最多 4 次唤醒和 2 次无进展阈值，并只允许安全的读取/补证据；这不等于已支持任意时长无人值守任务。缺失原工作区 pin 的旧快照转 WAITING_HUMAN；身份、目录或 round 变化时拒绝静默续跑。恢复延迟、重启和多副本竞态必须演练。 |
| 风险控制 | 服务端高风险工具闸门、未知副作用隔离、生产 browser 受控代理、禁 evaluate/任意命令、文件 owner 边界；模型调用预算向账号服务预约/结算并保留持久操作，管理员额度与用户可见额度衔接；维护扫描与 goal lease 续期使用独立调度池；恢复扫描添加索引。 | 真实出口代理与防火墙必须阻断内网/元数据地址及绕行；预算预约/结算、取消/超时、重放和跨天账务需真实 MySQL 验收；外部调用失联时无法证明费用为零。限流、容量、审计留存、告警和轮值需要部署运行证据。 |
| 人工协作 | AWAITING_CONFIRM/WAITING_HUMAN、暂停/恢复/取消、DAG 代际确认、共享审批和一次性执行授权；未知结果与恢复预算耗尽可交由人核对；管理员可观测并重放记忆索引失败，主体删除撤销残留审批/目标。 | 用真实账号走完“说明风险与证据→批准或拒绝→执行→结果核对→撤销/取消”的 UI/API 全链路；明确接管责任、处理时限和升级路径。人工确认不能只是一个无证据的继续按钮。 |

主要实现入口：`DefaultMemoryManager`、`MemoryTaskLock`、`MemoryIndexOutboxService`、`DesktopInteractionService`、`BrowserService`、`ToolPipeline`、`SessionPermissionStore`、`DbSharedAskPersistence`、`FactualEvidencePolicy`、`PlannerStateStore`、`GoalQueue`、`AutonomousGoalService`、`RestartGoalRecovery`、`TaskRunService`、`AgentSchedulingConfiguration`。记忆运维细节见 [MEMORY_RELIABILITY_OPERATIONS.md](MEMORY_RELIABILITY_OPERATIONS.md)。

## 2. 测试证据的有效范围

下表是本文件编写时已经存在的日志/XML 证据。修改后的新用例不因为同名旧报告曾经通过而自动算通过；最终集成测试应以新报告覆盖本表。`target/surefire-reports` 中混有较早运行结果，不能直接把目录内全部数字相加作为本次验收。

| 已执行批次 | 报告/日志 | 实际结果 | 解释 |
| --- | --- | --- | --- |
| 记忆、迁移、共享审批定向回归 | `.verify/memory-approval-reports/TEST-*.xml`，2026-11-28 19:59 | 21 tests，0 failures，0 errors，0 skipped | 覆盖事实身份/历史版本、租约与来源、巩固、V45、桌面新装迁移与跨节点审批契约。此批 `MemoryReliabilityTest` 为 5 例；新增来源元数据往返用例已纳入后面的全仓归档。 |
| 无头浏览器与客户端媒体二次回归 | `.verify/browser-hardening-20261128-r2/reports/TEST-*.xml`、该目录 `summary.json`，20:01–20:02 | 7 tests，0 failures，0 errors，0 skipped | 4 个 BrowserService 契约与 3 个媒体展示用例。先前 browser-hardening 批次有失败，以 r2 为修正后证据；不据此宣称真实受控代理验证完成。 |
| 事实核验与证据绑定回归 | `.verify/factual-evidence-reports/TEST-*.xml`、`.verify/factual-evidence-test.log`，20:42 | 42 tests，0 failures，0 errors，0 skipped | 涵盖 FactualEvidencePolicy、ExecutionEvidence、NodeOutputBinder、RecoveryExecutionGuard 和短文本文件语义验收。语义 judge 使用离线桩，不是实际 LLM 准确率测试。 |
| 账号预算与应用身份中间回归 | `.verify/billing-stage2.log`，20:25 | account 16 + app 11 = 27 tests，0 failures，0 errors，0 skipped | 当时已核验 XML，原 `target/billing-stage2-reports` 后被 clean 清理。后续 callback、恢复、事务边界和去重以最终全仓归档为准，不能将这一批当成账务最终验收。 |
| 账号预算后续编译 | `.verify/billing-stage3-compile.log` | 7 个模块编译 BUILD SUCCESS | 只证明当时源码编译通过，不包含新测试通过声明。 |
| 账号预算最终定向回归 | `.verify/billing-final.log`，20:53 | common 6 + app 22 + account 22 = 50 tests，0 failures，0 errors，0 skipped | 涵盖预算回调异常与恢复 CAS、uncertain 管理与零结算幂等/审计、旧统计去重、H2 app V47/V48 与 account V13/V15/V16 幂等迁移。原 `target/billing-final-reports` 被后续 clean 清理，以日志及后面的全仓归档报告为证。 |
| 第一轮全仓 clean verify | `.verify/industrial-full-verify.log`、`.verify/industrial-full-reports/summary.json` 与各模块归档 XML，20:56 | 8 个 reactor 项目 SUCCESS；629 tests，0 failures，0 errors，16 skipped，实际执行 613 | account 112/skip 1，app 120/skip 5，common 24/skip 4，planner 216/skip 1，tools 157/skip 5。工具 HTTP 状态回执与 judge 容量检查后续修订须再回归；这份报告不能自动证明后续源码通过。 |
| 离线脚本最终回归 | `.verify/industrial-offline-final.log` | Node 213 tests，213 pass，0 fail，0 skipped | 覆盖离线脚本、桌面/页面设置与展示等契约；不代表原生桌面动作、真实模型或生产支付验证通过。 |
| 发布 schema 契约 | `.verify/industrial-schema-contract.log` | Python 20 tests，全部通过 | 验证发布的结构契约；不代表运行时签名、新鲜度或真实 MySQL 结构已验收。 |
| 第一轮胖 jar 启动 smoke | `.verify/isolated-startup-tO4PdA/report.json`、同目录 `backend-console.log` 和 `migration-check.log`，21:01 | 13 checks PASS；模型请求 0；仅本次启动的 Java 子进程已优雅退出 | 验证真实打包产物、全新 H2 的 V45–V50、health、注册/密码登录、匿名额度拒绝、本地额度展示、工作区绑定/owner 隔离/清除。云账务、真实模型与生产中间件不在此 smoke 内。 |
| HTTP 回执与 judge 容量修订回归 | `.verify/http-judge-evidence-reports/TEST-*.xml`、`.verify/http-judge-evidence-test.log`，21:13 | 61 tests，0 failures，0 errors，0 skipped | 覆盖真实状态/URL 回执、失败/UNKNOWN 语义、回执长度与证据绑定、完整 judge 数据及生产显式容量检查。32k 配置下完整中文来源与文件的数据包为 13,258 UTF-8 字节，可用预算 28,183，离线 judge 接收完整包；这不是实际 LLM 准确率或供应商容量验证。 |
| 浏览器与媒体最终实跑 | `.verify/browser-final-20261128/reports/TEST-*.xml`、同目录上级 `summary.json`/`manifest.json`，21:14 | 2 类、8 tests，0 failures，0 errors，0 skipped | 5 个 BrowserService 无头契约与 3 个客户端媒体用例实跑，覆盖本地 HTTP/WebSocket 代理与缺失代理不直连。实际生产代理 DNS/防火墙、原生桌面和公网出口仍须 G4 验收。 |
| 来源标识及日志脱敏最终定向回归 | `.verify/source-origin-redaction-r2-test.log`，21:18 | 24 tests，0 failures，0 errors，0 skipped | HTTP 回执 7、事实证据 12、judge 5；覆盖实际来源身份保留与日志只保留摘要/manifest。与前面 61 项重叠，新增来源脱敏用例后相关范围为 62 个唯一用例，不能把 61+24 累加。最终结果以全仓报告为准。 |
| 第二轮全仓 clean verify（后续输出上限修订前） | `.verify/industrial-full-final-verify.log`、`.verify/industrial-full-final-reports/summary.json` 与模块归档 XML，21:21:35 | 8 个 reactor 项目 SUCCESS；645 tests，0 failures，0 errors，16 skipped，实际执行 629 | account 112/skip 1，app 123/skip 5，common 24/skip 4，planner 222/skip 1，tools 164/skip 5。包含 HTTP/judge 与来源脱敏修订，尚不覆盖随后显式 maxOutputTokens=512 修订。16 个跳过中 8 个浏览器/媒体用例另行实跑通过，其余 8 个仍待环境。 |
| 第二轮胖 jar 启动 smoke | `.verify/isolated-startup-qknMOp/report.json`、同目录 `backend-console.log` 和 `migration-check.log`，21:22 | 13 checks PASS；模型请求 0；gracefulShutdown=true，processExited=true | 对第二轮实际胖 jar 重跑上述全部启动/认证/额度展示/工作区及 H2 V45–V50 验收；全部 6 个迁移成功且无失败迁移。仅启动和关闭自己的隔离 Java 子进程。输出上限修订后的产物另见最后一行。 |
| 最终全仓 verify（含显式输出上限） | `.verify/industrial-release-verify.log`、`.verify/industrial-release-reports/summary.json` 与各模块归档 XML，21:34:39 | 8 个 reactor 项目 SUCCESS；645 tests，0 failures，0 errors，16 skipped，实际执行 629 | 在前两轮 clean verify 均成功后，对最后 maxOutputTokens=512 修订运行 `verify`，未使用 clean；五个有测试模块计数与第二轮一致。独立 judge 与代码差异审查均使用同一显式 512 输出上限。 |
| 最终胖 jar 启动 smoke | `.verify/isolated-startup-t5DYbx/report.json`、同目录 `backend-console.log` 和 `migration-check.log`，21:35–21:36 | 13 checks PASS；模型请求 0；gracefulShutdown=true，processExited=true | 最后一次 `verify` 打包后的真实 app 胖 jar 验收通过，H2 V45–V50 六个迁移成功且无失败迁移。隔离身份、认证、额度展示和工作区测试通过；自己的 Java 子进程已优雅退出。 |
| 最终产物迁移清单 | `.verify/industrial-release-artifact-migrations.json` | app 50 个迁移、最大 V50；account 16 个迁移、最大 V16；两者 PASS | 检查实际胖 jar 内迁移版本唯一且无残留幽灵迁移；这证明打包清单正确，不替代 G1 真实 MySQL 执行。app 摘要见 2.1；account SHA-256 为 `5b1bfdc432e3da23f3d4b9c4217c7a58ddc617a2c4af648bcff6c1269e4bcd10`。 |

上面各批次有重叠范围，不合并成一个总测试数。第一轮、第二轮和中间定向证据独立保留，不覆盖历史记录。最终结果以包含显式 512 输出上限的 `.verify/industrial-release-reports/` 与最终胖 jar smoke 为准；其前已有两次 clean verify 成功。最终 JUnit 实际执行的 629 项加另行实跑的 8 项浏览器/媒体，表示当前 645 项中 637 项已经执行通过，仍有 8 项因环境条件尚未执行。Node、Python 和 smoke 各自采用不同检查单位，分别报告。

以下新增/更新用例已出现在全仓归档 XML 中，相关契约通过；它们的部署环境边界仍按 G1–G8 验收：

- `GoalQueueLeaseTest`：过期完成拒绝、撤销/重复登记、领取后重读不能采用替换 token。
- `AutonomousGoalServiceTest`：后台 round 保留、未知副作用交由人、数据库领取失败后并发名额不泄漏。
- `RestartGoalRecoveryTest`：scope/归属/round 与跨 100 条记录推进。
- `ConversationWorkspaceServiceTest`、`PlannerWorkspacePinTest`：工作区隔离、固定原目录、改绑/丢失拒绝和快照保留 pin。
- `TaskRunOrphanReaperTest`、`RedisTaskLeaseObservationTest`：启动旧 lease 存在后过期、Redis null/错误 UNKNOWN、101 条分页、跨周期推进、local 活性、竞争终态 CAS。
- `MemoryReliabilityTest` 新增来源/UNVERIFIED 元数据往返、全部 `com.miniagent.agent.memory.**` 和 `SharedApprovalBusinessClosureTest`。
- `DesktopObservationContractTest`、`McpOwnerIsolationContractTest`、`MusicOutcomeContractTest`、`ToolPipelineRiskPolicyTest`、`ProductionBrowserEgressTest` 与相关 PathGuard 用例。
- 账号/应用最新模型预算、异步回调恢复、预约结算、幂等与用量统计用例，以及 H2 下的 app V45–V50、账号迁移契约。真实 MySQL 的现用库升级仍待 G1。

两轮全仓报告的 16 个跳过项分别是：5 个无头浏览器契约与 3 个客户端媒体用例需要显式启用 browser 集成；1 个真实 MySQL 迁移需要隔离数据库；2 个真实智能体端点需要实际服务与模型；4 个 ONNX 对照测试需要本地模型/参考输出；1 个工作区大文件基线用例在当前 Windows 平台跳过。前 8 项已单独启用浏览器实跑并归档通过，其余 8 项仍须对应环境后执行。跳过本身不是通过。

最终命令应使用独立报告目录并保留 stdout/stderr 与退出码；如存在 skipped 测试，应逐项说明原因。禁止只看 BUILD SUCCESS 而忽略因环境条件跳过的集成测试。

### 2.1 可重复的独立启动 smoke

先生成胖 jar，再从仓库根目录运行：

```powershell
$java = (Get-Command java -ErrorAction Stop).Source
node scripts/isolated-startup-smoke.mjs --jar mini-agent-app/target/mini-agent-app-0.0.1-SNAPSHOT.jar --java $java
```

Java 路径需替换为验收机自己的 Java 21 可执行文件。该脚本不会占用 Maven：每次创建新的 `.verify/isolated-startup-*`，使用独立 MINI_AGENT_HOME、随机 JWT/配置加密密钥及明确无计费作用的 dummy key；模型地址固定到仅监听本机的计数 trap，且不提交聊天/任务。脚本关闭云账号、embedding、原生桌面、exec 与 browser evaluate，并且只停止自己创建的 Java 子进程。证据保留在新目录，不清空用户目录、不复用用户认证或工作区。

2026-11-28 该轮胖 jar 的历史 SHA-256 为 `f50954b3e0ce3422e0a958305c43e9bd05d165177ff451c537286d05ad06f617`，对应 `.verify/isolated-startup-t5DYbx/report.json`，已包含 judge 两处请求显式输出上限修订。第一轮摘要 `e21a35ff5014635db332600e8eb627e2d8a19aa2a7cb157c69c2f2a6077f5d6c` 与第二轮摘要 `0e632176f9392c0721e19ae5cf535200200070cb208d85292d13a38b3dc2ebf9` 的证据仍保留以便区分；当前产物见本文最后的发布记录，后续源码改变或重建后必须重新 smoke 并记录新摘要。测试账号与 token 不写入 report.json。该 smoke 的 `source=none`、`availableTokens=null` 表示本地无 account 的额度展示契约，不能解读成云端无限额度或云计费已打通。

### 2.2 会员、支付和桌面云登录的发布限制

账务写入使用独立 billing key，管理员调整与对账使用独立 admin key；生产启动要求它们与普通 internal key 分离。**billing/admin key 只允许留在可信服务端，禁止下发桌面客户端、网页、安装包或普通用户配置。** 设备 token 只能承担其允许的用户级能力，不能用它提交可自行伪造的用量、预约、结算、补账或管理员调整。

无 account 配置的本地 BYOK 模式可使用用户自己的模型服务；本次 smoke 仅验证其启动、身份与展示契约，未调用真实模型。云登录后由本地直接调用模型的场景，如果缺少可信计费路由，当前会在预算预约阶段保守拒绝，不能把 service billing key 发给客户端来绕过这一限制。生产要选择可信模型网关/服务端执行，或另行完成绑定用户与请求、限制范围、不可伪造和可审计的授权计费协议，再验收“云账号→额度预约→模型调用→结算→用户展示”的端到端流程。

真实支付渠道尚未接入：`/api/membership/pay-callback` 固定返回 503，等待渠道签名、商户订单、实付金额与币种核对实现；共享 internal key 不能证明支付发生。模拟支付只供显式开关控制的演示，不能作为真实到账证据。开通真实会员销售前必须补齐渠道适配、重复/迟到回调、退款与对账的实际验收记录。

### 2.3 HTTP 结果和 judge 容量的部署要求

HTTP_GET 的来源证据必须包含实际 HTTP status、请求 URL 与最终 URL；非 2xx 不会因为正文看起来像资料而进入成功证据。POST 返回 408/5xx、已经尝试派发后断连，或响应过长以至于无法保留完整回执时，无法证明远端没有执行，因此进入 UNKNOWN 并禁止自动重放。2xx 仅证明收到成功响应，提交、发信、支付等业务仍须幂等键或后验查询验收，不能从 2xx 直接推出任务完成。

生产必须配置 `AGENT_JUDGE_MODEL_NAME`、`AGENT_JUDGE_BASE_URL`、`AGENT_JUDGE_API_KEY`，并显式填写 `AGENT_JUDGE_CONTEXT_WINDOW`；`.env.example` 将容量值留空，部署者须按真实独立 judge 模型的容量填写。当前固定系统提示为 3,817 UTF-8 字节，封装与输出预留共 768（消息封装 256、输出 512），最低验收数据预算为 8,192，因此启动下界为 12,777。独立 judge 与代码差异审查的模型请求都显式指定 `maxOutputTokens=512`，与容量守卫及费用预算一致。下界只保证最小可用数据预算，不保证任意来源或文件能放入；32,768 配置时可用完整数据预算为 28,183。运行时按完整序列化数据和提示的 UTF-8 字节作保守容量守卫，超限返回实际/可用值并保留原始证据，请求拆分文件或冻结判据。不得虚填容量、截断原材料或降低验收条件来通过。

浏览器生产出口需配置 `AGENT_BROWSER_EGRESS_PROXY`，同时在实际代理 DNS 与主机/容器防火墙验证私网、元数据地址与直连绕行不可达。本地代理契约和配置示例不能替代真实网络层 G4 验收。

## 3. 本机环境检查结果

2026-11-28 只读检查的结果：本机未在默认 `3306`、`6379`、`19530`、`9091`、`2379`、`9000` 端口发现监听。Docker CLI 已安装；`docker info --format '{{json .ServerVersion}}'` 失败，错误为找不到 `dockerDesktopLinuxEngine` named pipe，不能连接 Docker daemon。本轮没有启动 Docker、数据库或用户已有服务，也没有读取环境密钥。

这只能说明本机当时的默认端口与 Docker daemon 不可用，不能推断用户没有另行部署远程服务。因此下述真实中间件测试目前均为待验收，不能用模拟测试替代。

若后续启用 Docker，可使用独立 network、唯一容器名、临时 volume、仅绑定 `127.0.0.1` 的非生产端口以及专用测试账号启动隔离 MySQL/Redis/Milvus，运行后保留脱敏证据再清理。不得复用或清空用户生产数据库、已有容器与已有数据卷；本文件不要求启动任何服务。

## 4. 工业发布前的实际验收门槛

| 门槛 | 必须执行的场景 | 必须保存的证据/通过条件 |
| --- | --- | --- |
| G1：真实 MySQL 与迁移 | 新装与从现用版本升级；应用 V45–V50、账号 V13–V16；事实同 identity 并发写、源引用、历史版本；共享审批 CAS；目标队列领取/租约/取消竞争；账号多副本预约/结算/调整；验证扫描索引与执行计划。 | 目标 MySQL 版本、隔离 schema、迁移前后结构与数据断言、并发结果、死锁与失败恢复日志；无跨 owner 读写、无双当前事实版本、无重复审批消费、无重复结算。H2 MODE=MySQL 不能替代。 |
| G2：真实 Redis 与多副本 | 至少两个应用副本；启动时旧 lease 存在，随后自然到期；活动 worker 持续续租；Redis 断连/超时/null 结果；旧 worker 晚返回、新 worker 重新领取；跨副本暂停/取消/审批/擦除。 | lease token、状态转换和时间线均可追溯；未知状态不授予执行权；旧 token 不能完成或修改新代际；活跃长任务不会因 startedAt 早被误回收；恢复后调度名额和续租继续工作。 |
| G3：真实 Milvus 最终收敛 | 索引服务不可用、请求超时但服务端实际完成、旧 upsert 晚到、删除后重建/恢复、outbox 达到 FAILED、批量 replay/rebuild；跨租户查询与 tombstone。 | 关系库是权威，读取重新核对 owner/scope/active；索引最终与规范记忆一致；失败队列可观测可恢复。Milvus 外部 RPC 没有关系库 token 的原子 fence，不可声称严格 exactly-once。 |
| G4：受控代理及安全部署 | 真实 browser 代理、DNS 重绑定/解析变化、重定向、localhost/私网/云元数据地址、WebSocket、下载与上传；验证容器/主机级网络只允许代理出口；生产启动检查、TLS、反向代理、杀毒与独立 judge 配置。 | 允许的公网请求正常，禁止目标在网络层也不可达；代理故障不能切回直连；敏感配置不写入日志或报告；生产缺失安全依赖明确启动失败或拒绝相关功能。只验证 proxy URL 格式不够。 |
| G5：进程与依赖故障演练 | 在持久状态后/登记目标前、外部副作用后/回执前、领取后/执行前、审批后/消费前分别终止进程；数据库/Redis 短时故障；执行器拒绝、慢扫描、模型不响应；恢复时并发用户接管。 | 无无人授权副作用、无过期审批重放、无超额/重复结算；未知结果明确进入人工核对；用户接管覆盖旧目标；scan 堵塞不饿死独立 lease heartbeat；故障清除后无永久名额泄漏。 |
| G6：真实 LLM 与长期任务 | 固定业务样本、模型版本和温度，至少覆盖多轮研究、文件产物、来源矛盾、陈旧来源、工具失败与重新规划、额度耗尽、人工批准/拒绝、重启与换工作区；分别测同步和流式调用。 | 保存任务基线、脱敏轨迹、来源原文/哈希、模型请求预算与实际结算、独立人工盲评；定义并达到业务成功率、事实正确率与费用上限。不得用模拟 judge 代替真实事实评估，也不得把 read-only 有界恢复描述为无限自主执行。 |
| G7：真实人工协作与授权回收 | 两个角色/两个租户；另一副本审批；改参、换窗口、改 observation、过期、拒绝、撤销、取消；重启后旧 waiter；删除用户/会话后操作；人工继续缺少 pin 的旧快照。 | 用户看到目标、动作、对象、风险与证据；只有批准的原调用消费一次；拒绝/撤销/过期不能执行；状态反馈明确；删除完成后旧权限/目标/记忆不会重新出现。 |
| G8：容量、运维和回滚 | 约定并发量、数据库规模和任务时长的持续运行；多于 100/400 条运行或中断记录；受限连接池、积压 outbox、慢代理/模型；备份恢复、迁移灰度、告警与值守演练。 | 压测配置、P95/P99 延迟、队列年龄、最长恢复时间、内存/线程/连接池、费用和失败率；验证 keyset 能遍历全部 backlog；故障告警有接收人和处理记录；回滚不能重启不维护新身份槽的旧写入程序。 |

`ProductionMySqlAccountMigrationTest` 需要显式提供隔离测试库及 `MINIAGENT_SCHEMA_TEST` / `SCHEMA_DB_*` 等测试配置；只有实际运行且未跳过才计入 G1。测试密钥不得写入验收文件、Git 或可读命令日志。

## 5. 量化、审计和发布记录

以下是必须测量并由业务/运维确认的指标，不是本轮已经达到的 SLA：

- 安全不变量：验收样本中跨租户访问、未批准的强制审批动作、过期 token 完成、审批重复消费、重复预算结算均为 0。
- 任务质量：按业务任务集分别记录完成率、人工接管率、事实错误率、错误引用率、误报成功率和每任务费用；发布前给每项确定阈值，不能以总体成功率掩盖高风险样本失败。
- 恢复延迟：区分 lease 到期时间、orphan 遍历时间、重启扫描时间、排队时间和实际执行时间。生产 profile 的 run lease 默认 120 秒、orphan 周期默认 30 秒、重启注册扫描默认 60 秒；这只是配置组成，不是已经证明的恢复上界，backlog 和依赖故障会增加时间。
- 运维指标：至少观测 RUNNING/INTERRUPTED/WAITING_HUMAN 数量与年龄、goal lease 续期失败、队列等待与唤醒次数、unknown outcome、预算预约/结算积压、索引 PENDING/PROCESSING/FAILED/DONE、审批超时/拒绝和外部错误率。
- 审计串联：tenant/user/session/task/execution/round、goal claim token 的脱敏标识、工具参数摘要、审批 token 的脱敏标识、来源/产物哈希和账务幂等键能够串联到一次任务，不能记录原始密钥。

发布记录应补齐以下条目：

| 项目 | 当前状态 |
| --- | --- |
| 最终 Git 提交与不可变构建产物摘要 | 当前工作区改动尚未提交；2026-11-29 app JAR SHA-256 为 `397337da33329f5b4cf09efcff30d1e2e0b4bb5e18ca3d5f2e24c8a0b654eff2`，隔离启动证据 `.verify/isolated-startup-1B5X6W/report.json` |
| 最终全仓/定向测试命令、报告目录和结果 | 最新 `.verify/_autonomous-release-verify-r3/summary.json`：781 total、759 pass、22 skip，0 fail/error；新 JAR smoke 13/13；Node 自主验收契约 31 pass/1 skip。此前 747/22 skip、645/16 skip、browser 8、Node 213、Python 20 为各自历史批次，不重复累加；本批 22 项跳过和 G1–G8 保留为未完成 |
| G1–G8 的执行日期、环境版本、负责人和脱敏证据链接 | 待完成 |
| 已知残余风险与允许上线的业务范围 | 待业务/运维确认；不得包含尚未验证的无限自主能力 |
| 灰度范围、暂停开关、人工接管与回滚责任人 | 待部署验收填写 |

在上述门槛完成前，本轮成果可作为受控环境的候选版本和工业验收基础，不能标记为工业 GA 或宣称具备解决所有问题的通用智能体能力。
