-- 恢复演练放大数据（仅在隔离恢复库执行；不触碰生产）。
-- 占位符 {{ORDERS}} / {{AUDIT_ROWS}} / {{PREFIX}} 由 scripts/amplify-drill.sh 替换。
-- 目标：增加 orders/payments/pay-ledger/audit 行数，同时保持 ReconService 23 项对账检查全部通过：
--   每个合成订单：1 条 ord_order_items + 1 条 SUCCEEDED pay_payments + 1 条 PAYMENT wlt_pay_txns
--   + PAY_CLEARING(D)/SALES_PAYABLE(C) 两条 wlt_pay_entries；不产生 credit lot / token 流水。
-- 合成支付不写 channel_payment_no / external_txn_id，且 created_at 早于 V27 迁移时间：
--   mockpay 通道对账会将其归为 legacyPaymentsIgnored（informational，不导致 MISMATCH）；
--   金额/SHA/账本/订单支付一致性仍由 23 项 SQL 检查与通道对账共同校验。
-- 模板值取自恢复库中最新订单/明细（不存在时用安全默认值），保持审计/视图可读。

SET SESSION cte_max_recursion_depth = 1000000;
SET @orders := {{ORDERS}};
SET @audit_rows := {{AUDIT_ROWS}};
SET @ts := NOW(3) - INTERVAL 180 DAY;
SET @audit_ts := NOW(3) - INTERVAL 10 DAY;

SET @base_order := (SELECT COALESCE(MAX(id), 0) FROM ord_orders);
SET @base_item := (SELECT COALESCE(MAX(id), 0) FROM ord_order_items);
SET @base_payment := (SELECT COALESCE(MAX(id), 0) FROM pay_payments);
SET @base_txn := (SELECT COALESCE(MAX(id), 0) FROM wlt_pay_txns);
SET @base_audit := (SELECT COALESCE(MAX(id), 0) FROM common_audit);

SET @tpl_user := COALESCE(
  (SELECT user_id FROM ord_orders ORDER BY id DESC LIMIT 1),
  (SELECT id FROM acct_users ORDER BY id LIMIT 1),
  1);
SET @tpl_product := COALESCE(
  (SELECT product_id FROM ord_orders ORDER BY id DESC LIMIT 1),
  (SELECT id FROM cat_products ORDER BY id LIMIT 1),
  1);
SET @tpl_snapshot := COALESCE(
  (SELECT product_snapshot_json FROM ord_orders ORDER BY id DESC LIMIT 1),
  '{"sku":"AMP-DRILL","name":"amplified drill product","kind":"TOKEN_PACK","tokenAmount":100,"priceCents":100}');
SET @tpl_sku := COALESCE((SELECT sku FROM ord_order_items ORDER BY id DESC LIMIT 1), 'AMP-DRILL');
SET @tpl_name := COALESCE((SELECT name FROM ord_order_items ORDER BY id DESC LIMIT 1), 'amplified drill product');
SET @tpl_tokens := COALESCE((SELECT NULLIF(token_amount, 0) FROM ord_order_items ORDER BY id DESC LIMIT 1), 100);
SET @tpl_unit := COALESCE((SELECT NULLIF(unit_price_cents, 0) FROM ord_order_items ORDER BY id DESC LIMIT 1), 100);
SET @tpl_qty := 1;
SET @tpl_amount := @tpl_unit * @tpl_qty;

DROP TEMPORARY TABLE IF EXISTS amp_seq;
CREATE TEMPORARY TABLE amp_seq (n INT NOT NULL PRIMARY KEY);
INSERT INTO amp_seq (n)
WITH RECURSIVE seq(n) AS (
  SELECT 1
  UNION ALL
  SELECT n + 1 FROM seq WHERE n < @orders
)
SELECT n FROM seq;

DROP TEMPORARY TABLE IF EXISTS amp_audit_seq;
CREATE TEMPORARY TABLE amp_audit_seq (n INT NOT NULL PRIMARY KEY);
INSERT INTO amp_audit_seq (n)
WITH RECURSIVE seq(n) AS (
  SELECT 1
  UNION ALL
  SELECT n + 1 FROM seq WHERE n < @audit_rows
)
SELECT n FROM seq;

INSERT INTO ord_orders
  (id, order_no, user_id, product_id, product_snapshot_json, quantity, amount_cents,
   status, idempotency_key, request_hash, paid_at, fulfilled_at, closed_at, refunded_at,
   version, expires_at, created_at, updated_at)
SELECT @base_order + n,
       CONCAT('{{PREFIX}}-ORD-', LPAD(n, 8, '0')),
       @tpl_user, @tpl_product, @tpl_snapshot, @tpl_qty, @tpl_amount,
       'FULFILLED', CONCAT('{{PREFIX}}-order-', n), NULL,
       @ts, @ts, NULL, NULL, 0, NULL, @ts, @ts
FROM amp_seq;

INSERT INTO ord_order_items
  (id, order_id, product_id, sku, name, token_amount, quantity, unit_price_cents)
SELECT @base_item + n, @base_order + n, @tpl_product, @tpl_sku, @tpl_name,
       @tpl_tokens, @tpl_qty, @tpl_unit
FROM amp_seq;

INSERT INTO pay_payments
  (id, payment_no, order_id, user_id, amount_cents, refunded_cents, channel, status,
   external_txn_id, channel_payment_no, channel_pay_url, channel_expire_at, channel_status,
   last_channel_sync_at, idempotency_key, request_hash, succeeded_at, failed_reason,
   version, created_at, updated_at)
SELECT @base_payment + n,
       CONCAT('{{PREFIX}}-PAY-', LPAD(n, 8, '0')),
       @base_order + n, @tpl_user, @tpl_amount, 0, 'MOCK', 'SUCCEEDED',
       NULL, NULL, NULL, NULL, NULL,
       NULL, CONCAT('{{PREFIX}}-payment-', n), NULL, @ts, NULL,
       0, @ts, @ts
FROM amp_seq;

INSERT INTO wlt_pay_txns
  (id, txn_no, type, ref_type, ref_id, user_id, idempotency_key, status, created_at)
SELECT @base_txn + n,
       CONCAT('{{PREFIX}}-PTX-', LPAD(n, 8, '0')),
       'PAYMENT', 'order', @base_order + n, @tpl_user,
       CONCAT('{{PREFIX}}-payment-', n), 'POSTED', @ts
FROM amp_seq;

INSERT INTO wlt_pay_entries (txn_id, account_code, direction, amount_cents)
SELECT @base_txn + n, 'PAY_CLEARING', 'D', @tpl_amount FROM amp_seq;

INSERT INTO wlt_pay_entries (txn_id, account_code, direction, amount_cents)
SELECT @base_txn + n, 'SALES_PAYABLE', 'C', @tpl_amount FROM amp_seq;

INSERT INTO common_audit
  (id, actor_type, actor_id, action, target_type, target_id, request_id, detail_json, created_at)
SELECT @base_audit + n,
       'SYSTEM', 0, 'AMP_DRILL', 'amplify', n,
       CONCAT('{{PREFIX}}-audit-', n), CONCAT('{"amplify":', n, '}'), @audit_ts
FROM amp_audit_seq;

SELECT CONCAT('amplified_orders=', @orders,
              ' amplified_audit_rows=', @audit_rows,
              ' tpl_user=', @tpl_user,
              ' tpl_product=', @tpl_product,
              ' amount_cents=', @tpl_amount) AS amplify_summary;
