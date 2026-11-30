# 代码沙箱状态与历史验收

**生产代码沙箱仍未完成。** Docker 已退出任务代码沙箱运行路径；旧 `mode=docker` 被拒绝，默认 `sandbox_exec` 关闭，不回退到宿主 shell 或普通容器。关闭该功能不会单独阻止其他服务的 readiness，但不能因此声称具备不可信代码执行能力。

当前 `sandbox/spi` 包含 provider、隔离策略、签名回执、平台验收证据与 Ed25519 公钥验证契约。其 Registry 在新派发前检查验收证据有效性与信任状态，并要求原请求绑定和验签后才接受终态。它仍未接入真实生产 provider、生产信任根、Spring/readiness 和 `sandbox_exec`；契约或密码学测试不能证明真实隔离。

Linux bubblewrap/systemd 是实验后端，生产 readiness 仍拒绝启用；Windows 与 macOS 生产后端尚未实现。用户选择通过环境变量和受控 CI runner 接入，但当前尚未配置真实受控 sandbox endpoint 或 Mac runner。发布前还需在各目标平台验证独立执行环境、CPU/内存/进程/磁盘和输出上限、网络与路径隔离、超时取消、崩溃后的资源回收、可信回执与攻击性逃逸场景。未通过的能力保持关闭。

本任务的较早批次曾在特定 WSL2 Ubuntu 环境运行 Linux bubblewrap 测试，记录了 **10/10、0 skipped**，另有 Windows 契约测试及本地探针。这些是对应当时源码、内核和配置的历史证据；后续源码已变化，不能作为当前工作树、独立 Linux 主机或 Windows/macOS 生产隔离通过的凭据。也不能依据旧容器沙箱结果声称当前沙箱通过。

如需重新运行 Linux 实验测试，必须在具备 user systemd、cgroup v2 delegation、bubblewrap、Python 3 和 GNU coreutils 的隔离 runner 上显式启用相应测试，并保存源码身份、配置、环境版本、报告和清理结果。独立平台及真实故障注入仍须另行验收。

代码沙箱与文件副作用隔离是不同能力：生产严格文件安全模式目前也在派发前拒绝文件写入；兼容模式的路径写入存在 TOCTOU 和跨执行目标隔离缺口。详见[副作用设计](effect-ledger-design.md)。
