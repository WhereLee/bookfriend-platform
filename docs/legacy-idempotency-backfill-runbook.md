# 历史幂等 request_hash 回填与截止策略手册

> 对应 `docs/java-line-closure-plan.md` 第 3.1 节；第 3 项交付。代码：`foundation-app-core/.../idempotency/`；迁移无新增（仅更新已有 `request_hash`）。

## 1. 背景

历史 `request_hash=NULL` 记录目前仍依赖 `bookfriend.idempotency.legacy-null-grace-until`（默认 `2027-01-15T00:00:00`）兼容；超过截止后，旧 NULL key 的幂等重放会返回 409。目标是在截止前把**可确定性推导**的记录回填，无法推导的进入人工清单，并让剩余数量可见。

## 2. 审计（只读）

```bash
mysql -N -B foundation < scripts/audit-legacy-idempotency.sql
```

输出：各表 NULL 数量；orders/payments/refunds/reservations/usages 逐行分类（`DETERMINISTIC_*` / `AMBIGUOUS`）；postpaid usage `user_id IS NULL` 人工映射模板。

分类口径：

- **order 可推导**：`ord_order_items` 恰 1 行，且
  - 有 `fs_allocations` → 秒杀单：`hash("order", productId, quantity, amount_cents, expires_at)`；
  - 无秒杀分配且 `expires_at IS NULL` → 普通单：`hash("order", productId, quantity, null, null)`；
  - 其他（无 item/多 item/有 expires_at 无秒杀分配）→ AMBIGUOUS；
  - 实际回填由 Java 使用同一个 `RequestFingerprint` 计算，不依赖 SQL 重写 SHA。
- **refund 可推导**：`late-refund:<paymentNo>` → `hash("late-refund", paymentNo, amount_cents)`；其余 → `hash("refund", orderId, amount_cents, reason)`；
- **payment / reservation / usage**：存储字段不足以还原原始请求（`pay` vs `createIntent` tag、估算参数/provider/model、usage 输入等）→ **不猜测，输出 AMBIGUOUS 人工清单**。

## 3. 生产当前盘点（只读快照 2026-12-17 01:05 CST）

- NULL 记录：orders=8、payments=6、refunds=1、reservations=0、usages=0；
- 可确定性回填：8 个订单（7 普通 + 1 个秒杀 order5）+ 1 个 late-refund；
- AMBIGUOUS：6 笔 payment（`pay` 与 `createIntent` 无法从存储字段判定）；
- 预计回填后 `legacy_null_hash_remaining=6`（全部为 payments），截止 `2027-01-15T00:00:00`；
- 这 6 笔均为历史已支付/已关闭记录，旧 key 重放概率低；截止后若客户端仍用旧 key 重放会收到 409，需换新 key；在截止前如需处理，可按人工清单确认端点后手工回填。

## 4. 回填命令（生产镜像内运行，默认 dry-run）

```bash
cd /root/workspace/bookfriend-platform
# 1) 先做一次新鲜备份（runner 会校验 SHA256SUMS + created_at 时效）
bash scripts/backup.sh
# 2) dry-run（只读，生成计划；不会写库）
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps run --rm --no-deps \
  commerce-core --spring.profiles.active=backfill --spring.main.web-application-type=none \
  --mode=dry-run --report=/tmp/legacy-backfill-dry.tsv
# 3) apply：必须显式确认刚完成的备份目录（默认 24h 内；--max-backup-age-minutes 可调）
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps run --rm --no-deps \
  commerce-core --spring.profiles.active=backfill --spring.main.web-application-type=none \
  --mode=apply --confirm-backup=/var/backups/bookfriend/<stamp> \
  --report=/tmp/legacy-backfill-apply.tsv
```

说明：

- runner 使用 `--mode=apply --confirm-backup=<dir>` 强制校验：目录存在、`foundation.sql.gz`、`SHA256SUMS` 校验通过、`metadata.txt created_at` 在时效内；
- 每条更新为幂等 SQL：`UPDATE <table> SET request_hash=? WHERE id=? AND request_hash IS NULL`，重复运行 `updated=0`；
- 每条成功更新写 `common_audit`（`LEGACY_IDEMPOTENCY_BACKFILL`）；dry-run 不写库；
- 回填后 runner 会刷新 `legacy_null_hash_remaining` 并打印各表剩余；
- 如需回滚：回填前备份可恢复；`request_hash` 回填本身只影响幂等重放校验，不涉及资金/额度；恢复备份前先评估窗口内新增数据（见第 7 项 quiesce 说明）。

## 5. 截止与监控

- 配置：`bookfriend.idempotency.legacy-null-grace-until`（env `BOOKFRIEND_LEGACY_HASH_GRACE_UNTIL`，默认 `2027-01-15T00:00:00`）；
- 启动日志：`legacy_null_hash_remaining total=... orders=... payments=... refunds=... reservations=... usages=... cutoff=...`；
- 指标：`legacy_null_hash_remaining{resource=orders|payments|refunds|reservations|usages|total}`、`legacy_null_hash_cutoff_epoch_seconds`、`legacy_null_hash_cutoff_configured`；
- 截止后行为：orders/payments/refunds/reservations/usages 的旧 NULL key 重放均返回 409/冲突（`LegacyIdempotencyCutoffIT` 覆盖订单、支付、预约、退款）；不得无限期延长截止时间；
- 监控刷新：启动后 `ApplicationReadyEvent` + 每 5 分钟（`monitor-interval-ms`，默认 300000）。

## 6. postpaid usage `user_id=NULL` 治理

- 审计脚本输出 `NEEDS_MANUAL_MAPPING` 清单（`reservation_no LIKE 'postpaid:%'` 且 `user_id IS NULL`）；
- 人工从 `postpaid:<job>`、会话归属、审计/日志反查用户，填写 `UPDATE qt_usages SET user_id=<mapped_user_id> WHERE id=<usage_id> AND user_id IS NULL`；
- 生产当前为 0；`usageUserScoped` 对账继续兜底。

## 7. 边界

- 不猜测 payment 的 `pay` vs `intent` tag；不自动处理 reservation/usage 不可推导记录；
- 回填只更新 `request_hash`，不改资金/额度/订单状态；6 笔 payment 留待截止策略或人工确认；
- 截止后旧 key 409 属预期行为，需客户端换新 Idempotency-Key。
