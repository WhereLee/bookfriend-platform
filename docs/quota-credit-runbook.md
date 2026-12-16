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
