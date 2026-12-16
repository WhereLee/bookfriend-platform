# MySQL 大表 DDL 风险评估（第 8 项）

> 目标：在 4C8G/40G 单机、单人维护的约束下，判断当前 V21–V29 迁移是否安全、哪些 DDL 会触发表重建/锁表，以及未来数据量增长后的在线变更策略。本文为审计与边界说明，不在本机/生产执行大表 DDL 试验。

## 1. 生产只读快照（2026-12-17 00:15 CST，V29 已应用）

- MySQL 8.4.13（`mysql:8.4.13`），InnoDB，库 `foundation`。
- 全部 41 张表总数据量 < 1MB；最大表：
  - `pay_payments`：8 行，data 0.02MB / index 0.11MB；
  - `ord_orders`：10 行，0.02MB / 0.11MB；
  - `qt_reservations`：0 行，0.02MB / 0.09MB；`qt_usages`：0 行；
  - `wlt_unbilled_adjustments`：0 行；`qta_credit_limits`：1 行；`fs_activities`：3 行；
  - `pay_callbacks`：3 行；`pay_refunds`：2 行；`wlt_pay_entries`：18 行。
- 备份大小：`foundation.sql.gz` 约 25KB（`/var/backups/bookfriend/20261217-000557`）。
- Flyway 应用耗时（production）：V23 183ms、V24 194ms、V25 191ms、V27 313ms、V28 124ms、V29 238ms；全部 < 0.5s。
- 生成列：`pay_payments.active_order_id bigint GENERATED ALWAYS AS (CASE WHEN status IN ('INITIATED','PAYING') THEN order_id ELSE NULL END) STORED`，唯一索引 `uk_pay_payments_active_order`。

> 结论：当前数据量下 V21–V29 全部可在秒级完成，无需 gh-ost/pt-osc、无需影子库。下面的风险分级用于未来数据增长时的决策，而非当前阻塞项。

## 2. 迁移逐项审计

| 版本 | 主要 DDL | MySQL 8.4 行为/风险 | 当前规模 | 判断 |
|---|---|---|---|---|
| V21 | 多表加 nullable 列；`pay_payments` 加 STORED 生成列 + 唯一索引；`qt_usages` 加列；回填 `actual/unbilled` | 加列多为 INSTANT；增加 STORED 生成列与唯一索引需重建/构建索引；回填为单条 UPDATE JOIN | 订单/支付 8–10 行 | 安全；大表需先按 `order_id` 去重再做唯一索引，生成列重建建议 gh-ost |
| V22 | 账本表加 `user_id`、多段 UPDATE JOIN 回填、加索引 | 加列/加索引 INPLACE；回填大表会长时间持锁/产生大事务 | 18/9/14 行 | 安全；大表需按主键分批回填，迁移与代码发布分离 |
| V23 | 回调表加列、DELETE 重复回调、替换唯一索引；额度表加定价快照列 | DELETE+唯一索引在重复数据存在时会失败（preflight 先拦截）；ENUM/索引变更 | 回调 3 行 | 安全；preflight 已检查重复 `(payment_no, external_txn_id)`/`external_txn_id` |
| V24 | 新表 nonce；预约表加 lease 列、回填、再 MODIFY NOT NULL、加索引 | 先 nullable → 回填 → NOT NULL 的 MODIFY 在 8.4 可能走 COPY/重建；大表需在线工具 | 预约 0 行 | 安全；大表采用 expand/contract + 分批回填 + 最后收紧约束 |
| V25 | 定价快照/账本列；`pay_callbacks` 加唯一 `external_txn_id`；回填 | 唯一索引要求无重复；preflight 已拦截重复 external_txn_id | 3 行 | 安全；大表需先去重 |
| V26 | `qt_usages` 加 `user_id`、回填、加索引 | 回填 JOIN 预约表；大表需分批 | 0 行 | 安全 |
| V27 | 支付/退款渠道列；`pay_refunds.status` ENUM 重排并插入 `PROCESSING`/`UNKNOWN`；退款尝试表；唯一索引 | **ENUM 重排/中间插入会触发表重建**；当前表小；大表应改为追加式 ENUM 或 VARCHAR+校验，并用维护窗口/gh-ost | 退款 2 行 | 当前安全；未来大表禁止原地重排 ENUM |
| V28 | 回调 Inbox 列、按 `applied` 回填状态、索引；新表 `pay_callback_nonces`/`mockpay_recon_reports` | 回填 UPDATE 全表；加列 INSTANT/INPLACE；当前表小 | 3 行 | 安全；大表回填需分批 |
| V29 | 新表 `qta_credit_limits`/`wlt_unbilled_adjustments`；预约/usage 加 `written_off_credits` + 索引 | 纯加列/新表/索引，无回填；0 行 | 0 行 | 安全，实测 238ms |

## 3. 在线变更策略（未来大表）

1. **先测规模**：迁移前用只读查询记录目标表 `table_rows`/`data_length`/`index_length`；`> 1,000,000 行` 或 `> 1GB` 视为大表，必须走在线方案。
2. **expand → backfill → contract**：
   - 加列保持 nullable/带默认值、加索引先 `ALGORITHM=INPLACE, LOCK=NONE`（MySQL 支持时）；
   - 回填按主键分批（每批 1–5k 行，事务短），并在低峰执行；
   - 最后一步收紧 NOT NULL/唯一约束单独迁移、单独验证。
3. **ENUM**：只允许在末尾追加值；重排/中间插入/删除值在 MySQL 中会重建表，需维护窗口或改为应用层校验 + `VARCHAR`（或新列双写切换）。当前生产数据量小，历史 V15/V27 已完成，不再回改旧迁移。
4. **唯一索引/去重**：先跑 `scripts/preflight-migration.sh`（已拦截重复活跃支付、重复回调 key、重复 external_txn_id 等）；重复数据清理与索引创建分离。
5. **工具边界**：当前单机 4C8G/40G，不使用 gh-ost/pt-online-schema-change（额外磁盘/IO/运维复杂度）；若单表过 1M 行，优先在维护窗口用 gh-ost，并预留 ≥2× 表大小的磁盘与备份。
6. **发布顺序**：备份（第 7 项 quiesce 一致性）→ preflight → 迁移（Flyway）→ 应用部署 → 对账/冒烟；失败用备份恢复，不以反向 DDL 回滚。
7. **禁止**：未经备份的 DDL、直接修改已应用迁移文件、在 ENUM 中间插值、无 preflight 的唯一约束上线。

## 4. 本次审计结论

- V21–V29 在当前生产规模（<1MB、最大表 18 行）下无锁表风险，实测均 <0.5s；无需大表 DDL 演练/影子库，符合单人裁剪范围。
- 已识别未来大表高风险点：V21 STORED 生成列/唯一索引、V24 NOT NULL 收紧、V27 ENUM 重排、各回填 UPDATE；策略与门禁已写入本文和 `docs/release-deploy-runbook.md`。
- 生成列/ENUM 与 Java 枚举一致性由 `DatabaseInvariantIT` 在 CI 中持续校验。
