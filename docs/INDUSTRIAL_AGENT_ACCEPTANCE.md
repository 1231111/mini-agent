# 工业级智能体验收记录与发布门槛

**当前结论：尚未达到工业级自主执行验收。** 已完成多批源码回归、构建产物与真实 MySQL/Redis 契约验证，最新批次以以下证据为准；真实三平台 VM、模型任务质量和部署级故障演练仍缺失。当前 `prod` readiness 校验无条件拒绝正常应用上下文启动，且无配置开关可以绕过；统一可信派发和具备 fencing 的安全 writer 完成并通过验收前不得解除该阻断。测试跳过不等于通过，也不能根据离线模型桩推断真实业务任务质量。

## 当前能力与限制

| 领域 | 当前状态 | 阻断发布验收的主要缺口 |
| --- | --- | --- |
| 代码执行隔离 | `sandbox_exec` 已接入托管协调器、持久操作账本、owner-scoped CAS 和不可伪造的运行时能力；默认没有本机 VM 安装材料时，派发前失败关闭。Linux 原生描述符快照有独立验收。 | 用户已确定 Windows/macOS/Linux 各自在本机运行并允许 VM；仍缺 Windows/macOS 安全句柄快照、三平台句柄式 writer、guest appliance/helper、生产信任根与平台执行验收。Windows 当前无快照后端，因此不能执行任务。见[优化进度](PRODUCTION_LOOP_OPTIMIZATION.md)。 |
| 文件与副作用 | V51–V58 的动作/效果事件、pre/post 观测和持久目标占用及 V59 沙箱操作账本已实现；文本、文档和部分浏览器产物已转 prepared；对缺少权威 publisher 的 Skill/media 路径默认拒绝。 | 当前目标身份仍不能解决宿主写入和晚到 worker 的物理 fencing。浏览器多章导航、对话图片/上传复制持久账本、Skill prepared publisher、上传 metadata/blob saga 仍缺。三平台安全句柄 writer、跨重启撤销恢复仍缺。Java pathname 发布只属 compatibility，严格模式保持拒绝。见[优化进度](PRODUCTION_LOOP_OPTIMIZATION.md)。 |
| 持久状态与审批 | 动作账本、任务恢复、共享审批及双数据库客户端并发已在隔离 MySQL/Redis 验证；独立数据报告带源码绑定校验。 | 两个独立应用进程的部署级故障注入、数据库断连/重启、旧 worker 清理证明仍缺，不能以客户端测试替代。 |
| 迁移 | app schema 增至 V59，account V1–V16、memory-service V1–V13；有 Flyway 集合与迁移约束检查。 | 部署升级前须停止旧 writer，并在实际已有库及失败恢复状态演练；不能自动 repair 或删除历史以掩盖不兼容。 |
| 任务质量与运维 | 有预算、权限、事实来源和有界恢复等机制与离线契约。 | 缺少真实模型任务基准、人工盲评、准确率/成本门槛，及生产容量、恢复、告警、值守和回滚演练。 |

## 本次验证状态

- 托管回执链定向 **48/48、0 skipped**，真实 Ed25519 fixture 覆盖运行时能力、节点验收和持久 selector 最终复核。全仓 `mvnw verify` 为 **1,235（1,154 passed、81 skipped）**、0 failures/errors；common 26、tools 420、planner 388、app 278、account 123，日志 `.verify/20261201-managed-final-verify-r1.log`。
- 当前 App JAR 隔离启动 **13/13、0 模型请求**，`.verify/isolated-startup-SgGVNM/report.json`；SHA-256 `9728494118b5abbf372c1fd84cae5218ece3d88130618999c9c46d91b11c04ce`。
- 双应用进程首轮 `.verify/_data-integration/d2f7414a-0655-4b48-9416-42ea09ec7907` 在 38 项数据客户端测试通过后，因应用启动退出而 **整轮 FAIL**；临时容器均 REMOVED，子进程退出。该失败不计为多实例验收通过。
- 模型评测新增缺配置 `NOT_RUN` 报告与失败/恢复/重规划/续跑统计，普通 UI 通过与显式 `--require-closed-loop` 分离。模型相关 Node 定向 **53/53**；预检 `.verify/_autonomous-model-preflight/live-no-credentials-20261201/report.json` 为 NOT_RUN、0 模型请求。真实恢复闭环、模型质量、成本和人工盲评仍未验收。
- UNKNOWN 原操作恢复仍是本地实现缺口：需要持久关联动作/效果账本与沙箱身份，并提供只观察原操作、精确验签和原子收口的可信恢复路径；当前不可绕过隔离屏障或自动重派。

以下为前批历史证据，仅对应当时源码：

- 第七批全仓 `mvnw verify`：common **26**、tools **357（27 skipped）**、planner **373（3 skipped）**、app **249（36 skipped）**、account **123（5 skipped）**，合计 **1,128（1,057 passed、71 skipped）**，0 failures、0 errors；`.verify/20261201-batch7-verify-r1.log`。跳过项仍按未验收处理。
- `prod` readiness 拒绝逻辑的定向测试通过，但最终 App JAR smoke 使用隔离 desktop 环境；仍需在真实部署配置中验证应用上下文的拒绝行为。这一校验不证明其他 bean 此前没有初始化副作用，也不覆盖未启用 `prod` profile 或绕过校验组件的入口。
- 第七批离线回归 **236/236**（`.verify/20261201-batch7-offline-r1.log`），机械自主验收为 fixture（`.verify/_autonomous-batch7-20261201/mechanical-spcLlZ/report.json`，`releaseEligible=false`）；最终 App JAR 隔离启动 **13/13、0 模型请求**（`.verify/isolated-startup-STMm0n/report.json`），SHA-256 为 `5ac0decec2681a53ffd8d147c3325ab55177aac43df8424ff388cf2c4afe2db1`；真实隔离 MySQL 8.4 / Redis 7.4 **35/35**，独立 verifier PASS（`.verify/20261201-batch7-data-verifier-r1.log`），临时容器均已删除。这些结果不替代真实 VM 或模型验收。
- 第六批 app 多模态/上传边界定向 **15（14 passed、1 skipped）**，`.verify/20261201-app-boundaries-r2.log`；首轮 Windows `fileKey` 兼容失败 `.verify/20261201-app-boundaries-r1.log` 不计通过。
- 第七批不确定发布补修后的四类定向合约 **31（29 passed、2 skipped）**，0 failures/errors；`.verify/20261201-final-boundaries-r1.log`。侧车写后丢回执不重放，目标已发布但临时清理未确认时保持 UNKNOWN。
- 本地 Chromium 合约 **8/8、0 skipped**，证据 `.verify/browser-contracts-batch4`；浏览器 prepared **5/5**、外部准备/文件管线 **16/16**、媒体/Skill/音乐/图片定向 **26/26**。主管线对已开始外部准备的截图/抽取仍返回 UNKNOWN，不交付 registry 成功结果中的媒体字段；它们的 registry 合约通过不能解释为端到端功能验收通过。多章导航仍缺独立权威动作 receipt，媒体持久 publisher 与 Skill prepared publisher 仍未实现。
- 发布签名门禁 fixture 回归 **57/57**、实际 Draft 2020-12 Schema 合约 **20/20**；两文件归档 smoke 成功。未运行生产扫描器/生产签名/真实数据库灾备恢复，这些仍属未验收。
- 当前可用环境为 Windows；没有可验收的 macOS、独立 Linux 本机 runner 或专用真实模型配置。历史 WSL2 结果不等于独立 Linux 主机或 macOS 验收。本次 Docker 仅承载隔离数据层测试，没有作为任务代码沙箱。

每次验收应记录命令、退出码、测试方法及 skip 明细、当前源码/提交、构建产物摘要、环境版本和脱敏报告。隔离数据层测试的运行与证据范围见[受控数据层集成测试](DATA_INTEGRATION_TESTS.md)；它不替代沙箱或模型验收。

## 发布前必须完成的门槛

1. **安全执行与文件隔离：** 受控 provider、可信签名与凭据生命周期、输入快照、资源/网络限制、停止和清理均接入执行链；分别在目标 Windows、macOS、Linux runner 上完成攻击性和崩溃演练。所有工具及其间接写入和直接 registry 入口必须纳入统一的文件能力与资源域约束，未建立安全契约的工作区写入应拒绝；文件 writer 必须采用安全句柄及跨副本物理目标隔离；无法证明旧 worker 已停止时不得释放隔离。
2. **数据与副作用：** 用真实 MySQL、Redis 和至少两个副本验证 claim、迁移升级、pre/dispatch/post 之间的断电或断连、晚到结果、审批与撤销。对外部 API、浏览器、消息等分别提供权威结果查询或保持 UNKNOWN，不能把 HTTP 成功或本地回执当作业务完成。
3. **真实任务质量：** 冻结业务样本、模型版本与评估条件，执行多步任务、工具失败恢复、人工接管和费用结算；保存脱敏轨迹、独立人工盲评，并达到预先确定的完成率、错误率及成本阈值。
4. **部署与运维：** 验证租户与工作区边界、真实受控出口、密钥轮换、负载与故障恢复、告警、备份和回滚。未知结果与无法恢复的状态必须有可执行的值守处置。
5. **最终证据：** 后续实现或部署变化后重新运行相关定向测试、完整回归、数据集成及实际产物 smoke；将报告绑定对应源码与产物。任何未运行或跳过的场景均保持未验收。

上述门槛尚未全部满足，不能标记工业 GA。
