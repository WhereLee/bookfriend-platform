# 额度/授信/未结清（Unbilled）运维手册

> 对应 `docs/java-line-closure-plan.md` 第 2 项，是 `docs/java-line-solo-plan.md` 的 Bus 1 交付。覆盖 V29 迁移、full-freeze、postpaid 授信上限、unbilled 自动收取/显式还款/人工核销、退款守卫与指标告警。

## 1. 默认策略（可通过环境变量调整）

| 配置 | 默认 | 说明 |
|---|---|---|
| `bookfriend.quota.allow-partial-freeze` / `BOOKFRIEND_QUOTA_ALLOW_PARTIAL_FREEZE` | `false` | 关闭时预留必须全额冻结，余额不足返回 402 `INSUFFICIENT_CREDITS`；`true` 仅保留旧版 `min(估算, 可用)` 兼容行为 |
| `bookfriend.quota.postpaid-default-limit-credits` / `BOOKFRIEND_QUOTA_POSTPAID_DEFAULT_LIMIT_CREDITS` | `0` | 未显式设置授信的用户默认上限；0 表示不允许 postpaid 透支 |
| `bookfriend.quota.credit-limit-max` / `BOOKFRIEND_QUOTA_CREDIT_LIMIT_MAX` | `1000000000` | 管理员可设置的单用户授信上限 |
| `bookfriend.quota.unbilled-metrics-ms` | `60000` | `quota_unbilled_*` gauge 刷新周期 |

授信检查口径：`当前未结清 unbilled + 本次 POSTPAID actual > 授信上限` 即拒绝（即使钱包有可用 credits，postpaid 仍需显式授信）。被拒时返回 409 `CREDIT_LIMIT_EXCEEDED`，不写入 usage/不产生应收；重试在管理员调高上限后可成功。

## 2. 迁移 V29

`foundation-app-core/src/main/resources/db/migration/V29__quota_credit_and_unbilled_closure.sql`：

- `qt_reservations` / `qt_usages` 增加 `written_off_credits`（默认 0）与 `(user_id, unbilled_credits)` 索引；
- 新表 `qta_credit_limits(user_id PK, credit_limit_credits, updated_at, updated_by)`；
- 新表 `wlt_unbilled_adjustments(id, batch_key UNIQUE, user_id, amount_credits, reason, operator_id, detail_json, created_at)`。

只追加，不修改历史迁移；部署顺序按 `scripts/preflight-migration.sh` → `scripts/backup.sh` → 镜像发布 → 健康检查 → 只读核对。回滚需使用部署前备份与旧镜像（V29 新增列/表对旧代码向后兼容，但回滚数据库需按备份恢复流程）。

**记账口径**：`qt_usages`（以及对应 `qt_reservations`）三列满足 `actual_credits + unbilled_credits + written_off_credits = 定价金额`。

- 还款/自动收取：`unbilled → actual`（用户真实扣款）；
- 人工核销：`unbilled → written_off`（平台免除应收，不动钱包）；
- 对账新增 `unbilledWriteOffConsistency`：`SUM(qt_usages.written_off_credits) = SUM(wlt_unbilled_adjustments.amount_credits)`；`usageDetailConsistency` 同时校验 reservation/usage 的 `written_off_credits` 一致；`usagePriceConsistency` 计入 `written_off_credits`。

## 3. 资金流与触发点

1. **发额度后**：`FulfillmentService` 在 `wallet.issueOrderCredits` 成功后调用 `collectUnbilledBestEffort`，用新到账 credits 按 FIFO 尽量抵扣旧 unbilled；不足时部分抵扣，剩余继续挂账，不阻塞履约。
2. **预留前**：`QuotaService.reserve` 要求全部结清未结清项；不足则 409 `STATE_CONFLICT`（detail 含未结清与可用金额），不创建预留。
3. **显式还款**：`POST /api/quota/unbilled/repay`（经网关为 `/commerce/quota/unbilled/repay`）结清当前全部未结清项；可用余额不足时 409 并返回未结清/可用金额；无欠款时幂等返回 `collectedCredits=0`；并发/重试只扣一次。
4. **人工核销**：管理员按批次号写 off；`batch_key` 唯一且幂等，重复同一请求返回 `created=false`，同 key 改金额/用户/原因返回 409；批次内逐项记录到 `detail_json`，同时写审计 `UNBILLED_ADJUSTMENT` 与指标。
5. **退款守卫**：`RefundService` 在原有未决/未上报预留检查之后，新增 `hasOutstandingUnbilled` 检查；任一未结清都拒绝退款并返回欠款金额。用户还清（自动抵扣、显式还款或管理核销）后才可退款。

锁序：`order → payment → wallet account → qt rows`（退款、履约）；`wallet account → qt rows`（预留、收取、还款、核销）。所有改动先锁钱包账户（核销也通过账户锁串行化同一用户的额度变更），再按 id 顺序锁 `qt_reservations` / postpaid `qt_usages`，避免与退款/履约形成反向锁序。

## 4. 接口

用户（JWT USER；经 gateway 前缀 `/commerce`）：

- `GET /api/quota/unbilled`：当前用户未结清明细、授信上限与默认上限；
- `POST /api/quota/unbilled/repay`：结清全部未结清项，返回 `collectedCredits`、`availableCredits`、最新 `unbilled`。

管理员（JWT ADMIN；经 gateway 前缀 `/commerce`）：

- `GET /api/admin/quota/unbilled?limit=50`：未结清用户总览（用户数、总金额、最早账龄、每用户未结清/已核销/授信）；
- `GET /api/admin/quota/unbilled/{userId}`：单个用户未结清明细；
- `POST /api/admin/quota/unbilled/adjustments`：`{batchKey, userId, amountCredits?, reason}`；`amountCredits` 省略表示核销全部未结清；
- `GET /api/admin/quota/credit-limits?limit=100`、`GET /api/admin/quota/credit-limits/{userId}`、`PUT /api/admin/quota/credit-limits/{userId}`：body `{creditLimitCredits, reason?}`。

错误码：`CREDIT_LIMIT_EXCEEDED`（409）、未结清冲突 `STATE_CONFLICT`（409，detail 含金额）、参数校验 `VALIDATION_FAILED`（422）、非管理员 403。

## 5. 指标与告警

指标（`commerce-core`）：

- `quota_unbilled_total`（counter，usage 记入 unbilled 时累加）
- `quota_unbilled_collected_total`（counter，自动/显式收取成功累加）
- `quota_unbilled_repaid_total`（counter，显式还款成功累加）
- `quota_unbilled_written_off_total`（counter，人工核销累加）
- `quota_unbilled_adjustments_total`（counter，核销批次数）
- `quota_unbilled_users`（gauge，当前有未结清的用户数）
- `quota_unbilled_oldest_age`（gauge，最早未结清项账龄秒数）
- `quota_unbilled_outstanding_credits`（gauge，当前未结清总额）
- `quota_credit_limit_rejected_total`（counter，授信拒绝次数）
- `quota_credit_limit_set_total`（counter，授信变更次数）

告警（`monitoring/alerts.yml`）：`QuotaUnbilledGrowing`（已有）、`QuotaUnbilledAged`（最早未结清 > 24h 持续 10m）、`QuotaCreditLimitRejected`（10m 内出现拒绝）。

## 6. 测试与验收

- 单测：`foundation-quota`、`foundation-payment`、`foundation-app-core` 单测（本地 `mvn -B -ntp -pl foundation-app-core -am test`）；
- 集成测试（CI Testcontainers）：
  - `QuotaCreditFlowIT`：full-freeze、授信默认 0/管理员调额/超限拒绝、unbilled 阻塞退款、核销幂等与 409、自动抵扣、显式还款并发与不足拒绝、reservation/usage 镜像核销、对账与指标、权限；
  - `QuotaPartialFreezeIT`：旧 `allow-partial-freeze=true` 兼容；
  - `P0HardeningFlowIT`、`RefundPricingFlowIT` 等回归（full-freeze 后预留余额语义）。
- 告警：`promtool test rules monitoring/alerts.test.yml`；
- 生产核对：`qta_credit_limits`/`wlt_unbilled_adjustments`/新列存在；检查 `quota_unbilled_*` 指标、`recon` 报告 `unbilledWriteOffConsistency`；恢复演练/部署记录见 `.team/item2-deploy-record.md`（部署后填写）。

## 7. 已知边界

- 授信上限/白名单是业务政策：代码默认 0 并允许管理员显式设置；不自动给用户提额。
- 核销只做“平台免除应收”的记账与审计，不处理退款/追偿；调账政策（多收/少收）在后续 claw 治理项里单独定义。
- 未结清账龄/额度告警依赖 Prometheus/Alertmanager；外部通知接收端配置见 `docs/observability-runbook.md`（第 6 项交付）。
- 网关层不做额度逻辑；前端需在充值/下单/退款失败提示中展示 409 detail（含未结清金额）；接口字段为增量向后兼容。

## 8. 跨服务续期与零用量收口（第 4 项，V31）

对应 `docs/java-line-closure-plan.md` 第 4 节、跨仓库契约 `.team/item4-contract.md`。Python 侧在 turn 生命周期调用内部接口；Java 侧只负责接口、状态机、幂等、来源与对账。

### 8.1 迁移 V31

`foundation-app-core/src/main/resources/db/migration/V31__usage_attribution.sql`：

- `qt_usages` 追加可空 `source VARCHAR(16)`、`source_request_id VARCHAR(128)` 与索引 `(source, source_request_id)`；
- 只追加，不改 V1–V30；旧调用不传来源字段时落库 `source='UNKNOWN'`、`source_request_id=NULL`；V31 之前的历史行保持 NULL；
- 回滚对旧代码向后兼容（旧代码不读写这两列），数据库回滚仍走部署前备份。

### 8.2 内部接口（HMAC，`/internal/quota/reservations/**`）

- `POST /internal/quota/reservations/{no}/renew`（已有，本次补契约 IT）：仅 `RESERVED` 可续期；终态（`SETTLED`/`RELEASED`/`EXPIRED`）、达到 `max-lease-minutes`、达到 `max-renewals` 返回 409 `STATE_CONFLICT`；不存在返回 404；成功返回 `{reservation_no, status:"RESERVED", expires_at}`，指标 `quota_lease_renewed_total`。对“已过 `expires_at` 但尚未被过期任务标记”的 RESERVED 仍允许续期（防止宽限期内误过期，`P0HardeningFlowIT` 覆盖）。
- `POST /internal/quota/reservations/{no}/finalize-unused`（新增）：
  - 请求 `{source, source_request_id, reason?}`。`source`（`PYTHON|ADMIN|SYSTEM`，大小写规范化后大写落库）与 `source_request_id`（1..128，trim 后）**必填**，`reason` 可空且 ≤256；缺失/非法/超长返回 422 `VALIDATION_FAILED`。
  - 状态机：
    - `RESERVED` → 标记 `RELEASED`（写 `settled_at`）、释放冻结（钱包流水 `release:<no>`）、补零用量 usage（`outcome=CANCELLED`，所有 token/调用计数=0，`actual_credits=0`，`unbilled_credits=0`，`written_off_credits=0`），响应 `status=RELEASED`、`idempotent=false`、`charged=false`；同时累加 `quota_released_total`。
    - `EXPIRED`/`RELEASED` 且无 usage → 保持原终态，只补零用量 usage；不重复释放、不再动钱包。
    - 已存在零用量 `CANCELLED` usage（含正常 `/usages` 以 `CANCELLED` 全 0 结算后预留已是 `SETTLED`）→ 200 幂等返回 `idempotent=true`，`status` 为当前预留状态；不写 usage/账本/审计、不重复累加指标。
    - 已存在非零或非 `CANCELLED` usage（含正常 `SUCCESS` 结算，哪怕 token 全 0）→ 409 `STATE_CONFLICT`；`SETTLED` 但无 usage（数据不一致）→ 409。
    - 不存在 → 404；无/坏 HMAC → 401（过滤器在控制器前拒绝）。
  - usage 复用 `usage:<reservationNo>` 幂等键；写入时复制预留的定价快照（`pricing_rule_id` 与四个单价），保证对账 `reservationUsagePricingConsistency`、`usagePriceConsistency` 通过；零用量 usage 的 `request_hash` 由“CANCELLED+全 0+预留 job_type”生成，后续非零/异 outcome 的 `/usages` 重放会 409，不会二次计费。
  - 并发：锁序 `wallet account → qt_reservations FOR UPDATE → qt_usages FOR SHARE`，同用户重复/并发收口串行化；并发两次调用仅一次 `idempotent=false`，另一次 `idempotent=true`。
  - 退款守卫：收口后该用户 `hasOpenReservations=false`（RELEASED/EXPIRED 已有 usage 即放行）；真实退款流程见 `RefundChannelFlowIT.refundGuardReleasesAfterFinalizeUnusedZeroUsage`。
  - 审计：`common_audit` 写 `action=QUOTA_ZERO_USAGE_FINALIZED`、`actor_type=规范化 source`、`target_type=user`、`target_id=user_id`，`detail_json` 含 `reservationNo/status/outcome/actualCredits/unbilledCredits/source/sourceRequestId/reason`（不写密钥/令牌）；幂等重放不重复写审计。
  - 指标：`quota_zero_usage_finalized_total`（仅真实新建零用量 usage 时 +1）、`quota_released_total`（仅 RESERVED 收口释放冻结时 +1）；既有 `quota_expired_total`/`quota_lease_renewed_total`/`bookfriend_quota_unreported_expired` 保留。
- `POST /internal/quota/usages`（扩展）：新增可选 `source`、`source_request_id`。缺省（JSON 缺失或 null）落库 `UNKNOWN`/NULL；显式传入时同规则校验（非法/空串/超长 422）；`source` 不参与幂等 fingerprint，重放以首次落库的来源为准。

### 8.3 对账与告警

- 零用量收口后：`usageDetailConsistency`（usage 与 reservation 的 actual/unbilled/written_off 镜像）、`usagePriceConsistency`、`reservationUsagePricingConsistency`、`duplicateReservationUsage`、`expiredUnreportedReservations`、`settledReservationUsage` 均应通过；`InternalContractIT` 逐项断言。
- 告警保留 `QuotaExpiredUnreported`（`bookfriend_quota_unreported_expired > 0`），用于发现“过期/释放后 10 分钟仍无 usage”的预留；零用量收口会补齐 usage 从而消除该告警，不通过关闭告警规避问题。
- Python 未部署或未启用时，Java 行为与现有 `/release` + 迟到 usage 完全兼容。

### 8.4 测试与验收

- 单测（本地）：`mvn -B -ntp -pl foundation-quota -am test`、`mvn -B -ntp -pl foundation-app-core -am test`；含 `UsageAttributionTest`。
- 集成测试（CI Testcontainers）：`InternalContractIT` 新增 renew 成功/终态/上限/404、finalize-unused 三态、幂等重放、正常结算冲突、非法 422、HMAC 401、来源落库、守卫、对账、并发用例；`RefundChannelFlowIT` 新增真实退款守卫放行用例。
- 生产启用：先应用 V31（备份 + preflight + deploy）；Python 侧配置 `BOOKFRIEND_QUOTA_ENABLED`、`BOOKFRIEND_CORE_BASE_URL`、`BOOKFRIEND_INTERNAL_AUTH_SECRET` 后按契约调用；核对 `quota_zero_usage_finalized_total`、`quota_lease_renewed_total`、`bookfriend_quota_unreported_expired=0`、`qt_usages.source/source_request_id` 与 recon 报告。
- 回滚：旧镜像不读写新列；如需回滚数据库按部署前备份恢复。V31 可重复应用前先确认 `flyway_schema_history` 版本 31 状态。
