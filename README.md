# bookfriend-gateway

BookFriend 订阅接入网关（Java 21 / Spring Boot 3）。设计见 [../架构设计.md](../架构设计.md)，方向见 [../方向文档.md](../方向文档.md)；订阅体验的行业调研与补齐规划见补充文档 [../订阅体验调研与补齐方案.md](../订阅体验调研与补齐方案.md)（P0：续费扣款闭环/取消续费/我的套餐、额度用尽路径；P1：用量汇总/模型倍率）。**功能完整性审查与修复状态（126 条缺口，唯一状态源）见 [../重构/修复总台账.md](../重构/修复总台账.md)**（证据见 `../重构/缺口文档（复核确认版）.md`，批次记录见 `../重构/缺口修复计划.md`）。

当前进度：**M0–M6 全部完成**（含 R1 边界修复），并已完成读者自助/工单/SLA/智能工单、架构解耦、以及 **126 条复核缺口的全部高/中危与绝大部分低危修复**（高危 10/10、中危 52/52；低危 58 已修 / 5 部分 / 1 未做——仅 `OPS-28` 回归用例未补）；**I 波（解耦收尾）六步全部完成**（`331da38`…`bc805b6`：admin 读模型与模型边界、`query` 读模型、`billing⇄payment`、大类拆分、全局无环规则），详见过往章节与 `../重构/修复总台账.md` §7。测试基线：**gateway 214 例 + virtualpay 20 例 = 234 例全绿**（`mvn -B clean verify`，Spotless / SpotBugs / JaCoCo ≥70% / ArchUnit 29 条全过，最新提交 `bc805b6`，GitHub Actions CI 绿）；全量验证由 CI 执行（需 MySQL + Redis），本地验 compile + 纯单测/ArchUnit。

（历史：M4 对账/运营/内置页/CORS/OpenAPI/`Asia/Shanghai` 日切；M3 VirtualPay 渠道+支付闭环+outbox/RocketMQ/通知/读者查询/切面链；M2 计量/价格快照/两桶钱包/复式账本/准入限流；M1 鉴权/OpenAI 兼容网关/SSE 透传/Resilience4j。）

计费原则：**用多少付多少，没产出不扣费；中断按已产出估算并标注 `usage_source=ESTIMATED`**；上游 402/429/5xx 错误与额度不足均不静默降级。

## 模块

- `gateway-app`（端口 8080）：商户侧网关——`/api/*`（读者/运营）、`/v1/*`（OpenAI 兼容）、`/api/webhooks/payment/*`（支付回调）。
- `virtualpay-simulator`（端口 8090）：虚拟支付渠道（独立库 `bookfriend_virtualpay`）。

## 本地前置

```bash
# 1) JDK 21 + Maven 3.9（本机默认 D:/java = Corretto 21）
java -version && mvn -version

# 2) 建库与专用账号（幂等；不触碰其他已有库）
mysql -h 127.0.0.1 -P 3306 -uroot -proot < scripts/init-local-db.sql

# 3) Redis（本机 F:/Redis，仅回环、不落盘，避免改动已有 dump.rdb）
"F:/Redis/redis-server.exe" --port 6379 --bind 127.0.0.1 --save "" --appendonly no

# 4) RocketMQ 5.3.1 namesrv + broker（outbox 投递与 MQ 集成测试必需；JDK 21 可运行）
#    Git Bash / Linux：
"$ROCKETMQ_HOME/bin/mqnamesrv" &
"$ROCKETMQ_HOME/bin/mqbroker" -n 127.0.0.1:9876 -c conf/broker.conf &
#    Windows 建议直接使用发行包 cmd 脚本（内置 256m/512m 小堆配置，JAVA_HOME 指向 JDK 21）：
#    set JAVA_HOME=D://java
#    D://rocketmq-5.3.1//rocketmq-all-5.3.1-bin-release//bin//mqnamesrv.cmd
#    D://rocketmq-5.3.1//rocketmq-all-5.3.1-bin-release//bin//mqbroker.cmd -n 127.0.0.1:9876 -c D://rocketmq-5.3.1//rocketmq-all-5.3.1-bin-release//conf//broker.conf

# 5) 可选：本地重新生成 VirtualPay RSA2 密钥（默认 local profile 已内置仅本地可用的测试密钥对）
bash scripts/generate-local-keys.sh    # 输出 keys/local.env（已 gitignore），按提示 export 后同时启动网关与模拟器
```

## 构建与测试

```bash
# 全量：单元 + 集成（需本机 MySQL、Redis 与 RocketMQ namesrv/broker 已启动）+ ArchUnit + Spotless + SpotBugs + JaCoCo 门禁
mvn -B verify

# 仅快速单测（不依赖中间件）
mvn -B test -Dtest='!*IntegrationTest,!*ApplicationTests'
```

集成测试使用独立测试库 `bookfriend_gateway_test` / `bookfriend_virtualpay_test` 与 Redis DB 15；测试不 mock Mapper、不用 H2，上游错误/流式场景使用测试内真实回环 HTTP stub。CI（GitHub Actions）用 MySQL 8 + Redis 7 service containers 跑同一套 `mvn verify`。

支付测试说明：网关测试通过回环 `StubVirtualPay`（完整实现签名协议：校验商户签名、签发/校验平台回调签名、维护交易/退款状态与日账单）替代外部渠道边界；`virtualpay-simulator` 模块使用独立真实 HTTP + MySQL 测试自证协议行为；两模块跨进程联调使用各自 `local` profile（内置仅本地可用的测试密钥对）手工冒烟验证。

## 运行（M1：网关 + 内置 mock 上游）

```bash
# 网关同时开启 local（开发种子/OpenAPI）与 mock（内置可控上游 127.0.0.1:18090）
mvn -pl gateway-app spring-boot:run -Dspring-boot.run.profiles=local,mock

# 虚拟渠道（M3 起使用）
mvn -pl virtualpay-simulator spring-boot:run -Dspring-boot.run.profiles=local
```

- `local` profile 内置仅供本地开发的默认密钥（`BF_GW_MASTER_KEY`、`GATEWAY_JWT_SECRETS`，格式分别为 `kid:base64(32B)` / `kid:base64(≥32B)`）；其他 profile 必须通过环境变量提供，缺失时启动 fail-fast。
- `local`/`mock` 会幂等写入开发种子（`bf.gateway.dev-seed.enabled`，默认开）：套餐 `reader-monthly`（¥19.90/30 天/`30_000_000 micros`/并发 5/RPM 60/TPM 100000）与额度包 `pack-10`（¥10/`10_000_000 micros`）；演示读者 `reader@bookfriend.local` / `BookFriend#2026`（自动订阅月卡并发放首期额度，走复式账本）；本地运营账号 `ops@bookfriend.local` / `BookFriend#2026`（role=OPS，用于 `/ops` 与 `/api/ops/**`）；一条指向 mock 上游的 ACTIVE 通道（`bf-mock-1`、`bf-mock-tools`，`context_window=32768`、`max_output_tokens=4096`，Key 仅存 AES-GCM 密文与末 4 位）及价格规则（输入 2 元/百万 token、输出 8 元/百万 token）。
- 内置极简页面（无前端构建步骤、原生 fetch + CSP 同源脚本，浏览器打开即用）：读者页 `http://127.0.0.1:8080/reader`（或 `/`）、运营页 `http://127.0.0.1:8080/ops`、设备配对页 `http://127.0.0.1:8080/device`；OpenAPI JSON `/v3/api-docs` 与 Swagger UI `/swagger-ui.html`（`local`/`test` 下公开，其他环境需 `bf.gateway.openapi.public-docs=true` 或携带访问令牌）。
- 业务日切（对账、账单、低余额去重）统一使用 `Asia/Shanghai`（`bf.gateway.business-zone` / `GATEWAY_BUSINESS_ZONE`；模拟器 `bf.virtualpay.business-zone` / `VP_BUSINESS_ZONE`）；存储与 JSON 时间戳仍为 UTC Instant。
- 准入限流为 Redis Lua 单脚本（`resources/redis/lua/*.lua`）：默认 `bf.gateway.admission.{rpm-limit=60,tpm-limit=100000,max-concurrency=5}`（M3 起切换为订阅套餐值）；Redis 不可用时准入 fail-closed 返回 503。

冒烟（读者注册/登录 → 服务令牌 → 模型 → 流式问答）：

```bash
curl -s http://127.0.0.1:8080/actuator/health
TOKEN=$(curl -s -X POST http://127.0.0.1:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"reader@bookfriend.local","password":"BookFriend#2026"}' | python -c "import json,sys;print(json.load(sys.stdin)['accessToken'])")
SK=$(curl -s -X POST http://127.0.0.1:8080/api/service-tokens -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"name":"bookfriend-cli"}' | python -c "import json,sys;print(json.load(sys.stdin)['token'])")
curl -s http://127.0.0.1:8080/v1/models -H "Authorization: Bearer $SK"
curl -sN http://127.0.0.1:8080/v1/chat/completions -H "Authorization: Bearer $SK" -H 'Content-Type: application/json' \
  -d '{"model":"bf-mock-1","stream":true,"stream_options":{"include_usage":true},"messages":[{"role":"user","content":"你好"}]}'
```

## BookFriend Phase 0 接入（零改动，只改 `.env`）

```dotenv
HARNESS_PROVIDER=bookfriend
HARNESS_MODEL=bf-mock-1
HARNESS_BASE_URL=http://127.0.0.1:8080/v1
HARNESS_API_KEY=sk-bf-xxxxxxxx        # 上面创建的服务令牌
HARNESS_PROTOCOL=chat_completions
HARNESS_CONTEXT_WINDOW=32768          # 取自 GET /v1/models 的 context_window
HARNESS_MAX_OUTPUT_TOKENS=4096        # 取自 GET /v1/models 的 max_output_tokens
# HARNESS_FALLBACK_* / HARNESS_THIRD_* 留空（单路由）
```

已验证链路：BookFriend 本地服务（真实 `openai_chat` 适配器 + 29 工具定义）→ 网关 `/v1/chat/completions` → mock 上游，SSE 逐帧透传、`tool_calls` 分片透传、BookFriend 执行 `list_books` 后回传工具结果继续下一轮，`chat_requests` 记录 `COMPLETED / UPSTREAM / prompt_tokens=17 / completion_tokens=9`。

## 已实现接口（M1）

| 接口 | 说明 |
|---|---|
| `POST /api/auth/register` · `/login` · `/refresh` · `/logout` | 读者账号（BCrypt cost 12）、Access JWT（HS256，30 分钟，`kid` 可轮换）、Refresh 不透明令牌（14 天、每次使用即轮换、重用检测吊销整族） |
| `POST /api/auth/device/start` · `/approve` · `/token` | 设备码配对（`userCode` 人类可读、10 分钟过期、`428 AUTHORIZATION_PENDING`、一次性兑换） | 同一路由的 `/api/auth/device/token` 在等待批准阶段对快于 `intervalS` 的重复轮询返回 `429 RATE_LIMITED`（`message` 以 `slow_down` 开头，RFC 8628），已批准/过期/已消费的设备码不受此节流影响。
| `GET /api/me` | 当前调用者 |
| `POST/GET /api/service-tokens` · `DELETE /api/service-tokens/{id}` | `sk-bf-` 服务令牌（只存 SHA-256；创建时仅显示一次；吊销立即生效） |
| `GET /v1/models` · `/v1/models/{id}` | OpenAI 列表 + `context_window/max_output_tokens/display_name/allowed` |
| `POST /v1/chat/completions` | 流式（SSE 字节级透传）/ 非流式转发；`tools`/未知字段完整透传；`include_usage` 注入与 usage-only 帧按客户端要求吞/转；错误按 §7.4 映射为 OpenAI 信封 |

## 已实现读者 API（M3 尾项）

| 接口 | 说明 |
|---|---|
| `GET /api/wallet` | 两桶余额/冻结/可用与总可用额度（micros） |
| `GET /api/wallet/ledger` · `/api/wallet/ledger.csv` | 本人分录（`beforeId` keyset + `limit` ≤200；CSV 上限 1000 行） |
| `GET /api/usage/requests` · `/api/usage/requests.csv` | 本人请求记录（keyset 分页；不含任何正文） |
| `GET /api/usage/requests/{requestId}` | 单条请求明细（本人作用域，他人/不存在统一 404 `NOT_FOUND`）：同列表字段 + 价格快照（`priceRuleId`、`inputUnitPriceMicrosPerMillion`、`outputUnitPriceMicrosPerMillion`、`holdMicros`）；`usageSource=ESTIMATED` 即估算计费 |

`POST /api/ops/users/{userId}/reset-password`（OPS）：生成一次性临时密码（`Tmp-…`，仅本次响应返回）、吊销该用户全部会话、写 `PASSWORD_RESET_BY_OPS` 审计；用于读者忘记密码的人工兜底，无自助邮件找回。
| `GET /api/notifications` | 站内通知（`unreadOnly`、keyset、`unreadCount`）；`POST /api/notifications/{id}/read`（归属校验）、`POST /api/notifications/read-all` |
| `GET /api/me/subscription` · `POST /api/me/subscription/renew` · `POST /api/me/subscription/cancel-renewal` | 订阅视图 / 续费 / 取消自动续费：`renew` 对**生效中且未签约自动续费**的订阅开放（提前续费——支付成功后 `period_end` 从当前到期时间顺延、本期余额保留、下一期额度按支付即入账，与 OPS `renew-now` 同一履约路径）；已签约自动续费 → 409 互斥（R1）。**取消自动续费（V10 解耦）**：本地先停扣（`auto_renew=0` + `cancel_requested_at`，续费任务此后永不再代扣），立即尝试渠道解约；渠道不可用时仍返回 200，视图 `agreementReleasePending=true`（保留 `auto_debit_agreement_no`），由续费任务每轮重试解约（`agreement_cancel_attempts/last_attempt_at`），确认后清空协议号并记 `agreement_cancelled_at`；完全释放后再取消 → 409。若取消申请前已进入 `PAYING` 的代扣随后仍成功，服务照常续期但写入 `RENEWAL_AFTER_CANCEL` 通知（V11，含订单号，指引联系运营按未使用周期退款），**不静默**、不自动退款 |
| `POST /api/me/subscription/change-plan` · `DELETE /api/me/subscription/change-plan` | **下期生效的套餐变更（V12，D2：不折算、不退差额）**：`{planCode}` 登记待生效目标（当前套餐/权益/余额不动；已是当前套餐 409、套餐不存在 404、已下架 409）；下一次续费（自动代扣或手动续费）按目标套餐**定价并履约**，`period_end` 重设在新周期时切换 `plan_id`、发放目标套餐额度并清空待生效字段；存在未支付（CREATED/PAYING 未过期）续费订单时变更/撤销均 409（订单已按旧目标定价）；`DELETE` 撤销待生效变更（无待生效 409）。订阅视图返回 `pendingChange: {planCode, planName, priceCents, includedMicros, periodDays, requestedAt} | null` |
| `POST /api/me/password` · `GET /api/me/sessions` · `DELETE /api/me/sessions/{familyId}` | 账号自救（仅 JWT 登录会话，服务令牌 403）：改密校验旧密码（错误 `401 INVALID_CREDENTIALS`）、新密码 8–72 位、吊销该用户全部旧 refresh token 并返回新令牌族；会话列表按 refresh token 家族聚合（`familyId/clientName/userAgent/createdAt/lastSeenAt`，只含仍有效的家族）；吊销他人或已失效家族返回 404，写 `PASSWORD_CHANGED` 审计 |

异步链路：`outbox_events` → `OutboxRelay`（`FOR UPDATE SKIP LOCKED` 抢占，每 2s，失败指数退避至 `relay-max-attempts` 后 FAILED）→ RocketMQ（`bf_payment_events` / `bf_settlement_retry`）→ `GatewayMessageListener`（幂等消费；失败 `RECONSUME_LATER` → `%DLQ%`）。`PAYMENT_SUCCEEDED` 写 `PAYMENT_OK` 通知并按阈值（默认 ¥1）触发每日一次的 `LOW_BALANCE`；`SETTLEMENT_RETRY` 幂等重放已冻结请求的结算。`@AuditLog`（order 100，`REQUIRES_NEW` 审计，失败重试 1 次后记录指标）与 `@WalletMutation`（order 400，事务内断言与不变量校验）切面已落地。

## M6：订阅体验补齐（P0 + P1）

- **续费扣款闭环（P0-1）**
  - 首次购买套餐时网关向渠道传 `outUserId`，模拟器收银台显示「开通自动续费」勾选框（默认勾选）；确认支付时在同一事务创建 `SIGNED` 协议（`vp_agreements`）并把 `agreementNo` 写入 `TRADE_PAID` 回调；网关回调成功后在订阅上记录 `auto_renew=1` 与 `auto_debit_agreement_no`。未勾选则 `auto_renew=0`。
  - `SubscriptionRenewalJob`（默认每 5 分钟，`bf.gateway.jobs.subscription-renewal-*`）：
    - 到期前 `bf.gateway.billing.renewal.reminder-days`（默认 3）天发 `RENEWAL_UPCOMING`（每期一次）；
    - 到期且已签约：生成幂等续费订单（`payment_orders.purpose='RENEWAL'`，幂等键 `sha256("renew:{subId}:{periodEndEpochSec}")`）→ 调渠道代扣（同 `outTradeNo` 重试幂等，不会重复扣款）→ 渠道返回 `PAID` 后**先把订单置为 `PAYING` 并落 `channel_trade_no`**，再走与回调相同的履约内核：清零上一周期未冻结余额、发新一期额度、`period_start/period_end` 前移，`advancePeriod` 同时清空宽限/失败计数/上次尝试时间；履约若异常，`PAYING` 订单由支付补单任务查单恢复，不依赖二次代扣；
    - 失败按 `retry-offsets-hours`（默认 `6,24`：首次失败后 6h、再 24h 各重试一次，共 3 次尝试；间隔以"上次失败时间" `renewal_last_attempt_at` 起算，停机恢复后不会瞬间打满）重试，每次失败写 `RENEWAL_FAILED`（带 `dedupe_key`）；`grace-hours`（默认 72h）结束仍未成功 → 状态 `EXPIRED`、清零未冻结订阅余额、关闭从未成功代扣（`CREATED`）的续费单、写 `SUBSCRIPTION_EXPIRED`，请求回退无订阅默认限流；
    - 未签约/关闭自动续费：到期进入宽限期（`grace_until`，写一次到期通知），宽限期内可手动续订；宽限结束同样过期清零；
    - 过期时若钱包仍有在途冻结（`hasActiveHold`），过期顺延到冻结结算/释放后的下一轮，避免持有中的额度变成"过期后仍可用"；
    - 续费订单不参与 `repairCreated` 预支付补偿；过期仅关闭 `CREATED` 的续费单，`PAYING` 单（渠道已知交易号，可能已扣款）保持打开并由查单/关单竞态补单结算。
  - 读者自助接口（`ReaderSubscriptionController`）：
    - `GET /api/me/subscription`：`active/status/planCode/planName/periodStart/periodEnd/autoRenew/agreementSigned/nextChargeAt/graceUntil/priceCents/includedMicros/periodUsedMicros/periodRemainingMicros/resetsAt/allowedModels/renewalFailures`（无订阅返回 `active=false,status=NONE`；已用额度来自本期订阅桶 `CONSUMPTION` 分录合计）；
    - `POST /api/me/subscription/cancel-renewal`：先同步调渠道解约成功才本地 `auto_renew=0` 并清空协议号；渠道失败返回 503/502 且本地不变；重复取消 409；
    - `POST /api/me/subscription/renew`：仅对已到期/过期订阅创建 `RENEWAL` 订单并返回 `payUrl`（未到期 409）；已签约自动续费的订阅返回 409「先取消自动续费」，避免与自动扣款并行生成两笔续费单；支付成功回调后按续费履约恢复周期。
  - OPS 演示/支持：`POST /api/ops/subscriptions/{userId}/renew-now`（仅 OPS、`@AuditLog(action="SUBSCRIPTION_RENEW_NOW")`）对已签约订阅立即代扣续费；提前续费从当前 `period_end` 顺延且不清当前余额；未签约返回 409。
  - 本地种子：演示读者订阅绑定 `vpa_seed_reader`；模拟器 `local` profile 启动时幂等写入对应 `SIGNED` 协议（`bf.virtualpay.dev-seed.enabled=true`），可按需用 `renew-now` 演示扣款续费。
- **额度用尽路径（P0-2）**
  - `NotificationService.maybeQuotaWarn` 在结算后检查：本期订阅额度已用 ≥ 80% 时写一次 `QUOTA_WARN`（dedupe `quota_warn:{subId}:{periodStartEpochSec}`）；`LOW_BALANCE` 维持原逻辑。
  - `402 INSUFFICIENT_BALANCE` 的 `error` 增加可选 `actions`（OpenAI 兼容的增量字段）：`TOP_UP{productCodes}`（在售额度包）、`UPGRADE{planCodes}`（在售套餐，排除当前套餐）、`WAIT_RESET{at}`（当前订阅 `periodEnd`）；`/api/*` 与 `/v1/*` 两套信封一致，`Accept: text/event-stream` 下仍是 JSON 信封。
  - `429 RATE_LIMITED` 的 `error` 增加可选 `retryAfterSeconds`（与 `Retry-After` 头一致）。
- **用量汇总与模型倍率（P1）**
  - `GET /api/usage/summary[?from=&to=]`（默认当前订阅周期，无订阅默认近 30 天；仅一个参数/区间倒置/超过 400 天返回 400）：`wallet`、`subscription`、`byModel[]`（requests/failedRequests/promptTokens/completionTokens/costMicros/multiplier）、`byClient[]`（按 `client_feature`）、`daily[]`、`failedRequests{failed,charged,released,chargedMicros}`、`recentDailyBurnMicros`（近 7 日合计/7）、`estimatedDaysRemaining`（总可用额度 / 日均，近 7 日无消耗为 `null`）、`actions`（同 402）。失败口径：成功状态为 `COMPLETED`，`SETTLED` 且 `cost_micros>0` 计 `charged`（估算结算），`RELEASED` 计 `released` 不计费。
  - 模型相对倍率：`PricingService.multiplierFor(model)` = 当前生效输入单价 / 当前生效全模型最低输入单价（基准模型 1.00，四舍五入 2 位）；缓存与价格缓存同生命周期（运营新增价格版本 evict 同时清 `pricing:baseline`）；`/v1/models` 返回扩展字段 `x_bf_multiplier`（无有效价格时省略），`usage/summary.byModel` 同步返回 `multiplier`。
  - 读者页（`/reader`）新增「我的套餐」（周期/已用/剩余/自动续费/下次扣款/宽限期/失败次数，取消自动续费、手动续订并给出收银台链接）与「用量汇总」（区间、近 7 日日均、预计可用天数、失败计费口径、按模型倍率表、下一步建议），全部 DOM API + `textContent`，满足 CSP。
- **数据库迁移**：网关 `V7__subscription_renewal_and_notifications.sql`（`payment_orders.purpose`、`subscriptions.auto_debit_agreement_no/grace_until/renewal_failures`、`notifications.kind` 新增 5 类）与 `V8__renewal_last_attempt.sql`（`subscriptions.renewal_last_attempt_at`，R1）；模拟器 `V3__agreements.sql`（`vp_agreements` 表、`vp_trades.agreement_out_user_id/agreement_no`）。
- **模拟器新增接口**（RSA2 签名与既有商户接口一致）：`POST /vp/v1/agreements/debit`（幂等 `outTradeNo`、协议状态校验、生成 PAID 交易并走标准 `TRADE_PAID` 回调）、`POST /vp/v1/agreements/cancel`、`POST /vp/v1/agreements/query`；收银台 `signAgreement` 勾选项与 `agreementNo` 回调字段；交易查询 `/vp/v1/trades/query` 与日账单交易行同步返回 `agreementNo`（R1）。
- **配置**：`bf.gateway.billing.renewal.{grace-hours,reminder-days,retry-offsets-hours}`；`bf.gateway.jobs.subscription-renewal-enabled/interval-ms`（替换原 `billing-period-*`）；`bf.virtualpay.dev-seed.enabled`（仅 local）。
- **测试**：gateway **145 例**（新增 `SubscriptionRenewalIntegrationTest` 11 例、`ChatGatewayIntegrationTest` +3 例：402 actions、80% 预警、用量汇总/倍率/空用户/参数校验；`SchemaAndMapperIntegrationTest` 升至 V8；`BillingIntegrationTest` 续费 2 例改写为新契约并新增签约状态 1 例；`ArchitectureTest` 11 条通过）+ virtualpay **19 例**（新增 `AgreementIntegrationTest` 5 例，其中签约用例同时断言 merchant query 返回 `agreementNo`、未勾选用例断言为 null）= **164 例 0 失败**；Spotless / SpotBugs / JaCoCo ≥70% 通过。
- **R1 边界修复（2026-12-31）**：
  - 查单/对账补单保留签约信息：`TradeQueryResult`/`BillTrade` 增加 `agreementNo`；`VirtualPayChannel.query/fetchBill` 解析；`onTradePaidFromQuery` 透传给 `applyTradePaid`；首购回调丢失经查单补单后 `auto_renew=1` 且协议号落库。
  - 代扣成功先落 `PAYING`：`attemptAutoDebit` 与 `renewNowByOps` 在履约前条件更新订单为 `PAYING` 并写 `channel_trade_no`；履约异常时由 `PaymentMaintenanceService.queryPaying` 查单恢复；`closeOpenRenewals` 只关闭 `CREATED` 续费单；手动续订与已签约自动续费互斥（409）。
  - 重试间隔按上次失败时间：V8 `renewal_last_attempt_at`；`prepare` 以 `failures` 与 `last_attempt_at + offsets[failures-1]` 判定是否到期，三次尝试用尽后不再发起。
- **已知边界**：宽限期状态仍沿用 `ACTIVE` 不新增枚举值（`grace_until` 明示）；手动续订仅针对已到期/过期订阅（提前续费可用 OPS `renew-now` 或等 P2 的主动续订）；P2（套餐权益包装、升降级）与明确移除项未实施。

## 已实现运营 API（M4，全部要求 OPS 角色 JWT）

| 接口 | 说明 |
|---|---|
| `GET/POST /api/ops/channels` · `GET/PATCH /api/ops/channels/{id}` | 通道管理：API Key 以 AES-GCM 加密只写不读（响应仅 `sk-...abcd` 末 4 位，审计入参自动脱敏）、baseUrl 命中 `bf.gateway.ops.upstream-allowed-hosts` 白名单（默认 `127.0.0.1,localhost`，支持 `*.domain`）、支持权重/并发/模型列表/启停/Key 轮换 |
| `GET/POST /api/ops/pricing-rules` | 价格版本只增不改（`effective_from` 唯一），新增后立即失效价格缓存；历史请求快照不变 |
| `GET/POST/PATCH /api/ops/plans` · `/api/ops/credit-packs` | 套餐与额度包配置（编码不可变；`allowedModels` 为空或 `[]` 表示不限模型） |
| `POST /api/ops/wallet-adjustments` | 人工调账（`Idempotency-Key` 必填幂等）：金额有符号、单次上限 `bf.gateway.ops.max-adjustment-micros` 默认 ¥100、原因必填；负数受「余额 − 冻结」守卫；写 `USER_* ±A / SYS_ADJUSTMENT ∓A` 平衡分录；可传 `reconciliationItemId` 同事务处置差异；外层 `@AuditLog`（成功/失败）+ 事务内 `WALLET_ADJUST_BOOKED` 强一致审计 |
| `POST /api/ops/orders/{orderNo}/refunds` | 运营发起退款（原因必填、`Idempotency-Key` 幂等、审计 `REFUND_APPLY_OPS`，复用读者退款资格与幂等入账流程） |
| `GET /api/ops/orders` · `/api/ops/refunds` | 订单/退款单 keyset 查询（可过滤状态/用户/订单号） |
| `POST /api/ops/reconciliation/runs` · `GET /runs` · `GET /items` · `GET /items/{id}` · `POST /items/{id}/resolve` | 手动触发 `USAGE`/`LEDGER`/`PAYMENT` 对账（bizDate 默认昨日，幂等）；差异可按 `kind/status/type/requestId/orderNo/beforeId` 过滤；处置 `CONFIRM`/`IGNORE` 必须填写说明并写审计；已处置差异不会被同一运行重开 |
| `GET /api/ops/overview` | 运营总览：净收入（实付−退款）、今日消耗/请求/失败、各 kind 未闭环差异数、outbox 待投递/失败、渠道状态与熔断状态 |
| `GET /api/ops/users` · `PATCH /api/ops/users/{id}/status` | 用户与钱包余额查询；停用/启用（原因必填、不可停用自己或最后一个运营账号；停用立即吊销 refresh 令牌与服务令牌并驱逐 Redis 缓存） |
| `POST /api/me/tickets` · `GET /api/me/tickets` · `GET /api/me/tickets/{ticketNo}` · `POST /api/me/tickets/{ticketNo}/messages` | 读者争议工单（V13）：提交（`category` ∈ BILLING/USAGE/ACCOUNT/OTHER；`subject` 4–120、`description` 4–2000；可选 `requestId` / `orderNo` 且必须属于本人，否则 400 并说明；未结案 OPEN/IN_PROGRESS 工单 ≥5 时 409）；列表 keyset 分页；详情仅本人（他人/不存在统一 404）；读者追加回复（已结案的工单 409；已解决 RESOLVED 的工单因读者追问自动重新打开为 IN_PROGRESS/OPEN 并清空结论字段） |
| `GET /api/ops/tickets` · `GET /api/ops/tickets/{ticketNo}` · `POST /api/ops/tickets/{ticketNo}/claim` · `/messages` · `/resolve` · `/close` | 运营工单队列（`?status=` 过滤、带读者邮箱）；认领（幂等，被他人认领 409）；回复（未认领自动认领，通知读者 `TICKET_REPLY`）；解决（`resolution` ∈ EXPLAINED/REFUNDED/ADJUSTED/NO_ACTION + `note` 4–500，通知读者 `TICKET_RESOLVED`；退款/调账仍走各自审计接口）；结案（仅 RESOLVED → CLOSED，之后读者需新开工单）；四个写操作全部 `@AuditLog`（TICKET_CLAIMED/TICKET_REPLIED/TICKET_RESOLVED/TICKET_CLOSED，目标 `TICKET:ticketNo`） |
| `POST /api/me/tickets/{ticketNo}/attachments` · `GET /api/me/tickets/{ticketNo}/attachments/{attachmentId}` | **工单附件（V15）**：读者仅本人可上传/下载；PNG/JPEG/WebP/PDF/纯文本，服务端校验 magic bytes、≤2 MB、每工单 ≤5 个；已结案 409；下载 `X-Content-Type-Options: nosniff` + `Content-Disposition: attachment`，他人/不存在统一 404 |
| `GET /api/ops/tickets/{ticketNo}/attachments/{attachmentId}` · `POST /api/ops/tickets/{ticketNo}/refund` | 运营下载附件；对工单关联订单发起全额退款（`{reason}` 4–200 字；幂等键 `support-ticket:{ticketNo}` 绑定工单号；写 `TICKET_REFUND` + `REFUND_APPLY_OPS` 审计；无关联订单 409；工单已有关联退款单时幂等返回）；`resolve` 选 `REFUNDED` 时必须有 `refundNo` 或关联订单已退款，否则 409 |
| `POST /api/auth/password/forgot` · `POST /api/auth/password/reset` | **自助找回密码（V14，走 mock 外发通道）**：`forgot {email}` 恒返回同一句通用文案（不泄露邮箱是否注册），账号存在且 60 秒内未请求过时生成 6 位验证码（只存 sha256、10 分钟有效、5 次尝试、一次性），写入 `outbound_messages`（`EMAIL`，mock 不会真发）；`reset {email, code, newPassword}` 校验验证码后更新 bcrypt、吊销该用户全部 refresh token，错误验证码计入尝试次数；新密码 8–72 位 |
| `GET /api/ops/outbound-messages` | OPS 查看 mock 外发通道最近消息（含验证码，仅供本地演示/测试；`limit` ≤ 100） |
| `GET /api/ops/audit-logs` · `GET /api/ops/requests` | 审计日志与全站请求 keyset 查询（不含对话正文）；`requests` 支持 `userId/status/model/requestId/beforeId/limit`，其中 `requestId` 为读者复制来的请求编号，可精确查扣费争议的该条请求（同理可用 `?orderNo=` 查退款/订单） |

对账口径（默认每 5 分钟由 `ReconciliationJob` 对昨日业务日执行 `USAGE`+`LEDGER`，可配 `bf.gateway.jobs.reconciliation-*`）：
- `USAGE`：当日 `SETTLED` 请求 `cost_micros` = 用户消耗分录合计（`REQUEST_LEDGER_MISMATCH`）、`holds.status=SETTLED` 一致（`HOLD_SETTLE_MISMATCH`）、过期仍 `HELD`（`STUCK_HELD`）；沿用既有 `LATE_USAGE_UNSETTLED`/`SETTLE_INVARIANT_VIOLATION` 即时差异单。
- `LEDGER`：钱包两桶余额 = 账本账户合计（`WALLET_LEDGER_MISMATCH`）、钱包冻结 = 全量 `HELD` hold 之和（`WALLET_HOLD_MISMATCH`）、分录组借贷平衡（`LEDGER_GROUP_IMBALANCED`）。
- 差异单一律只追加 `OPEN`，绝不改请求/订单/钱包/账本金额；同一运行内按稳定 `dedupe_key` 幂等（处置后不重开）。

CORS：`bf.gateway.cors.allowed-origins`（`GATEWAY_CORS_ALLOWED_ORIGINS`，逗号分隔精确 `http(s)://host[:port]` 来源；禁止 `*` 与路径，启动 fail-fast；默认空=仅页面同源；不允许 credentials，Bearer 令牌经 `Authorization` 头传递），仅对 `/api/**` 与 `/v1/**` 生效，暴露 `X-Trace-Id`/`Content-Disposition`/`Retry-After`。安全响应头：`Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; ...; frame-ancestors 'none'`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: strict-origin-when-cross-origin`、`X-Frame-Options: DENY`。

## M5：压测、展示包与公网 demo

- **压测工具**（`tools/loadtest/loadtest.py`，纯 Python 标准库 asyncio，说明见 [`tools/loadtest/README.md`](tools/loadtest/README.md)）：
  - A 层在途 SSE 流阶梯（500→5000，多钱包池）、B 层直连 mock vs 经网关 TTFT 开销、C 层同钱包 500/1000 并发 hold+settle（generous + tight 两档）、D 层故障注入（上游 429、流截断按估算结算、熔断打开/半开恢复、Redis 停机 fail-closed 503）；
  - 每层通过真实 `/api` 注册读者 → OPS 调账 → 服务令牌，结束后用读者 API 校验 `钱包 = 账本`、无残留冻结、余额 = 初始额度 − 成功数×106。
- **实测结果**（详见 [`docs/benchmark.md`](docs/benchmark.md) 与 `docs/benchmark/raw-*.json`，本机 Windows 11 / 16C / 16GB / Corretto 21 / MySQL 8.0.44 / Redis 5.0.14）：
  - A 层：500→5000 并发 SSE 流 **全部 100% 成功**（5000/5000），吞吐 201–234 req/s，服务端冻结 p95 8–14ms，钱包=账本全通过；吞吐受本机 MySQL 写事务（fsync=1）限制，非 SSE 转发瓶颈；
  - B 层：并发 8 / 800 请求，TTFT p95 额外开销 **31.02ms**（p50 +27.65ms，满足 <30–50ms）；并发 64 饱和观察（205 req/s、+466ms）记录为数据库写入天花板；
  - C 层：同钱包 500/1000 并发 500/500 与 1000/1000 全部成功、紧额度精确 402 无 5xx、零透支、无冻结残留、钱包=账本，服务端冻结 p95 5.6–11.2ms；同钱包按用户串行化端到端延迟作为已知上限记录；
  - D 层：429 映射不扣费、截断流落 `UPSTREAM_FAILED/ESTIMATED` 按产出扣 16 micros/条、熔断 12 次失败后 6 次快速失败（35–49ms）并在 11s 后恢复、Redis 停机 8/8 `503 DEPENDENCY_UNAVAILABLE` 且 0 请求落库；每次校验钱包=账本。
- **JMH 微基准**（`gateway-app/src/test/java/com/bookfriend/gateway/benchmark/MeteringBenchmark.java`，`scripts/run-jmh.sh`）：`CostCalculator` 64.5ns、`TokenEstimator.estimatePrompt` 516ns、`CompletionEstimator` 20.6ns、错误映射 8.2ns（均 ns 级，不构成热路径瓶颈）。
- **压测发现并修复的真实缺陷（均先红后绿补回归测试）**：
  1. `/v1/*` 错误响应在 `Accept: text/event-stream` 下未显式设置 JSON Content-Type，错误派发被安全链处理成 `401 TOKEN_INVALID`（本应 402/404）；修复错误信封固定 `application/json`；
  2. 跨钱包并发结算在 `ledger_accounts` 热点系统账户上因 `INSERT IGNORE` 重复键锁死锁；修复 `WalletService.ensureAccount` 先无锁查询、缺失才插入；
  3. 同钱包 500 并发时请求各自占用 Hikari 连接等待钱包行锁，耗尽 60 连接池并大量 500；新增 `WalletGate`（512 段公平 `ReentrantLock`）在事务开始前按用户串行化（`ChatAdmissionService`/`ChatBillingService` 改用 `TransactionTemplate`），数据库行锁/条件 UPDATE 仍是资金权威。
- **Mock 上游故障注入**：`/__mock/control`（`X-Mock-Control-Key` 校验）支持动态设置 `ttftMs`/`chunkIntervalMs`/`includeUsage`/`forceStatus`（429/500）/`abortAfterChunks`；`MockUpstreamServerTest` 3 例覆盖。
- **工程配置**：Hikari `connection-init-sql: SET SESSION innodb_lock_wait_timeout = 3`；关键 Timer（wallet hold/settle、ttft、upstream duration）开启 Prometheus 直方图桶；JMH 仅 test scope 依赖（`jmh-core`/`jmh-generator-annprocess` 1.37）。
- **展示包**：[`docs/portfolio.md`](docs/portfolio.md)（角色-痛点-架构 Mermaid 图、9 个取舍故事、简历条目、面试追问提纲）。
- **公网 demo（当前运行拓扑）**：本机跑完整栈（gateway `local,mock` + virtualpay-simulator `local` + MySQL/Redis/RocketMQ），服务器 `121.40.101.21` 只跑 Nginx，通过 `ssh -R` 反向隧道连接本机 8080/8090；无域名，入口 `http://121.40.101.21:8443`（`/vp/` 转发模拟器收银台，其余转发网关；`/actuator/*` 除 health 外 404；限流 40r/s）。演示账号为本地种子 `reader@bookfriend.local` / `ops@bookfriend.local`（密码同本地开发种子），仅演示数据、虚拟支付不产生真实资金。服务器旧 Nginx 配置已备份到 `/root/backup-bf-demo/`。

## 里程碑

见 [../架构设计.md](../架构设计.md) §13（M1 记录 §18，M2 记录 §19）。M4 已完成：日终对账（USAGE/LEDGER）与差异处置、运营接口与内置运营/读者/设备页、人工调账与运营退款、通道/价格/商品运营配置、CORS 白名单、OpenAPI 契约、`Asia/Shanghai` 日切。M2 已完成：版本化估算规则（`v1`，ASCII 4:1 上取整 + 其他 1:1）、`CostCalculator`（BigInteger 向上取整）、价格版本快照、两桶钱包（订阅桶优先）/复式账本（只追加、组内合计 0）/hold→settle/release、SKIP LOCKED 清扫器、402 额度不足、Lua 准入限流（RPM/并发/TPM/通道 + 凭据端点固定窗口）、`late_usage_unsettled`/`settle_invariant_violation` 差异单；验证 gateway 81 例 + virtualpay 7 例 = 88 例。M3：套餐/订阅/周期发放、VirtualPay、outbox+RocketMQ、`/api/wallet`、`/api/usage/requests`。

> 第十轮补充：`V14` 新增 `outbound_messages`（mock 邮件/短信通道）、`password_reset_codes` 与 `device_codes.last_polled_at`；取消自动续费后仍到账的续费除 `RENEWAL_AFTER_CANCEL` 通知外，还会自动生成 `PAYMENT/RENEWAL_AFTER_CANCEL` 待处理差异单（OPEN，`order_no` 定位、去重键按订单），供运营按未使用周期退款；待解约渠道补偿改为指数退避（5m 起、6h 上限，满 5 次打 `subscription_agreement_release_stuck` 告警日志并计入 `bf.gateway.subscription.agreement.release{outcome}` 指标）；`/ops` 网页新增「争议工单队列」「外发消息（mock）」两个区块，登录面板加入「忘记密码？」流程。

> 第十一轮补充（智能工单系统开工前准备）：`V15` 给 `support_tickets` 增加 SLA 字段（`first_response_due_at`/`resolve_due_at`/`first_responded_at`/`first_response_breached_at`/`resolve_breached_at`）与 `refund_no`，新增 `support_ticket_attachments`；SLA 截止按 `bf.gateway.support.first-response-minutes`（默认 240）与 `resolve-minutes`（默认 1440）在建单时写入，`SupportSlaJob` 每 60 秒扫描一次（`bf.gateway.jobs.support-sla-*`），首次超时/解决超时各记一次时间戳，发 mock 邮件到 `bf.gateway.support.ops-alert-email`（落 `outbound_messages`，模板 `SUPPORT_SLA_BREACH`，`/ops` 外发区可见），并计入 `bf.gateway.support.sla.breached{kind}` 指标；`/reader` 网页新增「我的工单」区（列表/新建/详情/回复/附件/SLA），`/ops` 工单队列新增 SLA 列、附件下载与「对关联订单全额退款」按钮；`app.js` 的 `BF` 增加带鉴权的 `download`/`upload` 助手。设计判断与 L1/L2 规划见 [../智能工单系统设计.md](../智能工单系统设计.md)。
| `GET /api/ops/tickets/{ticketNo}/timeline` · `GET /api/me/tickets/{ticketNo}/timeline` | **工单时间线（V18 观测性）**：`audit_logs` 成功记录（`TICKET_CREATED/CLAIMED/REPLIED/RESOLVED/CLOSED/REFUND/ASSIGNED/RELEASED/RETRIAGED`）+ 读者补充 + 评价；运营视角带操作人显示名/邮箱；读者视角只返回可见子集（隐藏派发/回池/改写分诊）且不含内部 id/邮箱（非本人 404、读者调运营端 403） |


> 第十二轮补充（智能工单 L1/L2 + D 组落地）：`V16__support_staff_triage_kb.sql`（`support_staff` 工作人员档案：`user_id/display_name/categories/max_open/on_duty`；`support_tickets` 增 `priority/priority_source/tags/triage_rule/possible_duplicate_of/escalated_at/assigned_at/reopen_count`；`kb_articles` 知识库）与 `V17__support_assistant_csat_storage.sql`（`assistant_runs`；`support_ticket_messages.assistant_run_id`；`support_tickets.satisfaction/satisfaction_note/rated_at`；`support_ticket_attachments.storage/storage_key`，`content` 允许为空）。L1：建单规则分诊（P1/P2/P3 + 标签 + `triage_rule` + 重复提示）、运营改写分诊 `POST /api/ops/tickets/{ticketNo}/retriage`（审计 `TICKET_RETRIAGED`）；工作人员 `GET/POST /api/ops/staff`、`GET /api/ops/staff/suggest?category=`；派发 `POST /api/ops/tickets/{ticketNo}/assign`（`{staffId}`）、`/auto-assign`、`/release`（审计 `TICKET_ASSIGNED`/`TICKET_RELEASED`）；读者视图不暴露 `assignedOpsId`，只给 `staffName`（显示名或「工作人员」）；SLA 首响超时打 `escalated_at` 且已派发未回复的工单退回共享池（指标 `ESCALATED_RELEASE`）；`GET /api/ops/tickets/{ticketNo}/evidence` 只读证据包（订单/退款/请求/订阅/钱包/对账差异/历史工单 + `evidenceRefs`）；`GET /api/kb/articles?q=`（确定性打分：整词 标题 5/关键词 3/正文 1，中文按字符二元组兜底 ≤4，最多 3 条）、`POST /api/kb/articles/{id}/feedback`、`GET/POST /api/ops/kb/articles` + `PUT /api/ops/kb/articles/{id}`（审计 `KB_ARTICLE_UPDATED`）、指标 `bf.gateway.support.kb{outcome}`；`GET /api/ops/support/metrics`（负载、首响/解决中位数、首响/解决达标率、重开率、满意率、知识库有帮助率，分母为 0 返回 null）。L2：`TicketAssistant` 模板 + 可插拔 OpenAI 兼容 LLM（`bf.gateway.support.assistant.*`），`POST /api/ops/tickets/{ticketNo}/assistant {kind: SUMMARY|DRAFT|ACTIONS}`、`GET …/assistant/runs`、`GET /api/ops/support/assistant/status`；输出 schema 校验（≤120/≤500 字、动作 ⊆ 4 枚举且 1–4 个），超时/HTTP/非法 JSON/非法动作全部降级模板并记 `FALLBACK`；读者正文放 `<reader_content>` 围栏、不发送邮箱，生成结果只入 `assistant_runs`，**不自动发送**；`POST …/messages` 可带 `assistantRunId` 采用草稿（仅 DRAFT 且属于本工单，写入消息 `assistant_run_id`）。D 组：`POST /api/me/tickets/{ticketNo}/satisfaction`（仅 RESOLVED/CLOSED 一次）、`SupportSlaService.autoCloseResolved`（默认 7 天后自动结案，`bf.gateway.support.auto-close-days`）、`POST /api/ops/tickets/{ticketNo}/attachments` 运营上传证据、EICAR 特征拒绝（「附件未通过安全扫描」）、`bf.gateway.support.attachment-storage=db|file` + `attachment-dir`（file 时按 sha256 落盘、行内 `content` 为空）。网页：`ops.js` 增工作人员/知识库/指标区块与工单详情分诊改写、派发、证据包、助手（草稿填入回复框）、运营上传；`reader.js` 增建单前知识库检索、处理人与满意度评价。测试：新增 `SupportTriageDispatchIntegrationTest`(4)、`SupportKbLifecycleIntegrationTest`(3)、`SupportAssistantTemplateIntegrationTest`(1)、`SupportAssistantLlmIntegrationTest`(1)、`SupportAttachmentFileStorageIntegrationTest`(1)，`SchemaAndMapperIntegrationTest` 升 V17，`OpsPlatformContractIntegrationTest` 补 15 条 OpenAPI 路由与页面断言；全量 `mvn -B verify` 见交接文档。

> 第十七轮补充（智能工单可观测三件套，V18）：`V18__kb_interactions.sql` 新增 `kb_interactions`（`user_id/article_id/kind/query_text/created_at`，append-only；`GET /api/kb/articles` 记录 `SEARCH`、`POST /api/kb/articles/{id}/feedback` 记录 `HELPFUL/UNHELPFUL`）。`GET /api/ops/support/metrics` 扩展：根对象新增 `kbSearchCount / kbHelpfulFeedbackCount / kbDeflectedCount / kbDeflectionRate`（拦截口径：有帮助投票且窗口内未建单；窗口 `bf.gateway.support.kb-deflection-window-minutes` 默认 1440），并新增嵌套 `assistant`：`{runs,draftRuns,okRuns,fallbackRuns,fallbackRate,adoptedDrafts,verbatimAdoptions,editedAdoptions,adoptionRate,editRate,avgLatencyMs}`（采纳/原样/修改由 `support_ticket_messages.assistant_run_id` 与 `assistant_runs.output_json` 的 `text` 比对）。新增 `SupportTimelineService` 与两个时间线端点（见上表）；`/ops` 工单详情新增「处理时间线」与指标区助手/拦截展示，`/reader` 新增「处理时间线」。测试：新增 `SupportObservabilityIntegrationTest`（2 例：助手采纳/原样/修改/降级指标 + 双视角时间线与隐私守卫；知识库拦截计数与比率），`SchemaAndMapperIntegrationTest` 升 V18 并断言 `kb_interactions` 列，`OpsPlatformContractIntegrationTest` 补 2 条 OpenAPI 路由与页面断言。演示脚本与架构见 [../智能工单演示脚本与架构.md](../智能工单演示脚本与架构.md)。

> 第十八轮补充（功能完整性审查 + 架构解耦，2027-01-01）：用 5 个子代理分域只读精读全部 303 个主源码文件，产出功能清单、身份×路由矩阵与 111 条完整性缺口（高 10 / 中 45 / 低 56），完整清单与解耦方案见 `../重构/00-功能全景与解耦实施.md` 及同目录 5 份分域报告。本轮落地解耦（业务行为不变，唯一语义修复为 `@PreAuthorize` 拒绝返回 403）：
> - 新增 `com.bookfriend.gateway.port` 端口层（17 个跨域读写端口 + 中性 DTO，实现类 `*Impl` 留在所属域）：`WalletProvisioner`、`PasswordResetNotifier`、`WalletBalanceQuery`、`ConsumptionQuery`、`BillingQuotaQuery`、`OrderEvidenceQuery`、`RequestEvidenceQuery`、`SubscriptionEvidenceQuery`、`WalletEvidenceQuery`、`ReconDiffQuery`、`ReconciliationSink`、`UsageDiffRecorder`、`EntitlementQuery`、`BillingAlertNotifier`、`UserLookup`、`UserDirectory`、`AuditTrailQuery`。
> - 平台设施与类归位：`AuthPrincipal` → `common.security`；幂等 Mapper/Row/XML → `aop`；Outbox Mapper/Row/XML → `outbox`（新增 `OutboxAppender`）；`@WalletMutation` 及其切面 → `wallet.aop`；`ErrorActionService` → `billing.service`（`common.api.ErrorActionProvider` 接口）；`AdmissionGate/AdmissionLease` → `gateway.admission`（删除根 `service` 包）；`OpsRefundService` → `payment.service`；`GatewayMessageListener` → `mq` 包；读者工单/知识库控制器 → `support.web`；运营目录/计价/账号/用户/通道服务分别下沉 `billing.service`/`metering.service`/`auth.service`/`gateway.upstream`；运营订单/退款查询 → `payment.service.PaymentOpsQueryService`，审计查询 → `aop.service.AuditQueryService` 与 `AuditTrailQueryImpl`。
> - `ArchitectureTest` 在原有 10 条基础上新增/收紧 10 条：`common` 纯叶子、`aop`/`wallet` 仅依赖 `common`+`port`、`notify` 仅依赖 `common`+`port`+`config`、`reconciliation` 仅依赖 `common`+`aop`+`port`、`metering`/`support` 依赖白名单、仅 `auth`（及种子）可触身份持久化、`admin` 不触他域 mapper、任何域不依赖 `admin`/`query`、运营控制器必须 `@PreAuthorize`。
> - 验证：`mvn -B clean verify` → gateway **182 例** + virtualpay **19 例** = **201 例 0 失败**（Spotless/SpotBugs/JaCoCo/ArchUnit 全过）；提交 `77d591e`。剩余解耦路线（`billing ⇄ payment` 端口化、`query` 读模型端口化、admin 剩余模型泄露、`GatewayProperties` 拆分、大类拆分）与 111 条缺口优先级见 `../重构/00-功能全景与解耦实施.md` §3.3 与 §二。

> 第十九轮补充（缺口复核 + P0 修复，2027-01-01 晚）：逐条复核上轮 111 条缺口（0 驳回，9 条修正表述/范围），另补 15 条同根因新缺口，合计 **126 条（高 10 / 中 52 / 低 64）**，记录为 `../重构/缺口文档（复核确认版）.md`，修复计划见 `../重构/缺口修复计划.md`。本轮完成 **P0 全部 10 组（含 1 组部分）**：
> - 身份即时失效（AUTH-1/OPS-2/AUTH-2/AUTH-NEW-2）：`V19` 增 `users.token_version`；JWT 签发带 `tv`，验证回查 `users.status/role/token_version`；`CredentialRevocationService` 统一递增版本 + 吊销 refresh 族 + `sk-bf-` 令牌 + 作废 APPROVED 设备码（改密、自助重置、OPS 重置、OPS 启停均接入）；续费候选 SQL 排除 DISABLED 用户；`UserDirectory.isOps` 仅认 ACTIVE OPS 且工作人员列表/建议过滤停用账号。
> - 外发脱敏（OPS-3）：`GET /api/ops/outbound-messages` 返回脱敏视图（无 `code`、邮箱/手机掩码、正文验证码 `******`）。
> - 回调落库（PAY-3/PAY-NEW-1）：`V20` 扩 `payment_callbacks.event_type/result` 到 64；拒绝记录字段截断、超 8KB payload 不落库；落库失败不再吞错（记 ERROR 并 500）。
> - 工单退款真实性（SUP-7/SUP-NEW-1）：`REFUNDED` 结论要求对应退款单 `SUCCESS`（`OrderEvidenceQuery.findRefund`）；APPLYING/FAILED 拒判；FAILED 退款换幂等键 `…:retry:{oldRefundNo}` 可重试。
> - usage 安全解析（MONEY-2/MONEY-14）：`SseEventInspector.parseTokenCount` 仅接受 0..10,000,000 的整数，流式/非流式统一走它；`max_tokens` 按 long 校验范围。
> - 超额成本不免单（MONEY-1）：`WalletService.settle` 在 `cost > hold` 时释放 hold 并从可用余额补扣（订阅桶优先），不足记 `wallet_settle_shortfall` 日志，账本只记实收。
> - 目录护栏（OPS-1）：套餐有在售订阅时禁改价格/周期/额度/限流/模型与上下架（409）；续费遇历史 INACTIVE 套餐不再 EXPIRE 存量订阅。
> - 调度与 outbox（PAY-2）：`SchedulingConfig` 4 线程调度池；`OutboxRelay` 改「短事务认领 SENDING(60s 租约) → 事务外发 MQ → 短事务回写」；`V21` 放宽 outbox 状态约束。
> - 订阅退款（PAY-1）：`RefundService` 允许 `PLAN` 订单仅运营全额退款（grant 未用 + 当前周期 + 订阅桶足额），退成功后 `WalletService.refundSubscriptionCredit` 回冲并由 `SubscriptionService.expirePeriodFundedBy` 作废周期。
> - 其余安全项（AUTH-6/AUTH-NEW-1/AUTH-7 部分/SUP-1 部分）：forgot/reset/device-approve 限流 + 登录 email 维度锁定；`forward-headers-strategy=native` + `tomcat.remoteip.internal-proxies`；补 `PASSWORD_RESET`/`DEVICE_APPROVED`/`SERVICE_TOKEN_*`/`KB_ARTICLE_CREATED` 审计；工单 reply/resolve/close/refund/release/retriage 校验受理人。
> - 验证：`mvn -B clean verify` → gateway **187 例** + virtualpay **19 例** = **206 例 0 失败**（Spotless/SpotBugs/JaCoCo/ArchUnit 全过）。未完成（P1/P2）：SUP-2/AUTH-3 角色分档（并入 OPS-5）、AUTH-7 剩余审计点、P0-9 专属测试、SUP-8 事务边界，以及 52 中 / 64 低危与剩余解耦项，清单见 `../重构/缺口修复计划.md`。

> 第二十轮补充（P1-A 缺口修复，2027-01-01 晚）：完成 19 条中危缺口：`[DONE]` 精确判定、客户端中断标记、结算通知改 `afterCommit`、空通道目录释放、release DB 异常兜底、取消后手动续费误判（按订单创建时间）、`renew-now` 幂等键统一、`PAYMENT_OK` 本地同事务写入、回调失败释放 nonce、`V22` 增 `RENEWAL_GRACE` 与通知插入容错、`LONG_PAID_REPAIRED` 记 RESOLVED、已 SUCCESS 退款幂等重放、认领校验值班/类别/容量（有档案时）、建单锁读者并发上限、RESOLVED 禁读者上传、助手提示词围栏加固、重开重算 SLA、最后一条 ACTIVE 通道守卫、4 类工单/附件/助手审计。验证 `mvn -B clean verify` → gateway **188** + virtualpay **19** = **207 例 0 失败**。剩余 P1 与 P2 清单见 `../重构/缺口修复计划.md`。

> 第二十一轮补充（P1-B 缺口修复，2027-01-01 晚）：完成 10 条：`AUTH-4` 服务令牌过期（`V23 compliance` 90 天）+ 每用户 10 个上限 + 缓存有效期校验；`PAY-5` 每日对账任务补 PAYMENT 对账；`PAY-6/PAY-15` 差异单唯一索引 + 稳定 dedupe 键；`PAY-7` 过期 CREATED 订单本地关闭 + 修复重预付过滤；`PAY-11` 退款成功站内信 `REFUND_OK`；`PAY-17` 未开自动续费也收到期提醒；`SUP-NEW-2` 重开率分母改为曾解决单数；`SUP-NEW-3` 直接解决不再代写首响时间；`OPS-6` 禁止重置 OPS 账号密码 + 重置响应 `no-store`。验证 `mvn -B clean verify` → gateway **188** + virtualpay **19** = **207 例 0 失败**。剩余 P1/P2 清单见 `../重构/缺口修复计划.md`。

> 第二十二轮补充（P1-C 缺口修复，2027-01-01 晚）：完成 8 条：`V24` 建 `kb_votes` 并给 `idempotency_keys` 加 `request_hash`；`SUP-19/AUTH-11` 知识库投票幂等（重复投票 no-op、换向按差值移动计数、指标按 `(user, article)` 去重、KB 接口强制登录用户）；`OPS-4` 幂等键绑定请求指纹（同键不同负载 409 `IDEMPOTENCY_KEY_REUSED`）；`AUTH-12` `/v1/models` fail-closed；`AUTH-8/OPS-12` 指标端点默认要求认证（`bf.gateway.actuator.public-metrics=false`，过滤器覆盖 `/actuator/`，非公开时 `/v3/api-docs/**` denyAll）；`MONEY-4` 非流式响应体读取加硬超时（超时关闭连接并释放 hold）；`MONEY-NEW-2` 过期 hold 清扫逐条独立事务 + `bf.gateway.holds.expire_failed` 失败计数；`SUP-10` 自动结案分批 LIMIT。验证 `mvn -B clean verify` → gateway **188** + virtualpay **19** = **207 例 0 失败**。剩余 P1/P2 见 `../重构/缺口修复计划.md`。

> 第二十三轮补充（P1-D 剩余 P1 缺口修复，2027-01-01 晚）：完成 24 项（9 项部分）。审计脱敏统一 `AuditJsonMasker`（写前+查询二次脱敏、深度/长度/数组截断）；幂等重放审计 `REPLAYED`；认证保留任务 `AuthRetentionJob`（设备码置 EXPIRED + 7 天清理）；调账禁自调 + 日累计上限、staff 自扩容上限；工单 assign/autoAssign/附件/助手补归属校验、`setRefundNo` CAS、重开清满意度；订阅 `selectActiveByUserId` 增周期/宽限时间条件（并拆出生命周期查询）；通道目录缓存+evict 与单次候选；统一钱包→hold 锁序；token 求和钳制与结算前回填；支付回调交易号不符落差异+关单金额校验+被拒回调可升级；`V25 job_locks` 8 个任务跨实例互斥 + 续费失败去重；未验签事件类型白名单；`bindAutoRenew` 清取消标记；`V26` 目录表 version 乐观锁（409 VERSION_CONFLICT）；计价 Redis 版本失效 + 负缓存；默认数据源 `gateway_app` + `application-prod.yml` + 生产启动自检；ops.js 调账幂等键复用。验证 `mvn -B clean verify` → gateway **188** + virtualpay **19** = **207 例 0 失败**。P1 尚余 10 项（角色分档、部分退款、模拟器失败注入、审计 before 快照、配置拆分、ops.js 拆文件、容量竞态锁、时间线分页、renew-now 幂等、拒绝记录限流）见 `../重构/缺口修复计划.md`。

> 第二十四轮补充（P1 小项完成，2027-01-01 晚）：完成剩余小项 4 条：`OPS-9` 审计 before 改为服务内捕获的真实库内快照（`AuditBeforeContext` + `AuditLogAspect`，覆盖通道/套餐/额度包/用户状态/调账前余额，均脱敏）；`SUP-5` 补齐 `claim/assign/autoAssign` 工作人员行 `FOR UPDATE` 锁与余量复核；`OPS-NEW-2` renew-now 支持 `Idempotency-Key`（`renewNowByOpsIdempotent` + 重放 `REPLAYED` 审计，测试覆盖同键重放不重复代扣）；`PAY-NEW-1` 未验签回调拒绝记录按 IP 限流（Redis 60s 窗口 120 条/分钟）。验证 `mvn -B clean verify` → gateway **188** + virtualpay **19** = **207 例 0 失败**。P1 尚余 6 项较大的（角色分档、部分退款、模拟器失败注入、配置拆分、ops.js 拆文件、时间线分页）见 `../重构/缺口修复计划.md`。

> 第二十五轮补充（缺口台账整理与文档同步，2027-01-01 晚，**仅文档、零代码改动**）：新增 **`../重构/修复总台账.md`** 作为 126 条复核缺口的唯一状态底稿——§0 一页结论（高 10/10 ✅；中 40 ✅ / 10 🟡 / 2 ⬜；低 13 ✅ / 3 🟡 / 48 ⬜；合计 63 ✅ / 13 🟡 / 50 ⬜）、§1 按域统计、§2 7 批提交时间线、§3 高危 10 条、§4 中危未完成 12 条（`AUTH-3`/`SUP-2`/`OPS-5` 角色分档、`MONEY-4` 流式续期、`MONEY-7` 权益/目录缓存、`MONEY-9` 并发用例、`PAY-11` 部分退款、`SUP-10` 尾、`OPS-6` 尾、`OPS-13` 余、`OPS-25`、`PAY-13`）、§5 中危已修 40 条、§6 低危状态（含未做 48 条 ID）、§7 126 条之外欠账（解耦收尾等）、§8 126 条全量索引；并校订：补计 `PAY-NEW-3`（outbox FAILED 无查询/重放闭环，低危未做）、剔除不成立的附注 `OPS-NEW-4`、说明 `SUP-4` 是「归属校验完整」结论而非缺口。README 顶部当前进度与测试数同步为 207 例（188 + 19）、ArchUnit 21 条。

> 第二十六轮（F 波：中危/低危尾巴 6 条 + 2 条规则，提交 `b4924cc`）：`MONEY-4` 流式长请求每 `holdTtl/3` 续期 `holds.expires_at`（只延长、限本人 HELD、失败只告警）；`MONEY-7` `EntitlementQuery.snapshot` 每请求一次权益快照（聊天准入与 `/v1/models` 共用）+ `ErrorAction` 套餐/额度包代码列表走 `MetadataCache` 并随目录写失效；`MONEY-9` 20 轮并发 sweep↔settle 边界用例；`MONEY-12` `settleWithGuard` 返回 `CHARGED/REPLAYED/LATE/FAILED`（指标 `SETTLE_LATE`/`SETTLE_FAILED`）；`PAY-15` USAGE 差异改稳定 dedupe 键 `{type}:{requestId}`；`SUP-10` `V27__ticket_close_soon_reminder.sql`（`close_reminder_at` + `TICKET_CLOSE_SOON`）结案前 24h 提醒、`CLOSED` 后 24h 内读者回复可重开（超出 409）；`AUTH-7` ArchUnit 规则「Ops*Service 的写事务方法必须带 @AuditLog」。验证 `mvn -B clean verify` → gateway **191** + virtualpay **19** = **210 例 0 失败**（ArchUnit 22 条）。口径决策记录见 `../重构/口径决策记录（助手定夺）.md`，状态以 `../重构/修复总台账.md` 为准（中 44✅/6🟡/2⬜，低 15✅/1🟡/48⬜）。

> 第二十七轮（G1/G2：`881b833`、`0096b42`）：`V28__temporary_password_state.sql`（`users.must_change_password`/`pwd_expires_at`）；OPS 重置密码必填 `reason`（审计）并签发 24h 过期的一次性 `Tmp-` 临时密码，带标记的令牌只能改密/登出/刷新/查看本人（其余 403 `PASSWORD_CHANGE_REQUIRED`）；工单时间线 `/timeline`（读者+运营）改为游标分页 `{items, nextCursor}`（默认 50、上限 200、非法游标 400），审计成功判定改 JSON `result=SUCCESS`（`SUP-27`）；`PAY-11` 部分退款：`amountFen` 可选、累计+在途校验、`PARTIAL_REFUNDED`/`REFUNDED`、额度包按累计比例回冲、订阅类订单仅全额。验证 `mvn -B clean verify` → gateway **193** + virtualpay **19** = **212 例 0 失败**。

> 第二十八轮（G3/G4/G5：`f577fbe`、`8790d75`、`1f83a3b`）：`PAY-13` 账单校验和 fail-closed 校验（`ChannelBillChecksum`）+ 模拟器失败注入（`/vp/sim/injection` 仅测试开启，`REFUND_FAILED`/`DEBIT_FAILED`）；`V29` `users.ops_scope` 四档 + `ops_approvals` 大额调账四眼复核（阈值默认 ¥50、24h 过期、禁止自批）+ AUDITOR 只读拦截器 + 各域服务作用域校验；`OPS-25` `GatewayProperties` 拆分为独立配置类、`@Value` 收口。验证 `mvn -B clean verify` → gateway **196** + virtualpay **20** = **216 例 0 失败**。

> 第二十九轮（G6 `8204e4b`，`OPS-13`）：`ops.js` 拆为 `ops-core/overview/gateway/finance/support/accounts.js` 6 个模块 + 引导脚本（`ops.html` 按序引入）；运营页新增大额调账复核、订单/退款查询与退款、请求查询、用户重置密码、套餐/额度包改价与上下架、对账运行记录；契约测试改为逐模块校验。验证 gateway **196** + virtualpay **20** = **216 例 0 失败**。中危 52/52 清零。

> 第三十轮（H1 `49d6d16`，低危 9 条）：`V30` 请求结算终态 `CLOSED_UNSETTLED`/`SETTLE_FAILED`；时间线消息表为主源 + 审计降级；钱包发放/释放归属与影响行数校验；429 `X-RateLimit-Scope` 头 + TPM 预占输出上限默认 1024；webhook 500 统一 `code` 信封；`/api/ops/outbox` 查询与 FAILED 重放。验证 gateway **199** + virtualpay **20** = **219 例 0 失败**。

> 第三十一轮（H2a `6d30d94`，工单域低危）：`V31` 通知 kind 加 `TICKET_REOPENED`、`assistant_runs` 加 `adopted_at/adopted_by`；retriage 写 `OPS_OVERRIDE` 与重开通知；`FOR UPDATE OF t` 只锁工单行；按优先级 SLA 配置；重复候选 24h/200 专查；草稿采纳归属与一次性占坑；assistant provider 启动校验与 degraded 语义；附件 UTF-8/PDF 校验与用户 24h 上传配额；KB q≤64 与已发布目录缓存；唯一键冲突 409；CSV 公式注入中和；区间上限修正；无钱包全 0 视图。验证 CI gateway **203** + virtualpay **20** = **223 例 0 失败**。

> 第三十二轮（H2b `06ee4c7`/`c21a02b`，工单域低危）：助手操作员限流 + LLM 熔断 + 短 TTL 缓存（`SupportAssistantGuard`）；附件临时文件 + 提交后原子改名 + 孤儿清理任务；KB 指标统一明细口径与 30 天时间窗；审计轨迹按 id 游标分页与 `auditTruncated`。验证 CI gateway **206** + virtualpay **20** = **226 例 0 失败**。

> 第三十三轮（H2c `11c48ec`/`c7835a1`，工单域清零）：SLA 逐条 `REQUIRES_NEW` 事务 + 告警路由（`SUP-26`）；读者专属视图 `ReaderTicketView/ReaderSummaryView`（`SUP-3`）；`V32` KB 文章乐观锁 + `ARCHIVED`（`SUP-21`）；KB 搜索 60/min 限流 + `kb_interactions` 保留清理（`SUP-20`）；读者查询/CSV/通知 300/min 限流（`SUP-31`）。验证 CI gateway **206** + virtualpay **20** = **226 例 0 失败**。

> 第三十四轮（H3 `b18c6d2`…`49c0d4e`，运营域低危 13 条 + 5 部分）：对账分页与 bizDate 边界、过滤参数白名单与 LIKE 转义、apiKey 最小长度/掩码、通道健康端点、V33 索引与总览缓存、动态迁移版本断言、运营服务级 `@PreAuthorize` + ArchUnit、reader.js 支付链接/CSV 下载加固、admin DTO 边界（OPS-NEW-3）、退款幂等归位（OPS-NEW-1）。验证 CI gateway **206** + virtualpay **20** = **226 例 0 失败**（ArchUnit 24 条）。

> 第三十五轮（I 波（一）admin 查询依赖收敛，提交 `331da38`）：核对确认 `admin` 不直接依赖 `query` 包，运营查询的跨域读依赖集中在 admin 自有读模型 `OpsQueryMapper`（直读 6 域 9 表）。本轮删除 `OpsQueryMapper(.java/.xml)` 与 `AdminUserRow`/`AdminRequestRow`/`KindCountRow`，admin mapper 只剩自有表 `ops_approvals`；新增只读端口 `OpsUserQuery`（auth，users 分页/计数，LIKE 转义留在 auth）、`OpsSubscriptionQuery`（billing，活跃订阅数）、`OpsRequestQuery`（gateway，请求分页/计数）、`OpsReconQuery`（reconciliation，未闭环差异计数/最老时间），并扩展 `ConsumptionQuery.platformConsumption`、`WalletEvidenceQuery.snapshots(Collection)`、`OutboxOpsPort.countByStatus`，支付总额走 `PaymentOpsQueryService.grossPaidFen/refundedFen`；各域 mapper/XML 收回对应 SQL（users/subscriptions/payment_orders/refund_orders/ledger/wallets/chat_requests/reconciliation_items/outbox_events）；`OpsQueryService` 变为纯视图组合，`/api/ops/users` 返回 `UserAdminView` 记录（JSON 字段不变）；新增单测 `AdminMapperBoundaryTest`（`mapper/admin/*.xml` 表白名单仅 `ops_approvals`，防止跨域读模型回潮）。本地：clean test-compile + 56 例纯单测/ArchUnit(24 条) 全绿，spotless/spotbugs 通过；CI `mvn clean verify` → gateway **209** + virtualpay **20** = **229 例 0 失败**（run `53315973244`）。

> 第三十六轮（I 波（二）～（六）解耦收尾，`9669984`、`051c7ed`、`a93715b`、`24a662f`、`bc805b6`）：I2 清掉 admin 剩余 3 处外域 model 依赖（`OpsReconQuery` 增 run/item 视图记录并承接列表/查询、`OutboundOpsQuery`、`WalletAdjustmentPort`）+ ArchUnit `adminNeverDependsOnForeignDomainModels`；I3 `query` 读模型端口化（`LedgerEntryQuery`/`ReaderUsageQuery`/`NotificationInbox`/`PricingMultiplierQuery`，删除 `ReaderStatsMapper` 与 `Usage*Row`，聚合 SQL 迁入 `ChatRequestMapper.xml`）+ ArchUnit `queryReadModelUsesPortsInsteadOfForeignMappersOrRows`；I4 `billing⇄payment` 端口化（`PaymentGateway`/`PaymentOrderPort`/`PaymentFulfillmentPort`/`BillingCatalogQuery`/`CreditGrantPort`/`SubscriptionFulfillmentPort`/`WalletRefundPort`）+ ArchUnit 两条反向依赖规则；I5 大类拆分（`ChatOrchestrator` 拆 `StreamMonitor`/`ChatRequestParser`/`ChatUsageResolver`/`ChatSseSupport`，`SupportTicketService` 拆 `SupportTicketViewAssembler`，`reader.js` 拆 `reader-core/wallet/usage/support.js` + 引导，`reader.html` 与契约测试同步）；I6 `config` 装配类迁至 `bootstrap`、`JobLock` 迁至 `common.lock`，启用 ArchUnit `topLevelPackagesAreFreeOfCycles`（29 条规则）。CI `mvn clean verify` → gateway **214** + virtualpay **20** = **234 例 0 失败**（run `53330725987`）。
