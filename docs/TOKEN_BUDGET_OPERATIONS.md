# Token 账务部署与人工核对

当前可部署形态是可信 App 执行服务器调用模型、Account 维护用户额度账本。浏览器或桌面通过自己的用户会话访问 App。Account、MySQL、Redis 和服务管理接口放在私网，跨主机连接使用 TLS 或受保护的内部通道；公网入口由 HTTPS 反向代理承担。

本仓库没有 Compose 服务编排文件。现有入口为 `scripts/run-app.sh`、`scripts/run-app.ps1`、`scripts/start-account.sh`，以及 `scripts/systemd/` 中的服务模板。若部署方自行编写 Compose，分别通过服务的 `environment`、`env_file` 或秘密管理系统注入下表变量，不要把整份服务器环境文件挂载给桌面客户端或前端容器。

## 1. 凭证对应与启动

每把 key 独立生成，至少 32 字节；internal、billing、admin 的值必须互不相同。`.env.example` 只有占位符，必须替换后才可启动 prod。不要把真实凭证提交到仓库。

| 用途 | Account 环境变量 | 可信 App 环境变量 | 请求头 |
|---|---|---|---|
| 普通服务间访问 | `ACCOUNT_INTERNAL_KEY` | `ACCOUNT_INTERNAL_KEY`，与 Account 相同 | `X-Account-Internal-Key` |
| 预占、结算、释放与已计费统计标记 | `ACCOUNT_BILLING_KEY` | `CLOUD_ACCOUNT_BILLING_KEY`，与 Account billing key 相同 | `X-Account-Billing-Key` |
| 配额管理及人工核对 | `ACCOUNT_ADMIN_KEY` | `CLOUD_ACCOUNT_ADMIN_KEY`，与 Account admin key 相同 | `X-Account-Admin-Key` |
| 记忆令牌加密 | `ACCOUNT_MEMORY_TOKEN_KEY` | 按记忆服务部署说明配置；不参与 Token 结算 | 无账务请求头 |

App 的 billing/admin 变量未定义时，会分别回退到同名 `ACCOUNT_BILLING_KEY`、`ACCOUNT_ADMIN_KEY`，方便同一宿主机使用 `.env`。分主机或 systemd 部署建议使用明确的 `CLOUD_ACCOUNT_*` 名称，避免误把全部 Account 配置分发给其他服务。key 名称中的 `CLOUD` 不表示可以发送到客户端。

服务器环境文件示意，尖括号内容均需替换，不是可用凭证：

```dotenv
# /etc/miniagent/account.env
ACCOUNT_INTERNAL_KEY=<独立生成的internal-key>
ACCOUNT_BILLING_KEY=<独立生成的billing-key>
ACCOUNT_ADMIN_KEY=<独立生成的admin-key>
ACCOUNT_SIMULATED_PAYMENT_ENABLED=false
```

```dotenv
# /etc/miniagent/app.env
ACCOUNT_BASE_URL=https://account.internal.example
ACCOUNT_INTERNAL_KEY=<与Account internal-key相同>
CLOUD_ACCOUNT_BILLING_KEY=<与Account billing-key相同>
CLOUD_ACCOUNT_ADMIN_KEY=<与Account admin-key相同>
ACCOUNT_SIMULATED_PAYMENT_ENABLED=false
```

还需按 `.env.example` 配置数据库、Redis、JWT 和模型密钥等生产必需项。用秘密管理系统或仅管理员可读的环境文件交付密钥。systemd 的 App、Account 模板分别读取 `/etc/miniagent/app.env`、`/etc/miniagent/account.env`。shell/PowerShell 启动入口读取仓库旁的 `.env` 并传递给 Java 子进程，缺少账务 key 时会先报出变量名；prod 启动校验继续检查长度、已知开发值和 key 分离。

Account 和 App 的数据库及 Flyway 历史都必须持久化和备份。先在测试 MySQL 完成迁移及备份恢复演练，再升级 Account 和 App。Account 账务迁移为 V13–V16，App 意图及统计标记迁移为 V47/V48。直接运行 JAR 也必须使用 `prod`，不能通过 `dev` 绕过生产校验。

桌面环境不得配置 `ACCOUNT_BILLING_KEY`、`ACCOUNT_ADMIN_KEY`、`CLOUD_ACCOUNT_BILLING_KEY` 或 `CLOUD_ACCOUNT_ADMIN_KEY`；`application-desktop.yml` 将 billing/admin 属性固定为空。桌面未配置 Account 的 BYOK 模式不使用此账本。桌面云登录后在本地调用模型，目前因没有可信 billing 凭证会拒绝执行；需要可信服务器执行路由或单独验收的 BYOK 策略，不能通过下发服务器 key 解决。

## 2. 正常账务与故障处理

App 在调用模型前独立事务写入 `agent_model_budget_operations`，Account 确认预占后才开始模型请求。响应包含 usage 时按真实 Token 结算，差额退回可用额度。实际消耗超过估算时仍完整入账，后续调用按剩余额度拦截；当前预占是保守字节估算加输出上限，不能当作逐模型 tokenizer 校准后的精确上界。

明确没有发生计费的拒绝会释放预占。网络中断、进程退出或 provider 未提供 usage 时保留 `UNCERTAIN`；不可因等待时间长就自动退款。结算或释放的远程调用失败后，App 从持久化意图重试。统计上报与权威结算分开，费用和时延明细的投递完整性不等同于账本完整性。

只读排障可以检查 App 的待处理状态：

```sql
SELECT request_id, local_user_id, account_user_id, reserved_tokens,
       actual_tokens, state, updated_at_ms
FROM agent_model_budget_operations
WHERE state <> 'DONE'
ORDER BY updated_at_ms;
```

不要直接修改状态或删除预占记录。`request_id` 是账本幂等键；同一次请求的重试必须保留它。Account 不可达或回执不匹配时，新模型请求拒绝执行；恢复服务连接并观察重试，不能临时清空 Account 地址来绕过计费。

## 3. 管理员查询、核对和审计

优先使用 App 管理 API，携带有效的 `Authorization: Bearer <管理员会话>`。这些路径要求 `SYSTEM_ADMIN`，App 负责映射本地用户 ID 并附上服务管理 key。服务 key 不应写入浏览器请求。

| 动作 | App API |
|---|---|
| 找用户及其本地 ID | `GET /api/admin/users` |
| 查询该用户待核对预占 | `GET /api/admin/users/{localUserId}/token-budget` |
| 提交人工核对 | `POST /api/admin/users/{localUserId}/token-budget/{requestId}/reconcile` |
| 查看该请求审计 | `GET /api/admin/users/{localUserId}/token-budget/{requestId}/audit` |
| 设置每日 Token 上限 | `PATCH /api/admin/users/{localUserId}/quota` |
| 查看本人额度 | `GET /api/me/token-quota`，携带该用户会话 |

待核对列表最多返回最早的 100 条 `RESERVED`/`UNCERTAIN` 记录，包括 requestId、Account userId、预占数、创建时间、日期与年龄。处理后再次查询即可继续处理后续记录。API 路径始终使用 App 的 localUserId；返回值中的 Account userId 可能不同，不要混用。

核对步骤：先确认请求已停止，再根据 provider 的账单、请求日志或明确的拒绝记录确定实际 Token。无法确定实际消耗时保留预占并记录事件，不能凭界面未收到答案判定零消耗。

人工核对请求体示例：

```json
{
  "actualTokens": 1250,
  "reason": "工单 INC-2026-001，provider 日志经人工确认该次调用共1250 Token，证据已归档"
}
```

App 自动从管理员会话记录操作者，不接受前端指定 actor。`actualTokens` 必须非负，`reason` 必填且不超过 1000 字符。确认完全未产生消耗时提交 `actualTokens: 0`，以零结算解除整笔预占；零结算状态为 `SETTLED`，不是删除记录。

同一 requestId 重复提交相同 actualTokens 按幂等成功处理，只保留首次核对审计。已结算后提交不同用量会拒绝；已释放请求也不能再次结算。审计保存原状态、实际用量、操作者、原因和时间。审计写入与结算处于同一事务。核对后重新查询额度和审计，确认预占归零且只扣一次实际消耗。

App 维护窗口内，可由受控运维进程直连 Account 私网管理 API，携带 `X-Account-Admin-Key`：

| 动作 | Account API |
|---|---|
| 查询待核对列表 | `GET /api/membership/admin/token-budget/pending?userId={accountUserId}`，省略 userId 可查全局最早100条 |
| 人工核对 | `POST /api/membership/admin/token-budget/reconcile` |
| 查询审计 | `GET /api/membership/admin/token-budget/audit?userId={accountUserId}&requestId={requestId}` |

Account 核对请求体另需 `userId`、`requestId`、`actor`、`actualTokens`、`reason`。直连时 actor 应来自受控运维身份，并在事件工单中留存调用证据。普通 device token 和 internal key 不能替代 admin key。不要把正常的 billing `release` 端点作为人工退款入口。

## 4. 支付与上线边界

`POST /api/membership/pay-callback` 当前固定返回 503，真实支付未启用。模拟支付是演示开关，App 和 Account 均需显式开启；prod 启动校验拒绝启用模拟支付。模拟结果不能作为收款证明。

启用真实收款前仍需接入具体渠道，验证签名、支付成功状态、订单、金额、币种与交易幂等，并完成渠道沙箱、退款及账单核对验收。当前 Token 预占/结算闭环不代表真实充值渠道已经上线，也不替代真实 MySQL、跨副本、负载、备份恢复和 provider 计费行为的验收。
