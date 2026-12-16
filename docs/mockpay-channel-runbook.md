# MOCK 支付渠道与交易线运维手册

适用：`docs/java-line-closure-plan.md` 第 1 项落地后的 MOCK 支付渠道、回调 Inbox、退款异步状态机与渠道对账。

## 1. 服务与拓扑

| 服务 | 说明 | 端口 | 对外暴露 |
|---|---|---|---|
| `commerce-core` | 交易核心；调用渠道 HTTP API、接收渠道回调、处理退款与对账 | 8081 | 经 `quota-gateway` |
| `mock-payment` | 独立 MOCK 支付渠道进程（`foundation-app-mockpay`）；渠道侧 `mp_*` 表与独立 Flyway 历史 | 8091 | 否（仅 Compose 内网） |

- `mock-payment` 与核心共用 MySQL 实例的 `foundation` 库，但使用独立 `mp_*` 表与 `flyway_schema_history_mockpay` 历史表；不读写核心交易表。
- 渠道侧 Flyway 迁移：`foundation-app-mockpay/src/main/resources/db/mockpay-migration/`；核心迁移：`foundation-app-core/src/main/resources/db/migration/`（本项新增 V27、V28）。
- Compose 启动：`docker compose --profile apps up -d --build`（默认不发布 8091）。
- 健康检查：核心 `GET /actuator/health/readiness`（依赖 db、redis）；渠道 `GET /actuator/health/readiness`（依赖 db）。`mock-payment` 无 Redis/Kafka 依赖。

## 2. 关键配置

| 环境变量 | 核心用途 | 渠道用途 | 说明 |
|---|---|---|---|
| `BOOKFRIEND_PAYMENT_CHANNEL_SECRET` | 调用渠道的 HMAC 密钥 | 校验核心请求的 HMAC 密钥 | 生产必填、禁止 dev 占位值；dev 默认见 `application.yml` |
| `BOOKFRIEND_PAYMENT_CALLBACK_SECRET` | 校验渠道回调 HMAC | 回调签名 HMAC | 生产必填；与 channel secret 分开 |
| `BOOKFRIEND_PAYMENT_CHANNEL_BASE_URL` | 渠道基址，默认 `http://mock-payment:8091` | — | Compose 已注入 |
| `BOOKFRIEND_PAYMENT_CALLBACK_URL` | 渠道回调核心的地址，Compose 默认 `http://commerce-core:8081/api/payments/mock/callback` | — | 生产若为空且非 Compose 默认解析会启动失败；单机测试可用 `local.server.port` 回退 |
| `BOOKFRIEND_MOCKPAY_TEST_MODE` | — | 是否注册 `/channel/test/**` 测试控制接口，默认 `false` | 生产强制 false（true 会启动失败） |
| `BOOKFRIEND_MOCKPAY_PAY_URL_BASE` | — | 收银台链接基址，默认 `http://mock-payment:8091` | 仅展示用 |
| `BOOKFRIEND_MOCKPAY_CALLBACK_MAX_ATTEMPTS` | — | 渠道回调最大投递次数，默认 6 | 超过后进入 DEAD 并告警 |
| `BOOKFRIEND_MOCKPAY_RECON_CRON` / `BOOKFRIEND_MOCKPAY_RECON_LOOKBACK_HOURS` | 渠道对账定时与回调核对窗口 | — | 默认 `0 30 2 * * *` / 24h |
| `BOOKFRIEND_MOCKPAY_RECON_LEGACY_CUTOFF` | 覆盖 V27 安装时间作为历史数据 cutover | — | 默认取 `flyway_schema_history` 中 V27 的 `installed_on` |

### 协议要点

- 所有渠道 API（`/channel/**`）与回调都使用 HMAC-SHA256：`HmacSigner.canonical(method, target, timestamp, nonce, body)`，头为 `X-Payment-Timestamp`（epoch 秒）、`X-Payment-Nonce`（16–64 字符）、`X-Payment-Signature`；时间窗 ±300s；nonce 持久化去重（渠道侧 `mp_request_nonces`，核心侧 `pay_callback_nonces`）。
- `target` 为实际发送的 path + 可选 `?query`；回调签名的 target 固定为 `/api/payments/mock/callback`。
- 回调控制器先验签/时间窗 → 写 nonce → 解析 → 入 `pay_callbacks`（`verified=true`、`raw_payload`）→ 返回 200。HTTP 只表达“已接收”，业务应用由 worker 异步完成。

## 3. 部署与回滚

执行顺序（与收口计划一致）：

1. 本地/CI：`mvn -B -ntp verify` 全绿（含 `promtool test rules`）。
2. 服务器：`scripts/preflight-migration.sh`（旧/新 schema 双兼容；`BLOCK` 项必须清零）。
3. `scripts/backup.sh`（含 `foundation` 库全部表与上传/归档卷；`mp_*` 表在同一库内一起备份）。
4. 部署核心与新 `mock-payment` 镜像；核心与 `mock-payment` 共用 `foundation` 库但各自维护 Flyway 历史表，两者均配置 `baseline-on-migrate=true` + `baseline-version=0`，因此启动顺序任意：后启动一方会以 baseline 0 初始化自己的历史表再应用自身迁移（已有各自历史表时 baseline 不生效）。
5. 健康检查、smoke、只读核对（`scripts/audit-mockpay-recon.sql`、对账接口）。
6. 失败回滚：回滚应用 jar/镜像并恢复部署前备份；V27/V28 为兼容扩展（新增列/表/索引），应用回滚不要求立即回滚库结构，但需停止新渠道流量后按备份恢复。

新增环境变量（生产）：`BOOKFRIEND_PAYMENT_CHANNEL_SECRET` 必填；`BOOKFRIEND_PAYMENT_CALLBACK_SECRET` 已有必填。`scripts/env-secret.sh init-prod/check-prod` 已纳入 channel secret。

## 4. 故障处理

### 4.1 支付回调 DEAD / 积压

- 指标：`bookfriend_payment_callback_inbox_dead`、`payment_callback_inbox_oldest_age_seconds`、`payment_callback_inbox_dead_total`。
- 查询：`GET /api/admin/payments/callbacks?status=DEAD`（ADMIN/SUPPORT）；单条 `GET /api/admin/payments/callbacks/{id}` 查看 `lastError`、`attemptCount`、`signature*`、`payloadSha256`（接口不返回原始 payload）。
- 处理：定位原因（金额不一致、外部流水冲突、渠道配置/签名密钥错误、业务状态冲突等）→ 修复后调用 `POST /api/admin/payments/callbacks/{id}/replay`（ADMIN，body 可带 `{"reason":"..."}`）；重放重置 `attemptCount=0/RETRY` 并写 `CALLBACK_REPLAY` 审计。历史 `verified=false` 行不允许重放。
- 积压告警（>5 分钟）先检查核心 worker 是否运行（`bookfriend.payment.callback.poll-ms`，默认 250ms）及数据库可用性；不要直接改表。

### 4.2 退款 UNKNOWN

- 退款渠道返回超时/未知/渠道不可用时进入 `UNKNOWN`，不扣减 `refunded_cents`、不写成功账本；`RefundChannelQueryWorker` 按 `nextQueryAt` 指数退避查询，并在超时后按渠道状态收口。
- 指标：`bookfriend_refund_unknown_aged > 0`（超过 `unknown-alert-after-minutes`，默认 10 分钟）。渠道查询成功后统一走幂等 `applyRefundSuccess`（`payments.addRefunded` + 支付退款账本 + claw + outbox + audit + markRefunded）。
- 人工处理：先用只读 SQL 查看 `pay_refunds.last_error/channel_refund_no/next_query_at` 与 `pay_refund_attempts`；确认渠道侧状态（`GET /channel/refunds/by-merchant/{refundNo}`，需 HMAC）后等待 worker 自动收口。不要把 UNKNOWN 手工改 SUCCEEDED；确需人工处置须走审计流程（收口计划第 2/3 项将补管理端核销/调账）。
- `claw` 不足（用户已消耗额度）会记录 `last_error` 与 `refund_claw_insufficient_total`，退款仍按资金事实成功；对账会暴露 `refundClawConsistency` 差异，按人工追偿/调账流程处理。

### 4.3 渠道对账 MISMATCH

- 手动触发：`POST /api/admin/payments/mockpay-recon/run`（ADMIN，`scope` 默认 manual）；查看 `GET /api/admin/payments/mockpay-recon/latest` 或 `/reports/{id}`；列表 `/reports?limit=20`。
- 差异清单（`diff_json.checks`）包含 `payment*`、`refund*`、`callback*`、`legacy*`：
  - `paymentMissingCore`/`refundMissingCore`：渠道有、核心无——先确认是否绕过核心直接调渠道或核心库被清；
  - `paymentSuccessMismatch`/`paymentSuccessTxnMismatch`/`refundStateMismatch`：状态或流水不一致——优先检查回调是否 DEAD/丢失，可用 `POST /api/admin/payments/{paymentNo}/sync` 或 `POST /api/admin/payments/channel-sync/run` 补偿后再对账；
  - `callbackMissing`/`callbackNotProcessed`/`callbackDead`：渠道已投递但核心箱缺失/未处理/死信——按 4.1 重放或检查 worker；
  - `legacyPaymentsIgnored`/`legacyRefundsIgnored`：V27 cutover 前无渠道关联的历史数据，信息项不计 MISMATCH；
  - `channelCall`：拉取渠道失败（报告 `MISMATCH`，`detail.kind` 标明 TIMEOUT/UNAVAILABLE 等）——先恢复渠道再重跑。
- 只读审计脚本：`scripts/audit-mockpay-recon.sql`（最近报告、支付/退款关联、回调状态、DEAD、未关联 SUCCEEDED 退款）。
- 不要通过改 A 表迁就 B 表；对账报告是差异清单，修复后必须重跑至 `OK`。

### 4.4 渠道不可用与恢复

- 现象：`createIntent`/`pay`/`mock-confirm` 返回 503 `UNAVAILABLE`；本地支付单保留为 `INITIATED`（或 `PAYING`）且 `channel_status=UNKNOWN`；退款进入 `UNKNOWN`。指标 `payment_channel_unknown_total`、`payment_channel_call_total{outcome=...}` 上升，`PaymentChannelDegraded` 告警。
- 数据库不可用：核心支付/退款 API 的连接/超时/瞬态锁异常返回 503 `UNAVAILABLE`（fail-closed，不产生半截状态）；回调入箱返回 503 且不写 nonce/inbox，渠道按重试策略重新投递；恢复 MySQL 后按正常重试/查询补偿收口。
- 恢复：
  - 支付：`PaymentChannelSyncJob`（`bookfriend.payment.channel-sync.poll-ms`，默认 5s）按 `channel_payment_no`/商户单号查询渠道并补偿；也可人工 `POST /api/admin/payments/{paymentNo}/sync` 或批量 `POST /api/admin/payments/channel-sync/run`；或以同一 `Idempotency-Key` 重放 `createIntent`/`pay`（渠道创建幂等）。
  - 回调：渠道恢复后按重试/DEAD 机制投递；核心按 4.1 处理。
  - 退款：worker 自动按 `nextQueryAt` 查询或重试 `createRefund`（同一 `merchantRefundNo`，渠道幂等）。
- 渠道故障期间不要手工生成支付成功/退款成功状态；所有资金状态以渠道查询或回调事实为准。

### 4.5 渠道进程 / 密钥问题

- 启动失败：prod profile 下 channel/callback secret 为空或占位值、`test-mode=true`、`BOOKFRIEND_PAYMENT_CALLBACK_URL` 为空（核心）都会 fail-fast；按日志补齐环境变量。
- 回调 401：检查两端 `BOOKFRIEND_PAYMENT_CALLBACK_SECRET` 是否一致、服务器时间是否偏差超过 300s、是否重复 nonce；渠道重试会生成新 nonce。
- 渠道请求 401：检查 `BOOKFRIEND_PAYMENT_CHANNEL_SECRET` 一致与时间同步。
- 回调 503：核心 nonce/inbox 存储不可用（DB 不可用）——恢复 MySQL 后渠道重试会自动重投。
- 对账/渠道查询接口需要 HMAC；生产不暴露 8091，禁止将 `mock-payment` 端口映射到公网，禁止生产开启 `BOOKFRIEND_MOCKPAY_TEST_MODE`。

### 4.6 取消 / 支付并发与关单语义

- **支付处理中拒绝取消**：支付单为 `PAYING` 时，`POST /api/orders/{id}/cancel` 返回 409（`STATE_CONFLICT`）；`ORDER_TIMEOUT` 关单也会跳过该订单，等渠道结果收口后在下一轮关闭。渠道返回失败/过期后支付单变为 `FAILED`/`EXPIRED`，用户可再次取消。
- **取消成功后禁止确认支付**：取消在同事务内关闭订单与未支付的活跃支付单（`INITIATED`，`failed_reason=ORDER_CANCELLED`）；之后 `mock-confirm`、`pay`（含同一 Idempotency-Key 重放）返回 409。对已成功支付单的历史幂等重放仍返回 `SUCCEEDED`。
- **超时关单**：`ORDER_TIMEOUT` 关闭订单时同时关闭未开始的活跃支付单（`failed_reason=ORDER_TIMEOUT`）；`PAYING` 订单本轮跳过，待支付过期（`PaymentTimeoutJob`）或渠道收口后下一轮关单。
- **渠道同步回退**：本地 `PAYING` 但渠道仍为 `INITIATED`（确认未送达/未开始）时，`PaymentChannelSyncJob`/`POST /api/admin/payments/{paymentNo}/sync` 将本地回退为 `INITIATED`，取消与重试确认随即恢复可用；渠道 `PAID` 则以渠道为准入账，渠道 `FAILED`/`EXPIRED` 对应置失败/过期。已关单订单上残留的活跃支付单会被同步任务置 `CLOSED`。
- **迟到资金补偿**：取消或超时后渠道才发生成功（回调/主动查询）时，支付单允许迟到转 `SUCCEEDED`、订单保持 `CLOSED`，并自动创建 `LATE_PAYMENT_AUTO_REFUND` 退款；该路径不由用户确认 API 触发。
- 运维排查：取消返回 409 且支付长期 `PAYING` 时，检查 `payment_channel_sync_total`、`pay_payments.channel_status/last_channel_sync_at` 与渠道侧状态；渠道恢复后等待 sync job 或以同一 Idempotency-Key 重试确认，必要时调用 admin sync 手动收口。

## 5. 测试与验收

- CI：`mvn -B -ntp verify`（含 `foundation-app-mockpay` 与核心全部 `*IT`）+ `promtool test rules monitoring/alerts.test.yml`。
- 关键测试：
  - `foundation-app-mockpay`：`MockPayChannelFlowIT`（21 场景，Testcontainers + JDK HttpServer 回调接收端）、`MockPayTestModeDisabledIT`；
  - 核心：`MockPayChannelFlowIT`（真实 mockpay 子进程 + 核心 `RANDOM_PORT` 全链路）、`MockPayUnavailableFlowIT`（渠道不可用/重启恢复）、`CallbackInboxFlowIT`（入箱/nonce/重试/DEAD/重放/租约恢复）、`RefundChannelFlowIT`（退款状态机/UNKNOWN/并发）、`MockPayReconFlowIT`（对账/篡改/权限）；
  - 既有 `PurchaseFlowIT`、`P0HardeningFlowIT`、`RefundPricingFlowIT` 等已适配异步状态机与等待 helper。
- 本地无 Docker 时可跑 `mvn -B -ntp test`（仅 `*Test`）；`*IT` 由 CI/带 Docker 环境执行。`foundation-app-mockpay` 的 IT 支持 `MOCKPAY_IT_JDBC_URL/Username/Password` 指向本机 MySQL 以便无 Docker 调试（见 `MockPayItSupport`）。
