# 受控数据层集成测试

`node scripts/run-data-integration.mjs` 在本机 Docker Engine 中创建独立 MySQL 8.4 和 Redis 7.4 测试容器，并运行下面四组 JVM 测试：

- `DbActionJournalMySqlConcurrencyTest`：app 全量 Flyway 迁移、多个数据库客户端竞争、持久回执/事件及 CAS。
- `DbSharedAskPersistenceMySqlIntegrationTest`：共享审批、原始 waiter 单次消费、参数绑定、撤销/过期及重启边界。
- `RedisTaskConcurrencyRedisIntegrationTest`：真实双客户端锁、配额、续租、自然过期及旧 token fencing。
- `ProductionMySqlAccountMigrationTest`：account Flyway 迁移链。

运行需要 Node.js 22、JDK 21、仓库 Maven wrapper 和当前账户可访问的本机 Docker Engine。运行器只接受本地 Unix socket 或 Windows named pipe，不接受 TCP、SSH 或远程 Docker context；它不会启动 Docker Desktop。默认镜像为 `mysql:8.4`、`redis:7.4-alpine`，可用 `--mysql-image` 与 `--redis-image` 指定本地镜像标签或镜像 digest。启动前解析为不可变 image ID，并将实际 ID 写入证据。镜像缺失时会显式拉取；这些镜像只作为数据库测试基础设施，不是代码执行沙箱。

```powershell
node scripts/run-data-integration.mjs --list
node scripts/run-data-integration.mjs --timeout-ms 1800000
node scripts/run-data-integration.mjs --mysql-image mysql:8.4 --redis-image redis:7.4-alpine
```

每次运行创建 `.verify/_data-integration/<随机 UUID>/`。可通过 `--evidence-parent <目录>` 指定证据父目录；最终运行子目录总是全新创建。运行器使用随机容器名、schema、密码及 ownership labels，端口由 Docker 动态分配且必须仅绑定 `127.0.0.1`。它将真实测试端口和密码通过本轮 Maven 子进程环境注入，不读取应用的 `DB_URL`、Redis 或模型配置，不保存密码配置文件。控制台只输出进度与证据位置；Maven 日志先在内存中脱敏再保存，保留的 Surefire 输出也会检查并脱敏。

Maven 按 app 与 account 分组执行，报告分别保存于 `reports/<module>/`。运行器在创建依赖前写入不可覆盖的 `manifest.json`，其中包含随机 run ID、开始时间，以及相关六个模块的 `src/`、模块 `pom.xml` 和根 `pom.xml` 的 SHA-256 摘要。它将 run ID 作为 `miniagent.data-integration.run-id` 系统属性传给 Maven，验收时要求每份 Surefire XML 包含同一个 run ID、报告修改时间不早于开始时间、源码摘要仍然一致。不同轮次或源码发生变化的旧报告不能满足本轮验收。

运行器从固定四个类的当前简单 `@Test` 方法提取执行集合；零测试、缺报告、漏方法、重复方法、任一 skipped/failure/error 或 Maven 非零退出码都导致失败。XML 验证不解析 DTD 或外部实体，要求实际 `testsuite` 根及直接的 `testcase` 元素；注释和 CDATA 中的伪造标签不能替代执行记录。若以后改成参数化/动态测试，方法发现会失败关闭，需要显式扩展运行器后再验收，不能静默降低测试计数。

独立 CI 已提供 MySQL/Redis 时，必须先准备本轮 manifest，再把返回的 run ID 传入本次 Maven 构建，最后核验同一 manifest。每次使用全新 manifest 路径，已存在的 manifest 不会被覆盖。例如 Bash CI：

```sh
manifest="$RUNNER_TEMP/data-integration-$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT.json"
run_id=$(node scripts/verify-data-integration-reports.mjs --prepare --manifest "$manifest")
./mvnw -B -ntp verify "-Dminiagent.data-integration.run-id=$run_id"
node scripts/verify-data-integration-reports.mjs --manifest "$manifest"
```

该构建还必须显式设置测试的 `MINIAGENT_SCHEMA_TEST=true`、`MINIAGENT_REDIS_TEST=true` 及受控测试服务的 `SCHEMA_DB_*`、`SCHEMA_DB_ADMIN_*`、`SCHEMA_REDIS_TEST_*` 环境变量。凭据值只通过 CI secret 或环境变量提供，不应拼入 Maven 参数。`--prepare` 的标准输出只有随机 UUID，适合赋给 shell 变量；该命令不启动 Docker 或 Maven，也不读取服务密钥。

核验器默认读取四个类各自的 `<module>/target/surefire-reports/`，并校验本轮 run ID、时间和源码集合。它不再把“全新 CI workspace”当作报告新鲜度证据。文档和 CI workflow 不在源码摘要集合中；Java 源码、资源和 Maven 构建文件在 prepare 之后变化会使验证失败。

检查本地运行器的一次独立报告可用：

```sh
node scripts/verify-data-integration-reports.mjs --evidence-dir .verify/_data-integration/<本次 UUID>
```

`--evidence-dir` 会读取该运行目录自带的 `manifest.json`。若 `summary.json` 已标记该轮失败，独立核验器不能把它重新报告为通过。

收到 SIGINT/SIGTERM、超时、启动或测试失败都会进入清理。即使父进程已经退出但后代仍持有输出管道，进程回收也有明确截止时间；无法确认进程树终止时会关闭本轮管道、报告失败，不会无限等待。清理前重新读取并核对 container ID、name、image ID 和两项 ownership label，仅删除本次创建的容器及其匿名卷。检查失败会保留资源、报告清理失败并返回非零退出码；不会删除未知容器。突然断电、操作系统强杀或 Docker daemon 不可达仍可能留下资源，`summary.json` 的 run ID 与资源记录用于人工核对。不要按名字前缀批量清理。

本轮证据子目录以 `0700` 模式创建；实际权限仍取决于宿主操作系统。报告读取与脱敏逐级拒绝 symlink/junction，并重新核对根目录和报告文件身份。脱敏只处理选定四个类的 XML 和文本报告，不递归改写任意输出树。任何清理或报告最终化失败都会使本轮状态为失败。

可选的双应用进程验收使用同一轮全新 MySQL/Redis 测试容器：

```powershell
node scripts/run-data-integration.mjs --app-jar mini-agent-app/target/mini-agent-app-0.0.1-SNAPSHOT.jar --java "C:/Program Files/Eclipse Adoptium/jdk-21.0.11.10-hotspot/bin/java.exe"
```

此选项要求显式提供 fat JAR 和 JDK，不读取用户的应用配置或生产凭据。它在两个独立 Java 进程、两个独立 home 与 loopback 端口上启动应用，使用本轮随机 MySQL schema、Redis 测试服务和临时签名密钥；模型 URL 固定到本机拒绝 trap。它检查 A 创建的用户与会话能被 B 使用，B 注销的 Redis 会话会在 A 被拒绝，强制结束 A 后 B 仍能服务，并重启 A 验证共享数据恢复。每次结果写入 `two-app-processes/report.json` 并包含 fat JAR 摘要；模型请求数必须为零，子进程必须确认退出，否则整轮失败。用户名、密码和 token 不写入报告。

```powershell
node scripts/run-data-integration.mjs --help
node --test scripts/test-data-integration.mjs
```

双进程验收**不**证明任务 claim 原子性、过期 worker fencing、MySQL/Redis 实例故障转移、任务继续执行、VM 清理、生产 TLS/密钥部署或备份恢复；它也不代替上述专用验收。基础数据套件默认仍只测数据库客户端，需显式传入 `--app-jar` 与 `--java` 才会启动应用。

该套件证明受测 MySQL/Redis 行为，不能替代真实 sandbox provider、Windows/macOS/Linux 隔离验收、外部副作用权威读回、模型任务质量/费用评测或生产故障演练。它不产生工业 GA 认证。
