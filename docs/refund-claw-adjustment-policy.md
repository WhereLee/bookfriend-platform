# 历史退款 claw 偏差调账策略与运维手册

> 对应 `docs/java-line-closure-plan.md` 第 3.2 节；第 3 项交付。迁移：`V30__refund_claw_adjustments.sql`。

## 1. 差异口径

与每日对账 `refundClawConsistency`、`scripts/audit-legacy-refund-claw.sql` 完全一致：

- `actual_clawed = wlt_credit_lots.refunded_credits`
- `expected_clawed = CEIL(pay_payments.refunded_cents * ord_order_items.token_amount * ord_orders.quantity / ord_orders.amount_cents)`
  （取该订单最早一笔 SUCCEEDED 支付；`amount_cents > 0`）
- `diff = actual_clawed - expected_clawed`

`diff > 0` 为**多回收**（用户被多扣了 credits，应退回）；`diff < 0` 为**少回收**（用户多留了 credits，需人工追偿）。

## 2. 调账规则（默认策略，需财务/产品确认后固化）

| 场景 | 处理 | 资金/账本动作 |
|---|---|---|
| 多回收 `diff > 0` | 自动回补 `OVER_CLAW_CREDIT_BACK` | 写 `wlt_claw_adjustments`（APPLIED），调用 `WalletService.creditBackOverClaw`：`wlt_accounts.available_credits += diff`、`wlt_credit_lots.refunded_credits -= diff`，写 token 账本平衡分录（D `PLATFORM_ISSUANCE` / C `USER_CREDIT`） |
| 少回收 `diff < 0` | 只登记 `UNDER_CLAW_MANUAL`（PENDING_MANUAL） | **不自动扣用户现有余额**；输出人工追偿/后续退款抵扣清单，由运营/财务线下处理 |
| 无差异 | 不进入差异清单 | 无 |

设计理由：

- 多回收是平台多拿了用户 credits，自动回补风险低且可对账；
- 少回收若自动扣减用户余额，可能把用户余额扣成负数或引发客诉，且涉及追偿政策；因此只出清单，不自动执行；
- 每条调整保留 `before_snapshot`/`after_snapshot`、`reason`、`ledger_key`、`batch_key`、审计 `REFUND_CLAW_ADJUST`。

## 3. 批次与幂等

- `batch_key` 必填（≤128 字符），`uk_wlt_claw_adjustments_batch_order (batch_key, order_id)` 唯一；
- 同一 batchKey 重放：
  - 相同订单集合 → 幂等返回已有结果（`idempotent=true`，不重复回补）；
  - 不同订单集合 → 409 `BatchConflictException`；
- 同一订单已有 `PENDING_MANUAL` 时，新批次不会重复登记；
- 并发同一 batchKey：先锁 `ord_orders` 行，再写 claim/回补；后到者看到无差异或唯一键冲突后按幂等处理，只回补一次；
- `ledger_key = clawadjust:<batchKey>:<orderId>` 保证 token 账本分录唯一。

## 4. Admin API（需 ADMIN）

- `GET /api/admin/refund-claw/differences`：差异导出（含 summary）；
- `POST /api/admin/refund-claw/adjustments/dry-run`：`{"batchKey":"...","orderIds":[1,2]}`；`orderIds` 省略表示全部差异；不写库；
- `POST /api/admin/refund-claw/adjustments`：同请求体，执行 dry-run 同一计划；返回 applied/skipped/idempotent/items；
- `GET /api/admin/refund-claw/adjustments?batchKey=...`：查看批次记录。

推荐流程：先 `differences` 导出 → `dry-run` → 备份 → `apply` → 再 `differences`/对账确认。生产当前 drift=0，无需调账。

## 5. 指标与对账

- Gauge：`refund_claw_drift_orders`、`refund_claw_drift_credits`、`refund_claw_over_claw_orders`、`refund_claw_under_claw_orders`（差异查询/应用/每日 02:15 刷新）；
- Counter：`refund_claw_adjustments_total{kind,result}`、`refund_claw_adjusted_credits_total{kind}`；
- 每日 `ReconService` 的 `refundClawConsistency` 继续作为最终权威校验；调账后差异应归零（少收缩减为 0；人工清单未处理前仍会继续显示）。
- 审计：`common_audit.action='REFUND_CLAW_ADJUST'`；测试 `RefundClawAdjustmentIT` 覆盖超收/欠收/幂等/并发/账本平衡/审计。

## 6. 边界

- 不自动执行少回收扣款；不代财务做追偿决策；不处理跨订单/多支付单的复杂历史拆分（差异查询沿用对账口径，按订单+最早成功支付）；
- 当前生产 drift=0；上线后先验证 `differences` 为空，再观察每日对账与 gauge。
