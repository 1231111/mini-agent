# Wasmtime 智能体执行方案与验收边界

> **最新真实模型端到端验收（2026-12-01）：通过。** 报告 [.verify/_wasmtime-acceptance/live-xDEFGQ/report.json](../.verify/_wasmtime-acceptance/live-xDEFGQ/report.json) 使用小米 `mimo-v2.6-pro` 和本机 Wasmtime 51.0.0。真实首次执行失败，保留原 command、修复 candidate、重规划并成功重试；固定验收程序未改变，独立结果为 `[1,0,-2,7,-120]`，任务终态 `DONE/SUCCESS`。报告收尾计量完整（6 次请求、6 条响应、在途 0），应用进程已退出，JAR 与源码未在运行中改变。该 PASS 只覆盖 Windows 本机这条冻结验收任务；`releaseEligible=false`，不代表 Linux/macOS/Harmony 实机或敌对代码 OS 隔离已通过。

> **2026-12-01 分项复测：** 最新报告 `.verify/_wasmtime-acceptance/live-EXdN1j/report.json` 为 FAIL / WAITING。真实执行中首次断言失败、动作日志关联校验后重规划、候选修复后重新执行并获得预期结果；一次不符合恢复绑定的调用被拒。最终语义裁判回复格式无效，重评触及 12 次请求上限；原始回复被截断，不能确定该次缺少哪个字段。报告另有 `SANDBOX_RECEIPT_INVALID`；整个闭环未通过。分项离线测试分别为恢复 20 项、验收 23 项、动作日志 14 项通过。真实模型本轮记录 78,796 tokens，美元费用未验证。

> **此前验收（2026-12-01）：未通过。** 真实应用报告 `.verify/_wasmtime-acceptance/live-iTgdZA/report.json` 为 `FAIL`，任务状态 `WAITING / RECOVERY_ANALYSIS_BLOCKED`。本机沙箱首次执行触发真实断言失败，随后恢复分析模型调用报 `InternalServerException`，没有完成重规划和再次执行；现有诊断不能确定错误发生在服务方还是网络。最近定向 Java 测试 110 项通过、2 项跳过，验收脚本 Node 测试 15 项通过，均不能替代真实闭环验收。Windows worker 仍以应用操作系统用户运行；macOS、Linux 和鸿蒙尚未完成实机执行验收，`prod` 门禁未解除。动作日志 operation/effect 历史分别读取、再双读复核，并非原子快照，仍存在并发窗口，不能视为生产级并发保障。

补充：验收脚本现已修复已派发请求未返回可靠用量时未阻断后续请求的问题，脚本离线测试为 17 项通过。上述历史报告的 `providerUsageComplete` 不能证明失败请求的用量完整；修复后已运行上方记录的有界实测。

当前选择为 **本机 Wasmtime + WASI**，不依赖 Docker、Guest OS 或远程 Linux runner。Windows、macOS、Linux 各自加载本机 Wasmtime C API 库；智能体运行的是 WASM 客体代码。当前实际接入的应用 profile 为 `wasi-python-inline-v1`，不是通用 shell 或完整 Linux 环境。

本文说明当前实现；旧 VM/Docker 文档中的执行命令不能作为本方案的启动或验收步骤。运行时安装说明见 [WASMTIME_RUNTIME.md](../scripts/WASMTIME_RUNTIME.md)。选择执行架构不等于已经取得生产发布资格。

## 当前可执行范围

`command` 字段填写完整 Python 源码；省略 `candidate` 时仍按原有方式直接执行：

```json
{
  "command": "import json\nvalues = [2, 3, 5]\nprint(json.dumps({'total': sum(values)}))",
  "timeout": 30
}
```

DAG 中需要自动纠错时，把固定验收程序放入 `command`，把可修正的实现放入可选 `candidate`：

```json
{
  "command": "import json\nactual = candidate.add(2, 3)\nassert actual == 5\nprint(json.dumps({'total': actual}))",
  "candidate": "def add(a, b):\n    return a + b",
  "timeout": 30
}
```

`doneWhen.type=command_success` 的 `criteria` 保存完整固定 `command`。验收失败后，重规划保留该程序、验收条件和命名产出，只修正下一次调用的 `candidate`。旧调用及回执作为原版本证据保留；新输入以新动作执行。

`ManagedSandboxRequestFactory` 将 `command` 冻结为 owner-scoped CAS 中的 `input/main.py`，存在 `candidate` 时另存 `input/candidate.py`，不扫描或挂载宿主工作区。两段源码各自及合计均不超过 64 KiB UTF-8。WASI Python 先执行候选源码，再将公开的全局成员暴露为验收程序的 `candidate` 命名空间；例如可调用 `candidate.add(...)`。两段输入经 stdin 传递，输出通过有界 stdout/stderr 返回；任务和模型不能选择本机可执行文件、运行库、模块路径或摘要。

**候选实现与验收程序运行在同一 WASI/Python 信任域。命名空间分开只用于组织输入，不能防止候选代码篡改共享模块、内建对象或输出；冻结验收程序不构成独立可信 oracle。业务正确性仍需宿主独立预期值、隐藏检查或实际业务状态核验。**

| 能力 | 当前行为 |
| --- | --- |
| Python 计算、JSON 处理 | 使用已固定摘要的 WASI Python 及其内嵌标准库；支持程度取决于该 WASI 构建 |
| 输入 | `command` 与可选 `candidate`，含明确写入源码的数据；合计最多 64 KiB UTF-8 |
| 工作区与宿主文件 | 没有 WASI preopen，不授予宿主目录读写能力 |
| 环境与密钥 | 不继承环境变量，不向客体传递宿主密钥 |
| 网络、安装依赖、子进程 | 当前 profile 不提供相应能力 |
| `mvn`、`npm`、Node、系统 shell | 不能在此 profile 中执行；把这些命令放进 `command` 会作为 Python 源码处理 |
| 输出文件 | 不向客体开放文件发布；计算结果从 stdout/JSON 交给受控工具链处理 |

低层 `WasmtimeNativeRunner` 能编译原始 WASM/WAT，但智能体工具入口固定为上述 Python profile；没有开放任意模块上传或原生编译缓存反序列化入口。

## 隔离与资源语义

每次执行由独立子 JVM 加载已核验摘要的 Wasmtime 库与 Python 模块，监督器控制其生命周期。WASI 只获得本次冻结输入与自定义输出回调，不继承 stdio、环境、目录或网络授权。签名私钥留在主管进程，客体不能生成可信执行凭据。

**WASI 能力限制约束的是客体代码。当前 worker 子 JVM 仍以应用的操作系统身份运行，保有该身份的宿主文件与进程权限；如果 Wasmtime、WASI host 或运行时出现可利用漏洞，攻击可能越过客体边界访问宿主。当前实现不能称为已通过生产验收的敌对代码操作系统沙箱，`prod` 门禁保持关闭。**

当前固定上限为 20 亿 fuel、256 MiB WASM 线性内存、stdout/stderr 合计 1 MiB、最长 60 秒墙钟时间。调用方只能缩短时间预算。fuel 是 Wasmtime 的执行计量，不是 CPU 毫秒；线性内存限制不是整个 JVM、编译器或本机进程 RSS 限制。子 JVM 的堆上限也不能替代操作系统级内存配额。

监督器处理超时与取消时终止本次 worker，并等待确认退出；无法证明退出或清理完成时不生成成功凭据。WASM 边界依赖 Wasmtime、WASI host 实现和固定模块本身的安全性；独立 JVM 提供生命周期与故障分隔，不构成额外的操作系统权限沙箱。

## 闭环中的证据

1. **执行与发现错误**：真实 WASI 输出、非零退出、trap、fuel/内存/输出限制和超时进入托管执行结果；异常不能被普通成功文本覆盖。
2. **纠错与重规划**：模型应读取真实错误，保留冻结的 `command` 与原验收义务，修正下一次提交的 `candidate` 或调整计划。原失败操作保持原身份与原回执；修正后的执行使用新动作和新输入摘要，不改写历史结果。
3. **继续执行**：已知失败可进入现有恢复/重规划路径；结果 UNKNOWN 时只能依据持久关联观察原操作，不得重新派发来猜测结果。缺少可信终态、身份不匹配或混合文件副作用时继续隔离。
4. **执行验收**：CAS 输入摘要与签名回执绑定实际 `command`、`candidate` 及输出；协调器核验签名、任务身份、摘要和清理状态，规划器不能凭模型提供的 JSON、`exit_code=0` 文本或自报 success 铸造成功回执。当前调用核对两段输入，持久凭据复验读取原请求封存的候选版本。
5. **业务验收**：执行成功只证明这组输入完成运行。正确性必须另与宿主独立预期值、隐藏用例或实际业务状态比对；需要对修改后的交付版本重新验收。候选与验收程序的拆分没有解除项目代码测试门禁。

代码修复任务仍要求独立项目测试，`CodeValidationPolicy` 保持对实际测试运行器的保守识别。内联 `print('passed')`、`assert`、嵌入 `unittest` 或只打印测试命令，不能通过整个工作区的代码测试门禁。当前 profile 不读取工作区，因此不能证明 Java/Node 等项目已完成编译、测试或交付版本校验。缺少匹配的可信测试 profile 时，该项验收应保持未完成，不能降低为文件存在或口头说明。

## 安装与本地运行

在仓库根目录使用 Node.js 22 或以上执行：

```powershell
node scripts/setup-wasmtime-runtime.mjs
```

脚本仅下载并按固定 SHA-256 校验官方 Wasmtime 库和固定的第三方 WASI Python 模块，不启动 Docker 或运行下载的代码。安装完成后按脚本输出设置 `MINI_AGENT_WASMTIME_ENABLED`、`MINI_AGENT_WASMTIME_LIBRARY`、`MINI_AGENT_WASMTIME_LIBRARY_SHA256`、`MINI_AGENT_WASI_PYTHON_MODULE` 和 `MINI_AGENT_WASI_PYTHON_SHA256`。启动应用时禁止同时启用旧本机 VM 后端。

Wasmtime 本身不需要 MySQL 或 Redis。应用中的任务状态、动作账本和会话等能力仍由各自已配置的存储后端承担；WASM 不替代任务持久化。H2 集成测试不能证明 MySQL/Redis 部署、多应用实例恢复或分布式 fencing 已验收。

## 当前验证与剩余生产门槛

2026-12-01 本轮状态：**Windows 本机真实模型端到端闭环已验收通过；不具备生产发布资格。** 已复用本机原有 `mimo-v2.6-pro` 配置，密钥仅由本地计量代理读取，未写入报告。最新证据见 `live-xDEFGQ/report.json`；此前 FAIL 报告保留为历史记录。

| 验证项 | 实际结果与本机证据 |
| --- | --- |
| 全仓 Java 测试（恢复会话修复之前） | 1279 项，1198 passed / 81 skipped，0 failure/error；`.verify/20261201-wasmtime-final-tests-r3.log`。这是 `test`，不是全仓 `verify` |
| 恢复会话修复后的定向 Java 回归 | 50/50；`.verify/20261201-wasmtime-recovery-session-tests.log`。包括真实运行租约下的任务作用域、取消和 deadline，以及实际 PlanningLoop 失败交接 |
| 修复后 App 构建 | `package` 成功；`.verify/20261201-wasmtime-recovery-build.log` |
| 离线 Node 回归 | 284 项，283 passed / 1 skipped，0 failed；`.verify/20261201-compute-offline.log` |
| JSON 规划与恢复定向回归及打包 | 72/72；`.verify/20261201-compute-json-recovery-tests-build.log`，含 `package` 成功。该测试与随后真实报告绑定的源码、产物状态须以报告中的摘要为准 |
| MiMo 真实验收 | 最新 `.verify/_wasmtime-acceptance/live-xDEFGQ/report.json`：PASS；真实初次断言失败后完成图重规划、候选修正、原 command 重试、独立结果验收和 `DONE/SUCCESS`。`live-labC7P` 等 FAIL 报告仍作为历史失败样本保留 |

先前迭代（`.verify/_wasmtime-acceptance/live-wRu7qr/report.json`）验证了重规划循环改动：模型把不同验证错误在最多四次修正内收敛到可执行计划，真实 Wasmtime 初次候选也触发了断言失败。但该次 8 次模型请求总额度已在路由、编译、修正和首轮执行后耗尽，恢复诊断被代理拒绝；该报告还记录验收进行中源码变化，不能作为发布证据。后来的 `live-labC7P` 限制为最多 12 次请求、每次最多 2048 输出 token，累计观察 token 门限为响应后检查的 120000，且没有美元成本上限。运行报告保存在 `.verify/_wasmtime-acceptance/live-*/report.json`；以其中实际配额、白名单状态、原因码、执行回执检查和源码/JAR 身份为准。

最新代码修复还将应用运行时编译策略作为来源明确的结构化 JSON 提供，并要求规划器不要把这些平台协议复制成需要语义 judge 的用户业务约束。纯 WASI 离线计算使用新增的 `compute` capability，执行工具为 `sandbox_exec`，并允许受控的 `todo` 记账；不能把候选当成工作区源码或要求虚构路径。真实工作区代码仍由 `code` capability 和既有项目测试门禁约束。可用候选图若出现未见过的验证错误签名，允许继续有界修正；相同错误状态会提前停止。初始计划修正的瞬时模型格式错误可在既有预算内保留上一版真实图与校验报告继续尝试，坏图不得调度。每个候选仍需完整通过 `PlanValidator`、意图验证与恢复契约；此策略不会降低验收门槛。

此前 `live-QoXiZh` 已观察到初始候选在真实 WASI 中触发断言失败，但之后被误标为取消。根因为恢复模块拿规划存储键 `session#task` 查询按原会话 ID 登记的运行租约，误触发旧执行保护。当前已显式传入原始运行会话，用于调用前控制检查和调用后 token 记账；决策身份仍绑定原规划任务。定向测试同时保留了真实取消与超时行为。之后的 `live-labC7P` 已实际观察到失败后的修复、重规划与再次执行，但任务未到完成终态。

`live-labC7P` 使用旧版验收脚本：脚本将合法的 `todo` 证据提交误报为非预期工具调用，又把宿主输出比对与最终答复合并为一个诊断。脚本随后已将受限 `todo` 记账、独立输出比对和最终答复诊断分开；独立结果、最终答复、任务完成终态、真实失败恢复和固定程序仍全部是通过条件。新脚本的真实模型验收仍需重跑；旧报告保持 FAIL，`WAITING` 原因以进一步诊断为准。

本机 Windows x64 已执行原生 WAT/WASI Python 探针，覆盖输出捕获、空环境、宿主文件拒绝、fuel 耗尽、线性内存限制、输出上限、非零退出和缺少 `_start` 的拒绝。它们证明对应本机边界，不证明任意模型任务或其他平台均已通过。

相关验证入口：

- `WasmtimeNativeRunnerTest`：显式指定固定运行库及摘要后执行真实 native 合约；未配置时跳过。
- `WasmtimeExecutionClosureIntegrationTest`：真实 Wasmtime、子 JVM、CAS、签名和 H2 账本；失败后由测试代码提供修正源码，再执行并对照宿主预期值。此测试不能作为模型自主纠错的质量证据。
- `WasiExecutionGuidanceTest`、`WasiInlineValidationScopeTest`：工具参数协议与验收范围，防止把内联执行成功升级为项目测试通过。
- `node --test scripts/test-setup-wasmtime-runtime.mjs`：安装器边界；不执行下载的代码，不授予运行时发布资格。

Linux/macOS 已有固定版本及摘要的库安装路径，但必须在对应实际主机上完成库加载、WASI、资源限制、取消和进程恢复验收。Windows 本机执行通过也不等于三平台验收完成。当前没有鸿蒙运行时安装/验收路径；OpenHarmony 社区编译产物、JIT 权限和设备安全模式均不能从桌面平台结果推断。

目前 `WasmtimeSandboxConfiguration` 对 `prod` profile 明确拒绝启动。以下生产证据仍需完成，不能由配置开关或本地自签策略替代：

- 三平台实际运行、隔离边界、资源控制、超时/取消、宿主崩溃和恢复的独立验收；本机生成的 `LOCAL_RUNTIME_POLICY` 只表示本地开发信任策略。
- 固定 WASI Python 3.12.0 第三方构建的依赖与漏洞审查、维护和升级方案；当前版本不能仅凭摘要固定就视为已符合生产供应链要求。
- 操作记录的掉电持久性、跨进程并发与旧 worker fencing。当前文件记录可支持进程重启核对，原子替换不能单独证明断电持久化。
- 真实模型在冻结任务集中的自动诊断、修复、重规划、继续执行与独立业务验收：本轮 `live-xDEFGQ` 已同时取得初始失败、图重规划、修正后成功执行、独立结果和 `DONE/SUCCESS`；无进展有界停止、假成功、过期证据、丢回执、取消和重启恢复仍需作为独立场景继续验收。人工或测试代码预先给出修复不计为模型自主闭环。
- 工作区代码任务所需的可信文件输入与对应语言测试 profile，以及现有受控文件发布、上传/媒体等生产边界；不得借 WASM 接入解除无关的未完成门禁。

最终方案已经固定为 Wasmtime/WASI；当前生产完成度必须以实际测试报告和上述验收证据判断，不能由执行引擎选型或零退出码推断。
