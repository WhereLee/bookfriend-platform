# Java 交易线收口计划

## 0. 范围、前提与完成定义

### 0.1 前提

- **MOCK 支付就是最终支付形态，不以接入真实支付渠道作为验收条件。**
- MOCK 渠道必须具备完整支付渠道应有的能力：独立渠道进程、支付/退款状态机、异步回调、签名验签、幂等、重试、乱序/重复/迟到回调、未知态查询补偿、渠道对账和故障恢复。
- 数据库是订单、支付、退款、账本、额度、秒杀配额的最终事实源。
- Redis 故障时 fail-open 回源数据库；Kafka 只承载异步事件和履约解耦，不承担同步交易一致性。
- 全局锁顺序保持：`order → payment → wallet account → reservation/lot`。
- 已部署的 Flyway V1–V26 不修改 checksum；新变更全部从 V27 起追加迁移。
- 每次发布顺序：本地单测 → push GitHub → `java-ci`（含 `promtool test rules`）全绿 → 服务器预检 `scripts/preflight-migration.sh` → 备份 `scripts/backup.sh` → 部署 → smoke/只读核对。

### 0.2 当前基线（计划开始前）

已完成并部署：

- 统一锁序、事务外层死锁重试、`closeStalePayments` 分批条件关闭；
- 过期/释放预留言退款守卫、迟到 usage 记账、`expiredUnreportedReservations` 对账；
- V24 租约字段与最大租期/续期次数、DB 内 HMAC nonce；
- 删除假 `PaymentCallbackRecoveryJob`，回调 claim 幂等；
- V25 预约定价快照锁定、历史 `late:/overage:` 流水回填、回调 `external_txn_id` 全局唯一；
- V26 `qt_usages.user_id` 回填、`postpaid` 未结清额度按用户拦截与充值后自动收取；
- 对账新增订单支付分录、批次状态、usage 定价复算、退款 claw 核对等检查；
- `scripts/preflight-migration.sh`、V23 只读核对、备份互斥锁、全量 manifest 恢复校验、Prometheus 规则单测、Redis 快速失败并发测试。

### 0.3 本计划的完成定义

八个工作项全部满足各自“验收标准”，且代码、迁移、测试、CI、部署、线上只读核对、运维配置都有结果后，Java 交易线收口完成。收口后不允许再存在已知未关闭的 P0/P1/P2 代码缺口或临时绕过说明。

---

## 1. MOCK 支付完整渠道化（最高优先级）

### 1.1 现状与缺口

当前 MOCK 支付只有：

- 核心服务内 `PaymentService.pay()` 直接生成 `MOCK-UUID` 并将支付单置为成功；
- `MockPaymentCallbackController` 接收签名回调；
- `MockPaymentCallbackVerifier` 使用单机内存 Map 保存 nonce；
- 回调在请求线程同一个本地事务中直接执行业务，`pay_callbacks` 没有原始 payload、验签状态、租约、重试、隔离；
- `RefundService` 在单个本地事务里直接把退款从 `REQUESTED` 置为 `SUCCEEDED`；
- 没有独立 MOCK 渠道进程，没有渠道侧支付单/退款单状态、回调重试、渠道查询和渠道对账。

### 1.2 目标架构

新增独立 Spring Boot 模块 `foundation-app-mockpay`，作为 MOCK 支付渠道进程运行，和 `commerce-core` 通过 HTTP + HMAC 交互，模拟真实渠道的异步性。

- 新增 Compose 服务：`mock-payment`（默认仅内网访问，端口 `8091` 不对公网暴露）；
- 核心新增渠道客户端抽象 `PaymentChannelClient`，实现 `HttpMockPaymentChannelClient`：
  - `createPayment`
  - `confirmPayment`（模拟用户在收银台完成/失败支付，仅 MOCK 控制接口使用）
  - `queryPayment`
  - `createRefund`
  - `queryRefund`
- 渠道侧表使用 `mp_` 前缀独立建表，逻辑上模拟外部渠道账本，不与核心交易表共享状态：
  - `mp_payment_orders`：`channel_payment_no`、`merchant_payment_no`、`amount_cents`、`status(INITIATED/PAID/FAILED/EXPIRED)`、`paid_at`、`expire_at`、`version`、`created_at`
  - `mp_refund_orders`：`channel_refund_no`、`merchant_refund_no`、`channel_payment_no`、`amount_cents`、`status(PROCESSING/SUCCEEDED/FAILED)`、`fail_reason`、`completed_at`、`version`
  - `mp_callback_deliveries`：目标地址、事件类型、`payload_json`、`signature`、`status(NEW/PROCESSING/DELIVERED/DEAD)`、`attempt_count`、`next_attempt_at`、`locked_until`、`last_error`、`created_at`
- 渠道回调发送器使用与核心一致的 HMAC 规则（方法、目标路径、时间戳、nonce、body SHA-256），支持：
  - 首跳延迟（模拟异步）；
  - 重复回调（同一 `external_txn_id`）；
  - 失败重试指数退避；
  - 乱序回调（先 FAILED 后 SUCCESS、先 SUCCESS 后退款查询等）；
  - 超过最大次数进入 `DEAD` 并告警；
  - 渠道侧查询接口始终返回真实渠道状态，供核心主动查询补偿。

核心交互流程：

1. `createIntent`：锁 order → 本地创建 `INITIATED` 支付单 → 调渠道 `createPayment` → 保存 `channel_payment_no`、`channel_pay_url`、`channel_expire_at`。
2. `pay/confirmMock`：触发渠道 `confirmPayment`（模拟收银台成功/失败），核心返回当前状态，最终状态由渠道回调驱动（允许异步进入 `PAYING`，测试通过轮询/等待）。
3. 回调控制器：验签 + 时间窗 + nonce 防重放 → 使用独立事务写入 `pay_callbacks`（持久化原始 body、签名、摘要、验签结果）→ 快速返回 200；后台 worker 处理业务。
4. 渠道/核心每天运行双向对账任务，发现支付单、退款单、回调状态差异并告警。

### 1.3 任务拆解

#### 1.3.1 渠道进程 `foundation-app-mockpay`

- 新建模块与启动类，纳入父 POM；
- 实现渠道支付/退款创建、查询、模拟支付/失败、退款完成/失败控制接口；
- 实现渠道侧状态机与并发控制（条件更新 + version）；
- 实现回调调度器：
  - 事务内创建回调任务；
  - 定时 worker `FOR UPDATE SKIP LOCKED` 领取；
  - 签名发送、超时处理、指数退避、最大重试次数、`DEAD` 状态；
  - 收到核心非 2xx 或超时按失败重试，记录 `last_error`；
  - 支持测试开关：延迟、重复发送、指定失败次数、乱序发送；
- 提供渠道侧只读管理/测试接口用于对账核对和集成测试，不暴露敏感配置；
- Dockerfile/Compose 服务、健康检查、资源限制、日志配置。

#### 1.3.2 核心支付渠道适配

- 新增 `PaymentChannelClient`、`HttpMockPaymentChannelClient`：
  - WebClient/RestClient 连接/读超时、有限重试、熔断（与第 5 项共享韧性组件）；
  - 调用渠道使用服务间 HMAC，独立密钥或复用内部密钥标识；
  - 记录调用结果指标：成功、超时、失败、未知态；
- `PaymentService.createIntent/pay/confirmMock` 改造：
  - 不直接在本地伪造 `external_txn_id` 成功；
  - 通过渠道创建支付意图、保存渠道字段；
  - 用户支付动作调用渠道确认接口，最终由回调/查询确认；
  - 本地超时关闭逻辑与渠道支付单过期保持一致；
- `pay_payments` 增加渠道字段：
  - `channel_payment_no`、`channel_pay_url`、`channel_expire_at`、`channel_status`、`last_channel_sync_at`；
  - 渠道支付单号唯一索引；
- 保留现有 API 兼容：`pay` 行为在 MOCK 模式下可以自动触发渠道确认并等待处理，但状态以渠道事实为准；响应增加渠道支付单号/支付地址/当前状态。

#### 1.3.3 持久化回调 Inbox 状态机

新增迁移（建议 V27 或拆分 V27/V28）：

- `pay_callbacks` 调整/新增字段：
  - `raw_payload MEDIUMBLOB/TEXT`
  - `signature`、`verified BOOLEAN`
  - `status ENUM('RECEIVED','PROCESSING','PROCESSED','RETRY','DEAD')`
  - `attempt_count INT`
  - `next_attempt_at DATETIME(3)`
  - `locked_until DATETIME(3)`
  - `lease_owner VARCHAR(128)`
  - `last_error VARCHAR(1000)`
  - `processed_at DATETIME(3)`
  - 保留唯一键 `(payment_no, external_txn_id)`；必要时增加渠道事件号唯一键
- 回调控制器流程：
  1. 验证签名、时间戳、nonce（nonce 迁数据库，见 1.3.4）；
  2. 解析并校验基本字段；
  3. 在 `REQUIRES_NEW` 事务中写入/冲突更新 Inbox 记录，保存原始 payload、字段、摘要、`verified=true`、状态 `RECEIVED`；
  4. 返回 200；
- Worker `PaymentCallbackInboxWorker`：
  - 定时扫描 `status IN ('RECEIVED','RETRY') AND next_attempt_at <= now` 或租约过期记录；
  - 领取：条件更新 `lease_owner/locked_until/status=PROCESSING`，保证多实例单消费；
  - 在业务事务中调用 `PaymentService.applyVerifiedCallback`，同一事务标记 `PROCESSED`；
  - 失败：独立事务增加 `attempt_count`、指数退避 `next_attempt_at`、记录 `last_error`；达到阈值进入 `DEAD`；
  - 毒记录隔离：`DEAD` 不阻塞后续记录，提供管理查询和人工重放接口（重放需记录操作审计）；
  - 指标：`payment_callback_inbox_received/processed/retry/dead/oldest_age`；
  - 测试故障窗口：通过测试 hook/事务回滚模拟 claim 后、业务提交前崩溃、业务异常、重复 worker 领取、毒记录持续的后续记录处理。
- `applyVerifiedCallback` 必须幂等：
  - 已 `PROCESSED` 直接返回；
  - 重复/并发回调只处理一次；
  - 原始 payload 摘要不一致拒绝；
  - 只允许使用 `verified=true` 且 `raw_payload` 可重新验签的记录，禁止历史未验签行自动处理；
  - 历史 V23 前的 NULL 字段旧行只做只读审计，不参与自动处理。

#### 1.3.4 回调 nonce 多实例化

- 新建 `pay_callback_nonces`（或通用 `common_nonces` 带 scope），字段 `nonce VARCHAR(64) PRIMARY KEY, expires_at, created_at`；
- 验签通过后、入 Inbox 前独立事务插入 nonce，唯一冲突拒绝重放；
- DB 不可用时 fail-closed 返回 503；
- 定时清理过期 nonce；
- 测试：同 nonce 第二个请求 401、业务回滚后同 nonce 仍拒绝、非法签名不写 nonce、双实例共享拒绝。

#### 1.3.5 退款状态机与渠道退款

- 迁移 `pay_refunds`：
  - status 扩展：`REQUESTED/PROCESSING/SUCCEEDED/FAILED/UNKNOWN`；
  - `channel_refund_no`、`channel_status`、`attempt_count`、`next_query_at`、`locked_until`、`lease_owner`、`last_error`、`channel_requested_at`、`channel_completed_at`；
  - 唯一索引 `channel_refund_no`；
- 新增 `pay_refund_attempts`（渠道调用尝试记录：请求号、结果、错误、耗时、响应摘要）；
- 退款流程：
  1. 事务 A：锁 order → payment → account → reservation/lot，校验规则后创建 `REQUESTED` 退款记录，生成 `refundNo` 作为渠道幂等号；
  2. 调用渠道 `createRefund`（事务外，避免持锁做 HTTP）：
     - 渠道明确成功/已受理 → 事务 B 更新 `PROCESSING` 或 `SUCCEEDED`；
     - 渠道超时/未知 → 更新 `UNKNOWN`，不扣减本地额度，不写成功账本；
     - 渠道明确失败 → `FAILED`，不扣减；
  3. Worker `RefundChannelQueryWorker`：
     - 对 `PROCESSING`、`UNKNOWN`、查询超时记录定时查询渠道；
     - 渠道成功 → 事务内调用统一 `applyRefundSuccess`：`payments.addRefunded` + `postPaymentRefund` + claw credits + markRefunded + outbox + audit，全部幂等且只执行一次；
     - 渠道失败 → `FAILED`，记录原因；
     - 超过查询时限仍 UNKNOWN → 保持 `UNKNOWN`，打 critical 指标/告警并进入人工队列；
  4. 渠道退款重试必须使用同一 `merchant_refund_no=refundNo`，防止重复退款；
- 更新退款查询接口/管理端展示渠道退款单号与状态；
- 测试：退款渠道延迟/成功/失败/未知态查询、重复成功补偿、并发查询只记一次、账本/额度/批次与退款状态强一致、UNKNOWN 告警。

#### 1.3.6 渠道对账

- 新增 `MockPayReconciliationJob`（daily + 管理端手动触发接口）：
  - 支付单：核心 `pay_payments` vs `mp_payment_orders` 按支付单号/金额/状态核对；
  - 退款单：核心 `pay_refunds` vs `mp_refund_orders` 按退款单号/金额/状态核对；
  - 回调：核心 Inbox/已应用 vs 渠道已投递记录核对重复、缺失、DEAD；
  - 结果写入 `recon_reports` 或 `mockpay_recon_reports`，指标 `mockpay_recon_mismatch`，告警；
  - 支持只读差异清单导出和人工处理指引。

### 1.4 验收标准

- 通过独立 `mock-payment` 进程完成创建支付单 → 模拟支付 → 异步签名回调 → 核心订单 PAID/履约全链路；
- 延迟回调、重复回调、乱序回调、失败回调、渠道超时、回调 worker 崩溃恢复、毒消息隔离、重放全部有测试；
- 退款在渠道侧可达 `PROCESSING/SUCCEEDED/FAILED/UNKNOWN`，核心只在渠道确认成功后扣额度/记账，未知态可查询收口；
- 任意时刻同一 `(payment_no, external_txn_id)` 不重复生效，同 `external_txn_id` 不跨支付单应用；
- 停止 `mock-payment` 或数据库不可用时，核心支付/退款进入明确状态并有告警，恢复后能自动/手动补偿；
- 渠道对账在篡改支付/退款/回调状态时能报 MISMATCH；
- 全部旧支付/退款集成测试改为适配异步状态机或使用等待 helper，不允许靠放松测试通过。

---

## 2. 额度与信用敞口规则闭环

### 2.1 现状缺口

- `QuotaService.reserve` 仍是 `min(估算, 可用余额)` 部分冻结；
- `postpaid` 无信用上限/预授权，余额不足直接记 `unbilled`；
- `unbilled` 只在下次 `reserve` 触发收取，没有独立还款/抵扣入口；
- 退款守卫只检查未决预留，没有检查 `unbilled`，存在“买新额度包后先退款、旧欠款仍挂着”的路径；
- 退款守卫按用户拦截所有订单，需要明确为固定业务规则。

### 2.2 目标规则（建议默认方案，通过配置固化）

1. **预约取消部分冻结（默认）**
   - 新配置 `bookfriend.quota.allow-partial-freeze=false`；
   - `reserve` 要求账户可用余额 ≥ 估算额度，否则返回 402/额度不足；
   - 保留旧开关仅用于兼容过渡，生产默认关闭；测试覆盖 full-freeze 与旧数据兼容。
2. **postpaid 授信上限**
   - 新增表 `qta_credit_limits(user_id PK, credit_limit_credits BIGINT NOT NULL DEFAULT 0, updated_at, updated_by)` 和管理端设置接口；
   - 配置默认上限 `bookfriend.quota.postpaid-default-limit-credits`（默认 0，即默认不允许 postpaid 透支）；
   - 用户累计未结清 `unbilled + 新 actual` 超过授信上限时拒绝 postpaid 结算，不产生无上限应收；
   - 需要管理员显式给用户/租户设置上限才允许透支。
3. **unbilled 闭环**
   - 收款触发点：新额度发放 `issueOrderCredits` 后、`reserve` 前、显式还款接口 `POST /api/quota/unbilled/repay`（或内部服务接口）；
   - 不足时明确返回未结清金额和拒绝原因；
   - 退款守卫新增：存在未结清 `unbilled` 时拒绝退款；不允许通过先买新包再退款绕过旧欠款；
   - 增加管理端查询/人工核销接口（记录操作人、原因、审计、幂等批次号），禁止直接改表；
   - 指标：`quota_unbilled_total`、`quota_unbilled_collected_total`、`quota_unbilled_users`、`quota_unbilled_oldest_age`；告警覆盖持续未结清、授信超限。
4. **退款守卫口径**
   - 明确并固化为“用户级额度敞口规则”：同一用户存在任意 `RESERVED`、无 usage 的 `EXPIRED/RELEASED`、未结清 `unbilled` 时禁止退款；
   - 在 API 错误消息和前端/文档中明确原因，并返回待处理预留/欠款摘要；
   - 若未来要按订单维度退款，需要新建额度批次-使用归属模型，不在本轮范围。

### 2.3 任务拆解

- 迁移 V27/V28 增加 `qta_credit_limits`、`wlt_unbilled_adjustments`（人工核销批记录）；
- 改造 `QuotaService.reserve` 冻结策略与配置开关；
- 改造 `QuotaService.settle` POSTPAID 前检查授信上限；
- 改造 `QuotaService.collectOutstandingUnbilled` 支持发放/预留/显式还款多触发；
- 改造 `RefundService.refund` 守卫增加 `hasOutstandingUnbilled` 检查；
- 改造 `FulfillmentService`/`WalletService` 发放额度后触发额度债务收取（通过已有 `QuotaSettlementGuard` 扩展端口或领域事件；注意锁顺序，先账户锁再额度表）；
- 新增管理端查询/核销接口、用户端未结清查询/还款接口；
- 补测试：
  - 部分冻结关闭后余额不足无法创建预留；
  - postpaid 超授信拒绝；
  - 有 unbilled 时拒绝退款；
  - 买新包后自动抵扣 old unbilled 或先被守卫拒绝；
  - 还款接口幂等、并发只收一次、账本/批次/usage/对账一致；
  - 管理核销审计与权限测试。

---

## 3. 历史幂等数据与退款 claw 治理

### 3.1 历史 `request_hash=NULL`

现状：生产 `orders=8、payments=6、refunds=1` 仍为 NULL；只有 `bookfriend.idempotency.legacy-null-grace-until=2027-01-15` 兼容窗口。

任务：

1. 新增只读审计脚本 `scripts/audit-legacy-idempotency.sql`：
   - 按表输出 ID、用户、幂等键、创建时间、可推导/不可推导分类；
2. 新增 Java 离线回填工具（`foundation-app-core` 独立 profile `backfill` 或单独 runner）：
   - 默认 `dry-run`，生成报告；
   - `apply` 前强制要求备份完成标记/人工确认；
   - 幂等 SQL：`UPDATE ... SET request_hash=? WHERE id=? AND request_hash IS NULL`；
   - **可确定性回填**：
     - refund：按 `orderId + amountCents + reason` 生成 canonical hash；
     - order：按 `productId + quantity + amount_cents/expires_at` 区分普通创建与秒杀创建；无法确认来源的订单标记 `AMBIGUOUS`，不自动写入；
     - reservation/payment：若字段不足以还原原始请求（估算参数/provider/model/promptTokens、`pay` vs `intent`），不猜测，输出人工清单；
   - 回填后更新 `/api` 审计/指标 `legacy_null_hash_remaining`；
3. 截止策略：
   - 默认截止时间配置化，启动日志/metrics 暴露剩余 NULL 数量和截止时间；
   - 生产在截止前完成可推导数据回填，不可推导数据由接口日志/客户端升级/手动换 key 处理；
   - 增加到期后旧 NULL key 重放 409 的集成测试；不得无限期延长兼容窗口；
4. 旧 `postpaid` usage `user_id=NULL` 治理：
   - 只读审计脚本 + 手工映射模板（从 `postpaid:<job>` 对应的历史业务/日志/审计反查用户）；
   - 生产当前为 0，仍需保留人工映射流程和 `usageUserScoped` 对账兜底。

### 3.2 历史退款 claw 偏差治理

现状：`refundClawConsistency` 和 `scripts/audit-legacy-refund-claw.sql` 已能发现偏差，但没有调账动作。

任务：

1. 增加只读差异导出接口/脚本，输出：
   - orderId、paymentNo、原支付金额、累计退款金额、issued credits、当前 consumed/refunded、expected claw、差额；
2. 定义调账规则（需财务/产品确认后在配置和文档中固化）：
   - 多回收 credits 时，生成调整批次：增加账户可用 credits / 减少 lot.refunded_credits，并在独立调整账本表写入平衡分录和审计原因；或采用差额退款方案；
   - 少回收 credits 时，禁止直接扣用户现有余额，生成人工追偿/后续退款抵扣清单；
3. 新增 `scripts/adjust-refund-claw` 或管理端“差异批次”接口：
   - `dry-run` + apply；
   - `idempotency_batch_key` 唯一，防重复调账；
   - 每笔调整写审计、调整前后快照、对账指标；
4. 生产当前 drift=0，仍需在部署前记录一次审计结果；后续每日对账继续检查。

---

## 4. Python 侧续期与零用量上报联动（跨仓库）

### 4.1 Java 侧

- 明确内部接口契约并补契约测试：
  - `POST /internal/quota/reservations/{no}/renew`：仅 `RESERVED` 可续期，终态 409，最大租约/续期次数上限；
  - 新增 `POST /internal/quota/reservations/{no}/finalize-unused`（或复用 settle CANCELLED 0 usage，但提供专用幂等端点）：
    - 仅 HMAC 内部调用；
    - 为 RESERVED/EXPIRED/RELEASED 创建/复用零用量 usage，outcome=`CANCELLED`，tokens=0；
    - 幂等、记录操作来源 `PYTHON`/来源请求号；
    - 成功后该预留不再阻塞退款，也不会重复计费；
  - 审计/指标：细粒度续期次数、零用量收口次数、未上报过期预留指标。
- 补充 `InternalContractIT`：续期、终态 409、零用量收口后退款守卫放行。

### 4.2 Python 仓（`bookfriend-ai`，需单独变更与联调）

- 长任务启动/运行期间按 `ttl/3` 周期调用 renew，收到 409/404 停止并记录；
- 任务取消、超时、异常释放时调用 finalize-unused/零用量 usage；
- usage 上报失败重试；完成后以服务端幂等结果为准；
- Python 侧测试：任务超时续期、取消零用量、重复回调、网络失败重试；
- 双服务部署后的 E2E：
  1. 预约 → 续期 → 正常结算；
  2. 预约 → 释放 → 零用量上报 → 用户可退款；
  3. 不续期 → 过期 → 迟到 usage 计费/退款守卫行为；
  4. 对账 `expiredUnreportedReservations=0`、`usageDetailConsistency` 通过。
- 在 Python 接入前，Java 的生产告警保留 `QuotaExpiredUnreported`，不通过关闭守卫规避问题。

---

## 5. Redis 韧性：慢超时、熔断、恢复对账

### 5.1 现状缺口

- Redis 当前生产超时约 2 秒，慢响应/连接池耗尽可能占用 Tomcat 请求线程；
- 只有快速连接拒绝降级测试；
- 无熔断、bulkhead、恢复后全量 reconcile 验证；
- 网关 token version 回退链路未做真实测试。

### 5.2 设计与任务

1. **统一 Redis 调用保护层**
   - 新增 `RedisResilience`（核心与网关各自可复用）：
     - 可配置命令超时/连接超时（建议生产 300–500ms，环境变量 `REDIS_TIMEOUT`/`REDIS_CONNECT_TIMEOUT`）；
     - 熔断器状态 `CLOSED/OPEN/HALF_OPEN`：滑动窗口失败阈值/最小请求数/打开冷却时间；
     - bulkhead 并发信号量：超过并发立即降级，不排队；
     - 只对缓存/限购降级 read 路径启用 fail-open；token version/认证类强安全 Redis 调用保持 fail-closed 或转 DB 权威。
   - 包装：`PricingCache`、`FlashSaleStockCache`、`CatalogCache`、网关限流 Redis 操作；统一指标：
     - `redis_resilience_state{component}`
     - `redis_resilience_degraded_total{component,reason}`
     - `redis_resilience_rejected_total`
2. **秒杀恢复对账**
   - `FlashSaleStockCache.reconcile/rebuild` 除库存 key 外，按 DB `fs_user_quotas` 重建/清理该活动用户已购 key；
   - `FlashSaleStatusJob`/管理端手动接口恢复后触发；
   - 验证缓存库存、用户已购、DB 活动 sold/fs_user_quotas 一致后下一笔购买限购正确。
3. **网关 token version**
   - 测试 Redis down + Core up：网关回退调用 Core `/internal/token-version` 并放行有效 token、拒绝失效版本；
   - Core down 时 fail-closed 503；
   - 补集成测试与指标。
4. **测试工具**
   - 使用 Toxiproxy/延迟代理或 Testcontainers 网络延迟注入模拟慢 Redis（如 5s 延迟、连接池耗尽）；
   - 断言降级发生在超时阈值内、熔断打开后不再等待每个请求、并发秒杀结果仍正确（1 单成功、无残留）；
   - 恢复后执行 reconcile 验证 key 与 DB 一致；
   - 保留快速连接拒绝并发测试，扩展慢超时和恢复测试。
5. **配置/告警**
   - 新增 `RedisCircuitOpen`、`RedisSlowDegraded` 告警；
   - 生产 Compose 注入超时环境变量；压测确认线程池占用上限。

---

## 6. Alertmanager 与外部通知

### 6.1 现状

Prometheus 规则和单测已有，但没有 Alertmanager、没有外部接收端，Prometheus 与业务同机。

### 6.2 任务

1. Compose 增加 `alertmanager` 服务：
   - 仅绑定 `127.0.0.1:9093`；
   - 配置挂载 `monitoring/alertmanager.yml`；
   - 支持环境变量配置 receiver（webhook 必填；邮件 SMTP 可选）；
   - 生产 compose 增加 `BOOKFRIEND_ALERT_WEBHOOK_URL` 或 SMTP 必填校验；未配置时启动日志明确警告，不静默；
2. Prometheus 配置增加：
   - `alerting.alertmanagers` 指向 `alertmanager:9093`；
   - `rule_files` 保持现有规则；新增告警：
     - 回调 Inbox DEAD / 积压年龄；
     - 退款 UNKNOWN/渠道对账 mismatch；
     - mockpay 渠道对账 mismatch；
     - Redis 熔断打开；
     - 未结清 unbilled 用户数/账龄；
     - 备份任务失败/过期；
3. 规则与配置校验：
   - CI 保持 `promtool check rules` + `promtool test rules`；
   - 增加 `amtool check-config monitoring/alertmanager.yml`；
4. 真实外发演练：
   - 本地/隔离 Compose 启动 webhook 接收端（或 Testcontainers HTTP sink）；
   - 通过测试接口注入 MISMATCH/expired/unbilled 指标，验证 Prometheus firing → Alertmanager → webhook 收到 payload → 恢复后 resolved；
   - 记录演练结果与通知延迟；
5. 运行文档：配置 Webhook/邮件步骤、静默规则、值班处理入口；不把真实密钥写进仓库。

---

## 7. 备份与灾备生产能力

### 7.1 现状

已完成：`backup.sh` 互斥锁、校验和、元数据、权限、`restore-drill.sh` 全量 manifest SHA-256 校验。
未完成：统一停写窗口、异地存储、定时任务/失败告警、恢复后应用级验证、放大数据 RPO/RTO。

### 7.2 任务

1. **一致性备份窗口**
   - `backup.sh` 增加 `BOOKFRIEND_BACKUP_QUIESCE=1` 模式（生产 cron 默认开启）：
     - 停止写入服务（`commerce-core`、`quota-gateway`、`mock-payment`），保留 MySQL/Redis/Kafka；
     - `trap` 确保异常退出也恢复服务；
     - 记录 `quiesce_started/completed`、停写时长到 metadata；
     - 停写期间执行 mysqldump + uploads/archive volume tar；
     - 如节点支持 LVM/文件系统快照，提供 `BOOKFRIEND_BACKUP_SNAPSHOT_CMD` hook 使用快照替代停写；
   - 若 `QUIESCE=0`，metadata 明确写 `consistency=online-best-effort`；
2. **归档全量一致性**
   - 保持 manifest 全量 SHA 校验，增加反向报告：
     - archive 卷中不在 manifest 的孤儿文件清单（警告不直接失败，按业务决定）；
     - manifest 引用文件缺失/哈希不一致必须失败；
   - DB 中 `common_archive_manifests` 与归档卷校验结果写入演练报告。
3. **恢复后应用级验证**
   - `restore-drill.sh` 扩展为：
     - 启动隔离 MySQL + Redis +（可选）mockpay + `commerce-core` 临时网络容器；
     - 等待 `/actuator/health/readiness`；
     - 在隔离库注册临时测试用户，调用健康/目录/订单详情/支付/退款/额度接口（或核心服务接口）；
     - 触发 `ReconService.run` 或读取核心对账 SQL，要求全部检查通过；
     - 验证上传卷文件可读、归档文件 SHA 与 manifest 一致；
     - 记录应用启动耗时、端到端恢复耗时（RTO）；
     - 清理所有临时容器/卷/网络，不触碰生产。
4. **RPO marker 与放大实测**
   - 演练前写入 marker 记录，备份后恢复验证 marker 存在；
   - 生成放大数据集（如 10 万订单/流水、1000 归档文件）在隔离环境测备份/恢复时间和磁盘占用；
   - 输出《RPO/RTO 实测表》，区分小库与放大数据；不把小库 1.6s 当生产 RTO。
5. **异地与定时**
   - `backup.sh` 支持 `BOOKFRIEND_BACKUP_REMOTE`（rsync 或 rclone 目标），远端校验和与保留策略；
   - 服务器配置 systemd timer/cron 每日备份 + 定期 restore-drill；失败调用外部通知（第 6 项 webhook）；
   - 异地目标/凭据由用户提供，脚本只读环境变量，不写仓库；未配置时明确告警“仅本机备份”。

---

## 8. 测试、发布门禁与迁移安全

### 8.1 并发与故障注入

- `P0HardeningFlowIT` 并发轮次从 25 提升到可配置：
  - CI 默认 100–200 轮（控制 CI 时间）；
  - 提供 nightly/手动 `BOOKFRIEND_CONCURRENCY_ROUNDS=1000` 配置或单独脚本；合并前至少跑一次 1000 轮并记录；
- 新增确定性 ABBA 死锁测试：
  - 用两个独立 JDBC 连接 + `TransactionTemplate` + `CountDownLatch` 按旧锁序 `payment→order` 与 `order→payment` 构造 ABBA，断言 MySQL 抛出死锁异常；
  - 再按统一新锁序 `order→payment` 并发执行，断言无死锁；
  - 结合 `DeadlockRetryTemplate` 测试死锁在事务外重试成功、指标递增；
- 补齐关键并发组合测试：
  - callback worker + confirmMock + createIntent + closeStale 并发；
  - refund + fulfillment + quota reserve/settle/expire + unbilled collect 并发；
  - 退款处理 worker + 用户取消/重试；
- 故障注入测试：
  - 回调 Inbox：claim 后进程/事务中断、worker 租约过期被其他实例领取、毒记录达到上限进 DEAD 且后续记录继续处理；
  - 退款渠道调用超时/UNKNOWN/查询恢复；
  - outbox/DLT 重放中断、归档三阶段崩溃窗口（已有任务测试扩展）；
  - 使用测试 hook/事务模板模拟，不依赖真实 kill 生产进程。

### 8.2 迁移预检与发布门禁

- `scripts/preflight-migration.sh` 升级并接入发布脚本/CI：
  - 检查重复活跃支付、重复回调、重复渠道流水、重复渠道支付/退款单号、未应用/DEAD 回调、不完整旧回调、usage 用户归属、未结清超额；
  - 任一阻断项非 0 退出非 0；
- 新增 `scripts/deploy.sh`（或 Makefile/CI job）强制顺序：
  1. `preflight-migration.sh`
  2. `backup.sh`
  3. 校验备份 SHA
  4. 仅 deploy 指定提交/jar
  5. 启动后健康检查、smoke、对账/指标检查
  6. 失败自动打印回滚步骤（回滚 jar/数据库备份）
- CI 增加 preflight 测试：
  - 用临时 MySQL 容器注入重复活跃支付/重复回调等脏数据，运行脚本断言被拦截；
  - 校验迁移在脏数据上不会 Flyway 直接崩溃。
- 生产部署禁止跳过预检/备份；手工部署命令写入 runbook。

### 8.3 大表 online DDL 评估

- 对 V21/V24/V25/V26/V27+ 每张核心表评估 MySQL 8.4 `ALGORITHM=INPLACE, LOCK=NONE` 可行性；
- 后续迁移采用扩展-回填-切换模式：
  - 先加可空列/新表（online）；
  - 后台分批回填（每批 sleep/限流）；
  - 再建索引/约束（online 或低峰窗口）；
  - 避免单条迁移长时间锁表；
- 在大数据量影子库（百万级）测试 DDL 耗时和锁等待；
- 记录每张表数据量/日增量、备份窗口、磁盘容量（40G 服务器）评估。

### 8.4 状态枚举与生成列一致性测试

- 新增测试读取 `information_schema.columns` 中 `pay_payments.active_order_id` 的 `GENERATION_EXPRESSION` 或直接插入各 `PaymentStatus` 行验证生成列值：
  - 断言仅 `INITIATED/PAYING` 生成 `order_id`，其余为 NULL；
  - 任何新增 `PaymentStatus` 未同步更新 CASE 时测试失败；
- 同样检查退款/回调 ENUM 状态列表与 Java enum 一致性；
- 测试留在 `foundation-app-core` failsafe IT 或 `foundation-payment` 数据库测试中，CI 必跑。

---

## 9. 实施顺序与里程碑

### 阶段 A：MOCK 支付完整渠道（先做，依赖最多）

1. V27/V28 迁移设计 + mockpay 模块骨架 + 渠道表；
2. mockpay 渠道支付/退款/回调发送器；
3. 核心 `PaymentChannelClient` + 支付单渠道字段；
4. 回调 Inbox 状态机 + nonce DB 化 + worker；
5. 退款状态机 + 查询补偿 + 渠道对账；
6. 迁移测试、并发/故障测试、Compose 部署 smoke。

### 阶段 B：额度信用规则 + 历史数据

1. 部分冻结关闭、postpaid 授信上限、unbilled 多触发/显式还款/退款守卫；
2. 历史幂等审计/回填工具与截止策略；
3. 历史 claw 调账流程和审计；
4. Python 侧接口契约（Java 侧 finalize-unused 等）+ 外部仓联调排期。

### 阶段 C：Redis、告警、备份

1. Redis 超时/熔断/bulkhead/恢复 reconcile + Toxiproxy 测试；
2. Alertmanager + webhook + 演练；
3. 备份停写窗口、应用级恢复演练、异地/定时任务、RPO/RTO 实测。

### 阶段 D：测试强化与发布门禁

1. 1000 轮并发/确定性死锁/故障注入；
2. preflight 自动化门禁 + `deploy.sh`；
3. online DDL 评估 + 枚举/生成列一致性测试；
4. 最终回归、线上核对、收口评审。

---

## 10. 每项统一定义完成（Definition of Done）

- 代码合入并有对应测试，测试能覆盖所描述的失败路径；
- 涉及迁移的都有 `preflight`、备份、回滚步骤和 CI 迁移验证；
- 每个外部依赖有接口契约、联调记录或明确环境配置检查；
- 每个新指标/状态有对账或告警；
- `mvn -B -ntp verify`、`promtool test rules`、前端回归（若影响 API 状态码/字段）全绿；
- 部署后服务器健康、smoke、生产只读核对通过，结果留档；
- 未完成项不得以“后续优化”形式留在交付说明中。
