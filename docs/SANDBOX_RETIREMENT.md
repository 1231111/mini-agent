# Docker 沙箱退役记录

更新日期：2026-11-29

Docker 已从任务代码沙箱运行路径中移除。Linux bubblewrap/systemd 后端已在专用 WSL2 Ubuntu 发行版通过真实进程验收，但这不等同于独立 Linux 主机或生产环境验收；Windows 与 macOS 后端仍不存在。因此目前没有任何平台可宣称已完成生产级任意不可信代码隔离，不能使用宿主 shell、普通子进程或另一个容器 CLI 作为隐式回退。

代码与配置行为如下：

- 删除 Docker CLI runtime 实现与真实 Docker Engine 验收用例；应用启动、readiness、孤儿回收和任务执行路径不会调用 Docker。
- `AGENT_SANDBOX_MODE` 默认值是 `disabled`。遗留配置 `mode=docker` 会被拒绝。`mode=test` 只允许测试注入 fake runtime，生产 readiness 拒绝该模式。`linux-bwrap` 仅允许显式 Linux opt-in，并要求 bubblewrap、user systemd、cgroup v2 等 live probe 成功；实现和单测不等于平台验收。
- 关闭沙箱不会阻止普通生产 readiness；它只关闭 `sandbox_exec`。宿主 `exec_command` 仍遵守 `exec-policy=block`，没有自动回退路径。
- 自主任务 live runner 记录 `NOT_RUN / DOCKER_SANDBOX_RETIRED`，独立候选代码检查器直接失败关闭，不读取模型密钥，也不执行候选代码。

Linux 实验后端使用 user/PID/network/IPC/UTS namespace、只读临时根、私有 workspace/tmpfs、seccomp 和 systemd cgroup 限额，并把回执绑定到输入快照和清理结果。生产 readiness 仍明确拒绝此实验模式。已完成的 WSL2 实机用例证明这些隔离条件在本次 Ubuntu 发行版和 WSL2 内核上的具体行为；它们没有覆盖独立 Linux 主机、内核逃逸、JVM 崩溃或服务管理器崩溃。Windows/macOS 原生后端与跨平台发布验收仍待完成。Podman/OCI CLI 替换没有被实现或认可为等价迁移。

Windows AppContainer 本轮只做了 `%TEMP%` 下的 JNA 探针，没有加入产品代码。探针证明了 AppContainer token、受限文件访问、无网络 capability、Job Object 资源控制和子进程终止；但 AppContainer/Job Object 无法单独对可写 NTFS 工作区施加硬字节上限，NTFS 按卷配额还需要运维预配置。为避免任务通过写满宿主磁盘造成拒绝服务，本轮不启用这个后端。可行方向是经验证的每任务 VM/有上限虚拟磁盘，或受管的硬配额卷；没有这些条件时 Windows 代码执行保持关闭。macOS 的 Seatbelt (`sandbox-exec`) 可做低威胁命令级约束，但该接口已弃用；App Sandbox 是静态应用权限而非逐任务隔离。生产强隔离需要每任务可销毁 VM，并在受支持的 macOS 设备上做实机攻击性验收。

本轮没有调用 Docker CLI、启动 Docker 容器或拉取镜像；运行期间仅 `MiniAgentSandboxAcceptance` WSL2 发行版处于运行状态，未启动 Docker Desktop WSL 发行版。验收环境为 Ubuntu 26.04.1、WSL2 内核 `6.18.33.2-microsoft-standard-WSL2`、bubblewrap 0.11.1、cgroup v2、以 root 运行的 systemd user manager 和 Java 21。`LinuxBubblewrapBackendTest` 与 `LinuxBubblewrapLiveAcceptanceTest` 合计 **10/10 passed、0 skipped**。四项真实用例覆盖私有快照与宿主文件不可见、根/输入只读和工作区不回写、user/PID/network/IPC/UTS namespace、IPv4/IPv6 socket 与 namespace syscall 拒绝、cgroup 限额证明、输出超限终止、超时清理，以及过期 journal 对孤儿 service/cgroup 和暂存目录的回收；验收结束后未发现残留 `miniagent-sandbox-*` service。

`mini-agent-common` 与 `mini-agent-tools` 在 WSL2 的全量测试合计 **227 tests，0 failures，0 errors，9 skipped**；9 个跳过项属于 `LocalOnnxEmbeddingModelTest`（4）和 `BrowserServiceHeadlessContractTest`（5），不是 Linux 沙箱 live suite。Windows 本机的 5 个沙箱契约测试类 **35/35 passed**；生产 sandbox readiness 配置测试在 Windows 和 WSL2 上都为 **4/4 passed**，确认 `linux-bwrap` 仍被生产启动检查拒绝。WSL2 的实机隔离证据不能替代独立 Linux 主机验收。更早的全仓验证结果不作为本轮 Linux 后端的验收凭据。

在配有 user systemd session 和 cgroup v2 delegation 的 Linux 环境中，可用以下命令启动真实进程验收；需要 bubblewrap、Python 3 与 GNU coreutils：

```sh
export MINI_AGENT_RUN_LINUX_SANDBOX_ACCEPTANCE=true
export XDG_RUNTIME_DIR="/run/user/$(id -u)"
export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
mvn -pl mini-agent-tools -am \
  -Dtest=LinuxBubblewrapBackendTest,LinuxBubblewrapLiveAcceptanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

该 live suite 检查上述隔离条件，并验证超时后的 transient systemd service 与 cgroup 清理。当前 WSL2 运行记录不代表其他 Linux 主机已经通过；这些用例本身也不能替代独立的逃逸与崩溃攻击性验收。

上述结果证明 Docker 已退役，并证明受测 WSL2 环境中的指定 Linux 隔离和清理行为；不证明操作系统隔离能够抵御未知内核漏洞或所有恶意输入。Linux 后端仍需独立 Linux 主机验收、输出超限和资源耗尽测试、JVM/服务管理器崩溃后的孤儿回收、恶意逃逸评估；Windows/macOS 原生后端也尚未实现。完成这些工作前，`sandbox_exec` 仍未达到跨平台生产/工业级闭环，生产 readiness 继续拒绝启用 `linux-bwrap`。
