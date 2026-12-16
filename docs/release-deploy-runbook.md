# 发布门禁与部署手册（第 8 项）

> 配套脚本：`scripts/deploy.sh`、`scripts/preflight-migration.sh`、`scripts/backup.sh`、`scripts/restore.sh`、`scripts/compose-smoke.sh`、`scripts/concurrency-soak.sh`。适用于当前单机生产（`116.62.62.211`，`/root/workspace/bookfriend-platform`）。

## 1. 发布前（本地）

```bash
mvn -B -ntp verify
mvn -B -ntp -pl foundation-app-core,foundation-app-gateway -am package -DskipTests
sha256sum foundation-app-core/target/foundation-app-core-0.1.0-SNAPSHOT.jar \
          foundation-app-gateway/target/foundation-app-gateway-0.1.0-SNAPSHOT.jar
scp foundation-app-core/target/foundation-app-core-0.1.0-SNAPSHOT.jar \
    root@116.62.62.211:/root/workspace/bookfriend-platform/foundation-app-core/target/
scp foundation-app-gateway/target/foundation-app-gateway-0.1.0-SNAPSHOT.jar \
    root@116.62.62.211:/root/workspace/bookfriend-platform/foundation-app-gateway/target/
```

- 如需同时发布 `mock-payment`，额外构建并上传 `mock-payment/target/mock-payment-0.1.0-SNAPSHOT.jar`，部署时加 `--with-mockpay` 并提供 `BOOKFRIEND_MOCKPAY_JAR_SHA256`。
- 服务器无 Java/Maven，必须在本地（或 CI）构建 jar；`deploy.sh` 只做哈希校验、镜像构建和发布门禁。

## 2. 服务器发布门禁

```bash
cd /root/workspace/bookfriend-platform
BOOKFRIEND_CORE_JAR_SHA256=<sha256> \
BOOKFRIEND_GATEWAY_JAR_SHA256=<sha256> \
EXPECT_UPSTREAM=404 \
bash scripts/deploy.sh
```

`deploy.sh` 强制顺序：

1. 检查工作区 clean、jar 存在、jar sha256 与传入值一致（不符合立即失败）；
2. `git pull --ff-only`，记录 before/after commit；
3. 给当前镜像打 `pre-deploy-<timestamp>` 回滚 tag；
4. `scripts/preflight-migration.sh`（脏数据/对账门禁）；
5. `scripts/backup.sh` 并校验 `SHA256SUMS`；
6. `docker compose ... build commerce-core quota-gateway`（或含 mock-payment）；
7. 先 `up -d --no-deps commerce-core` 并等 healthy，再 gateway 并等 healthy（`mock-payment` 先起）；
8. 再跑一次 `preflight`；
9. `scripts/compose-smoke.sh`（默认 `EXPECT_UPSTREAM=404`，可用 env 覆盖）；
10. 对账门禁：最新 `mockpay_recon_reports`/`recon_reports` 不得为 `MISMATCH`；
11. Prometheus 可达时检查全部 target `up=1`，并打印 firing 告警数；
12. 任一步失败打印回滚命令，退出非 0。

- **dry-run**：`... bash scripts/deploy.sh --dry-run` 只做 clean/jar hash/preflight/回滚 tag，不备份、不构建、不重启，用于验证发布包与门禁。
- **自动回滚**：`BOOKFRIEND_DEPLOY_AUTO_ROLLBACK=1` 时失败会尝试把 `pre-deploy-*` 镜像 tag 回 `latest` 并重启 core/gateway；默认只打印命令，人工确认后执行。
- 回滚命令示例：`docker image tag bookfriend-platform-commerce-core:pre-deploy-YYYYMMDD-HHMMSS bookfriend-platform-commerce-core:latest`，gateway 同理，再 `docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps up -d --no-deps commerce-core quota-gateway`。
- 数据恢复只在确有数据回滚需要时执行：`bash scripts/restore.sh <backup_dir>`。

## 3. preflight 的 CI 覆盖与测试钩子

- `scripts/preflight-migration.sh` 默认通过 `docker compose exec -T mysql` 查询生产容器；
- 测试时可用环境变量指向临时容器：
  `BOOKFRIEND_PREFLIGHT_MYSQL_CONTAINER=<container-id> BOOKFRIEND_PREFLIGHT_MYSQL_ROOT_PASSWORD=<root-password>`；
- `PreflightMigrationIT`（CI Testcontainers MySQL）覆盖：
  - 迁移后干净库 → `preflight ok`，退出 0；
  - 注入 verified DEAD 回调 → 退出非 0，输出 `BLOCK`/`dead_verified_callbacks=1`；
  - 临时去掉唯一活跃支付索引并注入重复活跃支付 → 退出非 0，输出 `duplicate_active_payments=1`（`finally` 清理行并恢复唯一索引）；
- V29 后 preflight 新增 `unbilled_writeoff_mismatch` 检查（`qt_usages.written_off_credits` 与 `wlt_unbilled_adjustments.amount_credits` 必须一致），不一致则阻断发布。

## 4. 并发轮次与浸泡

- `P0HardeningFlowIT.createIntentAndConfirmMockConcurrentlyNeverDeadlocksOrDuplicatesActivePayments` 的轮次由环境变量 `BOOKFRIEND_CONCURRENCY_ROUNDS` 控制：
  - 本地默认 25；CI 默认 100（`.github/workflows/java-ci.yml` 的 workflow env）；
  - 手动浸泡：`scripts/concurrency-soak.sh 1000`；GitHub Actions 可 `workflow_dispatch` 输入 `concurrency_rounds=1000`，或推送 `soak/*` 分支（如 `soak/1000`）自动以 1000 轮运行（`workflow_dispatch` 需要 token 的 workflows 权限；无权限时用 soak 分支）。
- 每次循环创建订单 → 并发 `createIntent + confirmMock`，断言无重复活跃支付、仅 1 笔支付、订单 PAID、无死锁；1000 轮用于验证长尾并发与连接池稳定性。

## 5. 其他 CI 门禁

- `DatabaseInvariantIT`：
  - ABBA 旧锁序（order→payment vs payment→order）确定性触发 1 个死锁，统一 order→payment 锁序 2 线程均成功；
  - `pay_payments/ pay_refunds/ ord_orders` ENUM 与 Java 枚举一致；回调/额度/秒杀 ENUM 与代码常量一致；
  - `active_order_id` 生成列表达式含 `INITIATED/PAYING`，逐状态验证生成值，唯一索引拒绝重复活跃支付；
- `DeadlockRetryTemplateTest`：事务外死锁重试 1 次成功、达到 maxAttempts 抛出、非死锁错误不重试；
- `PreflightMigrationIT`：见上；
- 告警规则 `promtool test rules`；CI 还上传测试报告 artifact。

## 6. 首次接入步骤（本项合并后）

1. `main` CI 绿后，服务器 `git pull --ff-only`（只更新脚本/测试/文档，无需重建镜像）；
2. 运行 `... bash scripts/deploy.sh --dry-run` 验证新门禁（需传入当前 jar 的真实 sha256）；
3. 实际发布按第 2 节执行；若仅脚本变更，可直接 `git pull` + `bash scripts/preflight-migration.sh` 验证；
4. 记录 CI run、1000 轮浸泡 run、dry-run 输出到 `.team/item8-deploy-record.md`。
