# 备份与灾备运行手册（第 7 项）

> 对应 `docs/java-line-closure-plan.md` 第 7 节、`docs/java-line-solo-plan.md` Bus 3。配套脚本：`scripts/backup.sh`、`scripts/rpo-marker.sh`、`scripts/verify-archive-manifests.sh`、`scripts/recon-sql-check.sh`、`scripts/restore-drill-app-smoke.sh`、`scripts/restore-drill.sh`、`scripts/backup-dr-drill.sh`、`scripts/amplify-drill.sh`、`scripts/install-backup-schedule.sh`；定时模板：`deploy/systemd/`、`deploy/cron/`、`deploy/backup.env.example`。
> 适用生产：单机 4C8G/40G，`/root/workspace/bookfriend-platform`，compose project `bookfriend-platform`。

## 1. 现状与边界（先看）

已落地并本地测试覆盖：

- **一致性备份窗口**：`BOOKFRIEND_BACKUP_QUIESCE=1` 时按 `quota-gateway → mock-payment → commerce-core` 停止写入服务（保留 mysql/redis/kafka），`trap` 保证任何失败路径恢复；`metadata.txt` 记录 `consistency=quiesced`、`quiesce_started/completed`、`quiesce_duration_seconds`、`quiesce_services_stopped`、`quiesce_restore_status`；`QUIESCE=0` 明确写 `consistency=online-best-effort` 并告警。
- **半成品隔离**：备份先写 `.staging-*`，成功后再原子改名发布；失败不产生伪备份目录。保留既有互斥锁、`SHA256SUMS`、保留策略（`BOOKFRIEND_BACKUP_KEEP`，默认 7）。
- **快照 hook**：`BOOKFRIEND_BACKUP_SNAPSHOT_CMD` 非空时优先于停写（不停止服务），记录 `consistency=snapshot-hook` 与耗时；失败即中止。
- **异地复制**：`BOOKFRIEND_BACKUP_REMOTE` 支持 `rclone:<remote>:<path>` 或**已挂载的本地目录**；复制后校验 `SHA256SUMS`/`rclone check`，按 `BOOKFRIEND_BACKUP_REMOTE_KEEP` 清理远端旧备份；未配置时日志/元数据/指标明确“仅本机”。凭据只在 rclone 配置/挂载中，不写仓库。
- **归档全量一致性**：`verify-archive-manifests.sh` 对 `common_archive_manifests` 做全量 SHA-256 校验，**引用缺失/哈希不一致/非法路径必须失败**；归档卷中不在 manifest 的文件作为**孤儿文件警告**（报告列出，不失败）。
- **恢复演练**：`restore-drill.sh` 在隔离网络启动临时 MySQL/Redis/(mockpay)/commerce-core，恢复 DB+卷，等待 `/actuator/health/readiness`，执行用户/目录/上传/订单/支付/退款/额度/钱包接口、既有恢复数据读取（用演练实例自身 JWT secret 临时签发 token）、管理端只读/归档 manifest/mockpay 对账、23 项核心对账 SQL、RPO marker 校验，记录 DB 恢复/启动/RTO，最后清理全部隔离资源；不触碰生产容器与数据。
- **RPO/RTO 实测**：`backup-dr-drill.sh` 串起 pre/post marker → quiesce 备份 → restore-drill → marker 清理 → 报告/TSV；`amplify-drill.sh` 构造 10 万订单/10 万审计/1000 归档文件放大备份并测恢复（RPO 记 NA，离线构造）。
- **定时与通知**：systemd timer（每日 03:00 备份、每周日 04:30 恢复演练，`Asia/Shanghai`）或 `/etc/cron.d` 方案；`install-backup-schedule.sh` 安装/卸载；失败通知主链路为 textfile 指标 → Prometheus 规则 → Alertmanager → webhook（第 6 项），本地日志与可选 `BOOKFRIEND_BACKUP_NOTIFY_CMD` 兜底。
- **观测**：`bookfriend_backup_*` / `bookfriend_restore_drill_*` 指标原子写入 `/var/backups/bookfriend/metrics`（755；文件 644），由 `node-exporter` textfile collector 采集。

**未验证/外部边界（不假装闭环）**：

| 项 | 状态 | 说明 |
|---|---|---|
| 真实异地存储 | 未配置/未实测 | 代码支持 rclone 与已挂载目录并本地模式测试通过；真实 OSS/S3/SFTP 目标与凭据需用户提供，由 lead 在生产配置后演练 |
| 真实值班外发 | 依赖第 6 项 | 备份侧只落指标+本地日志+可选 hook；Prometheus/Alertmanager webhook 外发与接收端由第 6 项验证 |
| 生产 Docker 恢复演练 | **待 lead 在生产执行** | 本机无 Docker；脚本编排由 fake docker/curl 单测覆盖，真实镜像/MySQL 8.4.13 启动与冒烟待服务器验证（见第 7 节命令） |
| 放大实测生产数字 | **待 lead 在生产执行** | 10 万订单放大 SQL 与 23 项对账 SQL 已在本机 MySQL 8.0.44 真实运行（见 §5.3）；生产 4C8G/MySQL 8.4.13 的耗时/磁盘以服务器实测为准 |
| LVM/文件系统快照 | 仅 hook 位 | 未在支持快照的节点验证；生产默认用停写窗口 |
| Redis/Kafka 备份 | 不包含 | Redis 为缓存/限流/短租约，恢复后重建；Kafka 不在本备份范围（生产 Outbox/DLT 有 DB 兜底，Kafka 仅投递通道）。如需保留需单独方案 |
| 百万行/异地多活 | 不做 | 单人裁剪范围；放大样本 10 万订单用于观察量级差异 |
| rsync 远端模式 | 不支持 | 远端保留/校验和用 rclone 或挂载目录更可靠；rsync 远端保留策略易半成品，故不提供 |

## 2. 备份脚本 `scripts/backup.sh`

### 2.1 模式选择

```bash
# 生产定时/演练：停写窗口一致性备份（推荐）
BOOKFRIEND_BACKUP_QUIESCE=1 bash scripts/backup.sh

# 发布门禁/deploy.sh 内部调用：默认 online-best-effort（不停止写入服务）
bash scripts/backup.sh

# 节点支持 LVM/文件系统快照时：hook 优先于停写（未在真实节点验证）
BOOKFRIEND_BACKUP_SNAPSHOT_CMD='your-snapshot-command' bash scripts/backup.sh
```

- `BOOKFRIEND_BACKUP_QUIESCE=1`：停止 `quota-gateway`（先断入口）→ `mock-payment` → `commerce-core`；`mysql`/`redis`/`kafka` 保持运行；停写期间执行 `mysqldump --single-transaction` 与 `uploads`/`python-data`/`archive` 卷 tar；完成后按相反顺序 `start` 并用 `ps --status running` 复核；最多重试 3 次，仍失败则打印人工恢复命令并非 0 退出。**只在备份开始前处于 running 的服务会被停止/恢复**，未运行的服务跳过并记入 `quiesce_services_skipped`。
- `BOOKFRIEND_BACKUP_QUIESCE=0`（默认）：`metadata` 写 `consistency=online-best-effort`，日志 WARN；恢复后可能需要人工对账/补偿（但 `SHA256SUMS`、manifest、对账门禁仍校验）。
- `BOOKFRIEND_BACKUP_SNAPSHOT_CMD`：非空时**优先于停写**（即使同时设置 QUIESCE=1），记录 `snapshot_hook=ok|failed`、耗时；hook 失败即中止；hook 负责在 dump/tar 期间保证一致性（例如触发 LVM 快照并保持）。本机未验证真实快照，默认生产用 QUIESCE=1。
- 停写窗口时长：`quiesce_started`（开始停止服务）→ `quiesce_completed`（全部恢复 running）；实测 Windows 本地 fake docker 约 0–5s，生产预期为秒级（mysqldump 小库 + 卷 tar 时长）；放大演练为离线构造，不测该窗口。

### 2.2 环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `BOOKFRIEND_BACKUP_DIR` | `/var/backups/bookfriend` | 备份根目录；目录内 `logs/`（700）、`metrics/`（755） |
| `BOOKFRIEND_BACKUP_KEEP` | `7` | 本机保留最近 N 个 `YYYYMMDD-HHMMSS` 备份目录 |
| `BOOKFRIEND_BACKUP_QUIESCE` | `0` | `1`=停写窗口；生产定时/演练设为 `1` |
| `BOOKFRIEND_BACKUP_QUIESCE_SERVICES` | `quota-gateway mock-payment commerce-core` | 停写顺序（恢复顺序相反） |
| `BOOKFRIEND_BACKUP_SNAPSHOT_CMD` | 空 | 快照 hook；非空时优先于停写 |
| `BOOKFRIEND_BACKUP_REMOTE` | 空 | `rclone:<remote>:<path>` 或已存在本地挂载目录；未配置仅本机并告警 |
| `BOOKFRIEND_BACKUP_REMOTE_KEEP` | 同 `KEEP` | 远端保留份数 |
| `BOOKFRIEND_BACKUP_COMPOSE_FILES` / `COMPOSE_FILE` | 空 | 生产 overlay，冒号分隔；如 `docker-compose.yml:docker-compose.prod.yml`。脚本显式加 `-f`；未设置时仅 base compose |
| `BOOKFRIEND_COMPOSE_PROJECT` | `bookfriend-platform` | compose project / 卷名前缀 |
| `BOOKFRIEND_BACKUP_METRICS_DIR` | `$BOOKFRIEND_BACKUP_DIR/metrics` | textfile 指标输出目录（node-exporter 挂载） |
| `BOOKFRIEND_BACKUP_NOTIFY_CMD` | 空 | 失败兜底命令（`bash -c`；注入 `BOOKFRIEND_BACKUP_FAILURE_STAGE/EXIT_CODE/LOG_FILE/STAMP`）；主通知链路是 Alertmanager |
| `BOOKFRIEND_BACKUP_TAR_IMAGE` | `alpine:3.20` | 卷打包镜像 |
| `BOOKFRIEND_BACKUP_RESTART_SLEEP` | `2` | 恢复写入服务重试间隔秒数（测试可设 0） |
| `BOOKFRIEND_BACKUP_LOG` | `$BOOKFRIEND_BACKUP_DIR/logs/backup.log` | 主日志 |

生产 overlay 说明：设置 `COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml` 时，compose 会校验生产必填变量（`MYSQL_PASSWORD` 等）；这些来自**仓库根 `.env`**（compose 从 WorkingDirectory/当前目录自动加载，`backup.env` 不放密钥）。在 `deploy.sh` 内部调用 `backup.sh` 时默认不设置 overlay、QUIESCE=0，行为与第 8 项一致；如发布时也想一致备份，可 `BOOKFRIEND_BACKUP_QUIESCE=1 bash scripts/deploy.sh`（环境变量会传给内部 `backup.sh`；停写后 deploy 会立刻重建/重启服务）。

### 2.3 产物与元数据

成功备份目录（`$BOOKFRIEND_BACKUP_DIR/<YYYYMMDD-HHMMSS>/`，权限 700/600）：

- `foundation.sql.gz`（`--single-transaction --routines --triggers`）
- `uploads.tar.gz` / `python-data.tar.gz` / `archive.tar.gz`（存在的卷；缺失卷 WARN 跳过）
- `metadata.txt`：`started_at`、`created_at`（ISO 本地时间，兼容第 3 项回填门禁）、`created_at_epoch`、`backup_duration_seconds`、`git_revision`、`compose_project`、`files`、`consistency`、`quiesce_requested`、`quiesce_services_stopped`、`quiesce_services_skipped`、`quiesce_started`、`quiesce_completed`、`quiesce_duration_seconds`、`quiesce_restore_status`、`snapshot_*`、`data_snapshot_started_at/completed_at/epoch`、`remote_configured`、`remote_mode`、`remote_target`（脱敏）、`remote_retention_keep`、`hostname`
- `SHA256SUMS`（含 `metadata.txt`）
- 日志：`$BOOKFRIEND_BACKUP_DIR/logs/backup.log`（每次运行追加；失败打印 `BACKUP FAILED stage=... exit=...`）
- 指标：`$BOOKFRIEND_BACKUP_DIR/metrics/bookfriend_backup.prom`

`quiesce_restore_status`：`restored`（正常恢复）/`not-needed`（快照模式或请求时无写入服务在运行）/失败路径下为 `failed` 并输出 `MANUAL RECOVERY: docker compose -p bookfriend-platform [-f ...] --profile apps start ...`。

### 2.4 失败处理与人工恢复

任一失败（停写失败、dump 失败、卷打包失败、SHA/元数据写入失败、发布冲突、异地复制失败）都会：

1. `trap` 恢复所有被停止的写入服务（3 次重试；仍失败则保留停写状态并打印人工恢复命令）；快照/online 模式无需恢复；
2. 删除 `.staging-*`；**不发布伪备份**（已发布的本地备份在异地失败时保留）；
3. 写 `bookfriend_backup_last_status 0`（保留上次成功时间戳），追加 `failure` 日志，执行 `BOOKFRIEND_BACKUP_NOTIFY_CMD`（若配置）；
4. 非 0 退出；`systemd` 单元标记失败。

人工恢复（停写服务未能自动恢复时；从仓库根执行，带生产 overlay）：

```bash
cd /root/workspace/bookfriend-platform
docker compose -p bookfriend-platform -f docker-compose.yml -f docker-compose.prod.yml --profile apps start commerce-core mock-payment quota-gateway
# 核对三者 running + 健康：
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps ps
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps ps -q --status running quota-gateway mock-payment commerce-core
curl -fsS http://127.0.0.1:8080/actuator/health/readiness
```

失败排查：`tail -n 120 /var/backups/bookfriend/logs/backup.log`；`docker ps -a | grep bookfriend`；`cat /var/backups/bookfriend/metrics/bookfriend_backup.prom`；确认 `.env` 与 `COMPOSE_FILE` 对应、磁盘剩余空间、`docker volume inspect bookfriend-platform_archive`。

### 2.5 异地复制（`BOOKFRIEND_BACKUP_REMOTE`）

- **rclone**：`BOOKFRIEND_BACKUP_REMOTE=rclone:oss:bookfriend-backups`（示例）；需 root 安装 rclone 并配置 `~/.config/rclone/rclone.conf`（凭据不入仓库/备份归档）。脚本执行 `rclone copy <out> <remote>/<stamp> --checksum` → `rclone check --one-way` → 按 `rclone lsf --dirs-only` 清理超过保留数的旧目录。
- **本地挂载目录**：`BOOKFRIEND_BACKUP_REMOTE=/mnt/offsite/bookfriend`；目录必须已存在（脚本拒绝自动创建，避免磁盘未挂载时写到根分区；也拒绝位于 `BOOKFRIEND_BACKUP_DIR` 内/包含关系）；`cp -a` 后在远端 `sha256sum -c SHA256SUMS`；按保留数清理。
- 失败策略：远端复制/校验失败 → 本次运行失败（`status=0`，触发告警），本地备份保留，旧本地备份**不会**被清理（本地保留在远端成功之后执行）。
- 未配置：WARN `BOOKFRIEND_BACKUP_REMOTE not configured: local-only backup`；metadata `remote_configured=0`；指标 `bookfriend_backup_last_consistency_quiesced` 只反映一致性模式，不反映异地；请通过日志/文档确认边界。
- 生产启用前建议：先测试 `rclone lsd <remote>:<path>`；演练 `rclone copy` 与 `check`；确认 40G 磁盘与远端容量；本项未对真实远端做验证。

### 2.6 观测与告警对接（与第 6 项）

指标文件（原子 tmp+mv，目录 755、文件 644；node-exporter textfile collector 以 `nobody` 读取）：

`/var/backups/bookfriend/metrics/bookfriend_backup.prom`

| 指标 | 含义 |
|---|---|
| `bookfriend_backup_last_status` | `1` 成功 / `0` 失败（首次运行前无文件；从未成功时失败写 0） |
| `bookfriend_backup_last_success_timestamp_seconds` | 最近成功完成 Unix 秒；失败时保留上次成功；从未成功为 0 |
| `bookfriend_backup_last_attempt_timestamp_seconds` | 最近一次尝试开始 Unix 秒 |
| `bookfriend_backup_last_duration_seconds` | 最近一次尝试耗时秒 |
| `bookfriend_backup_last_failure_timestamp_seconds` | 最近失败 Unix 秒（从未失败 0） |
| `bookfriend_backup_last_consistency_quiesced` | `1`=quiesce/snapshot 窗口，`0`=online-best-effort |
| `bookfriend_backup_last_rpo_seconds` | 距上次成功备份的间隔（首次 0；成功=本次数据快照完成−上次成功；失败=本次尝试−上次成功） |

`docker-compose.yml` 的 `node-exporter` 必须保留（第 7 项最小改动，与第 6 项 alertmanager/alert-sink 段落互不重叠）：

```yaml
  node-exporter:
    # ...
    command:
      - --path.rootfs=/host
      - --path.procfs=/host/proc
      - --path.sysfs=/host/sys
      - --collector.filesystem.mount-points-exclude=^/(dev|proc|sys|run|var/lib/docker/.+)($|/)
      - --collector.textfile.directory=/var/lib/node_exporter/textfile_collector
    volumes:
      - /:/host:ro,rslave
      - /var/backups/bookfriend/metrics:/var/lib/node_exporter/textfile_collector:ro
```

- 告警规则（由第 6 项在 `monitoring/alerts.yml` 落地，建议阈值）：`bookfriend_backup_last_status == 0`（失败）；`time() - bookfriend_backup_last_success_timestamp_seconds > 90000`（25h 过期；缺失 series 不触发）。恢复演练可选：`bookfriend_restore_drill_last_status == 0` 或 `time() - bookfriend_restore_drill_last_success_timestamp_seconds > 691200`（8 天）。
- 采集前置：`backup.sh`/`restore-drill.sh` 自动创建 `metrics/`（755）；`install-backup-schedule.sh` 也会预建。node-exporter 需以 `monitoring` profile 运行且挂载目录存在（缺失时 Docker 会建 root 属主目录，随后脚本 `chmod 755`）。
- 失败外发链路：指标 → Prometheus 规则 → Alertmanager → webhook/SMTP（第 6 项）；本项**不**在 backup.sh 内直连 webhook，避免重复；`BOOKFRIEND_BACKUP_NOTIFY_CMD` 只作本地/自定义兜底（示例：调用已有通知脚本）。真实值班外发未验证。

## 3. 恢复演练 `scripts/restore-drill.sh`

### 3.1 用法

```bash
# 对最新备份做完整演练（隔离 MySQL/Redis/mockpay/commerce-core + 应用级冒烟 + 对账 + manifest）
bash scripts/restore-drill.sh

# 指定备份目录 / 报告文件 / RPO marker / 保留现场
bash scripts/restore-drill.sh /var/backups/bookfriend/20261217-030000 \
  --rpo-pre <pre-token> --rpo-post <post-token> \
  --report /var/backups/bookfriend/drill-reports/restore-drill-manual.report

# 仅数据层（更快，不启动 core/mockpay/redis；仍校验 DB/卷/manifest/对账 SQL/RPO marker）
bash scripts/restore-drill.sh --skip-app

# 保留隔离容器/卷/网络/解包目录用于排查（结束后按打印内容手动清理）
bash scripts/restore-drill.sh --keep
```

常用选项/环境：`--rpo-pre/--rpo-post`（或 `BOOKFRIEND_DRILL_RPO_PRE_TOKEN/POST_TOKEN`）、`--no-mockpay-recon`、`BOOKFRIEND_DRILL_APP=0`、`BK_DRILL_APP_IMAGE`（默认 `bookfriend-platform-commerce-core:latest`，生产由 `deploy.sh` 构建的本地镜像）、`BOOKFRIEND_DRILL_MOCKPAY_IMAGE`（默认 `bookfriend-platform-mock-payment:latest`，存在则启动）、`BOOKFRIEND_DRILL_APP_TIMEOUT`（默认 180s）、`BOOKFRIEND_DRILL_APP_PORT`（默认自动选 18081–18120 空闲回环端口）、`BOOKFRIEND_DRILL_KEEP=1`、`BOOKFRIEND_DRILL_REPORT_DIR`（默认 `<backup-root>/drill-reports`）、`BOOKFRIEND_DRILL_MYSQL_IMAGE=mysql:8.4.13`、`BOOKFRIEND_DRILL_REDIS_IMAGE=redis:8.12.2`、`BOOKFRIEND_COMPOSE_FILES/COMPOSE_FILE`（用于只读查询生产参考计数；不用于隔离实例）。

### 3.2 流程与安全边界

1. **备份校验**：`SHA256SUMS` 必须存在且通过（缺失失败；`BOOKFRIEND_SKIP_CHECKSUM=1` 才可跳过）；`gzip -t` + 每个 `*.tar.gz` 的 `tar tzf`。
2. **生产参考计数（只读、可选）**：若 `docker compose ps -q mysql` 找到运行中的生产 mysql，只读查 `tables/flyway/users/books/orders/payments/refunds/recon/manifests` 写入报告；与恢复库对比仅作信息（`prod_reference_match=1/0/unknown`，不因生产较新而失败）。
3. **隔离资源**（名称带 `bf-restore-drill-<stamp>-<pid>`）：临时 Docker network、MySQL 容器+卷、Redis 容器、可选 mockpay 容器、应用容器；`--keep` 时保留并打印名称，否则 `trap` 无条件清理（含失败路径）。
4. **恢复 DB**：`gunzip -c foundation.sql.gz | docker exec -i <mysql> mysql foundation`，记录 `db_restore_ms`；查恢复库摘要 `db_*`。
5. **恢复卷**：`uploads`/`python-data`/`archive` 解包到临时目录；uploads 逐文件 `sha256sum` 验证可读（`uploads_files_verified`、`uploads_readable=1`）；archive 交 manifest 校验。
6. **归档 manifest 全量校验**：调用 `verify-archive-manifests.sh`：manifest 引用缺失/哈希不一致/非法路径 → 失败；孤儿文件 → 报告 `archive_orphan_file=...` + `archive_orphan_files=N`，仅 WARN（`archive_manifest_verification=ok-with-orphans`）。输出写入演练报告。
7. **RPO marker**：`--rpo-pre` 必须在恢复库 `common_audit` 存在（`action=RPO_MARKER`、`detail_json` 含 token）；`--rpo-post` 必须**不存在**；否则失败。`rpo_upper_bound_seconds = metadata.data_snapshot_completed_epoch − pre marker target_id`（`target_id` 即写入时的 Unix 秒，等价 `detail_json.written_at_epoch`；显式存 epoch 可避免生产 MySQL UTC 与隔离演练 MySQL `TZ=Asia/Shanghai` 的 `UNIX_TIMESTAMP(created_at)` 时区偏差）。保守上界。
8. **核心对账 SQL**：`recon-sql-check.sh` 执行 23 项只读检查（与 `ReconService.run()` 对应；`orderPaymentLedgerConsistency` 改写为等价集合查询以适配放大数据），全部 `actual==expected` 才通过；并检查恢复库最新 `recon_reports`/`mockpay_recon_reports` 不得为 `MISMATCH`。
9. **应用级验证**（默认开启）：
   - 镜像检查：`commerce-core` 镜像不存在则失败（`BOOKFRIEND_DRILL_APP=0` 或 `--skip-app` 可跳过）；
   - 启动隔离 Redis、可选 mockpay（同恢复库、演练专用随机 secret、别名 `mock-payment`）、commerce-core（`SPRING_PROFILES_ACTIVE=prod`；随机 `BOOKFRIEND_JWT_SECRET/INTERNAL/CHANNEL/CALLBACK`；`MQ_ENABLED=false`；挂载恢复后的 uploads/archive 目录；只绑定 `127.0.0.1:<port>`）；
   - 轮询 `/actuator/health/readiness` 直到 `{"status":"UP"}`，记录 `app_start_seconds`；超时失败并抓容器日志尾部到日志文件；
   - `restore-drill-app-smoke.sh` 冒烟：注册新演练用户 → 目录/产品/钱包/用量/额度/订单/支付/退款接口 → 上传一本演练书并回读 → 用**演练实例自己的 JWT secret** 临时签发 token 读取恢复库既有书/订单/支付/退款（校验 token `sub`/`version`；仅隔离实例）→ 管理端只读（ops summary、archive manifests、订单/支付/退款详情）→ 可选触发 `POST /api/admin/payments/mockpay-recon/run` 并要求 `status=OK`（默认启动 mockpay 时触发；`--no-mockpay-recon` 跳过）→ 校验最新 mockpay 对账非 `MISMATCH`；
   - 再次查询最终 `recon_latest_final`/`mockpay_recon_latest_final`，`MISMATCH` 失败；
   - `--skip-app` 时跳过 9，其余照常。
10. **报告与指标**：报告 `$BOOKFRIEND_DRILL_REPORT_DIR/restore-drill-<stamp>.report`（或 `--report`），内含 `drill_status=OK|FAILED`、`failed_stage`、`db_*`、`*_files/bytes`、`archive_manifest_*`、`rpo_*`、`recon_sql_*`、`recon_latest*`、`smoke_*`、`app_start_seconds`、`smoke_duration_ms`、`restore_rto_seconds`、`drill_total_seconds` 等；指标 `bookfriend_restore_drill.prom`（`..._last_status`、`..._last_success_timestamp_seconds`、`..._last_attempt_timestamp_seconds`、`..._last_rto_seconds`、`..._last_rpo_seconds`、`..._last_failure_timestamp_seconds`）。
11. **清理**：`trap` 删除容器/卷/网络/解包目录；失败同样清理（`--keep` 除外），报告保留；不修改生产数据/容器/卷（除只读参考计数）。

**不触碰生产**：隔离实例使用随机 root 密码、随机演练 JWT/内部/支付 secret（不是生产值）、独立临时 network/volume、独立回环端口；生产参考仅只读 `SELECT`；唯一写生产的是 `backup-dr-drill.sh` 在 `common_audit` 写入/删除的演练 marker 行（`action=RPO_MARKER`，演练结束默认清理）与备份本身。

**RTO 定义**：`restore_rto_seconds` = 开始恢复 DB → 应用冒烟 + 最终对账检查完成；不含故障发现/决策/人工确认时间。`drill_total_seconds` = 脚本开始 → 全部校验/清理前。`app_start_seconds` = 应用容器启动 → readiness UP。

### 3.3 失败排查

- 看报告 `report_file` 与 `$BOOKFRIEND_BACKUP_DIR/logs/restore-drill.log`；`failed_stage` 指明阶段（`verify-backup`、`isolated-mysql-start`、`db-restore`、`volumes-restore`、`uploads-verify`、`manifest-verify`、`rpo-marker`、`recon-sql`、`recon-latest`、`app-image`、`isolated-redis-start`、`isolated-mockpay-start`、`app-start`、`context-extract`、`app-smoke`、`recon-latest-final`）。
- 应用启动失败：`docker logs <app>` 或日志文件尾部（`restore-drill.sh` 已抓取 `--tail 100`）；`--keep` 保留容器/解包目录后手动 `docker logs`、`curl 127.0.0.1:<port>/actuator/health/readiness`。
- 镜像缺失：生产先确认 `docker images | grep bookfriend-platform`；镜像由 `deploy.sh` 构建，`BOOKFRIEND_DRILL_APP_IMAGE` 可显式指定。
- MySQL 未就绪：确认镜像已拉取、磁盘/内存足够；`BOOKFRIEND_DRILL_MYSQL_TIMEOUT` 可调。
- 端口占用：`BOOKFRIEND_DRILL_APP_PORT=1809x` 指定。
- 保留现场时不要忘记清理：按 `--keep` 打印的容器/卷/网络/`vol_dir` 名称执行 `docker rm -f`、`docker volume rm`、`docker network rm`、`rm -rf`。

### 3.4 真实灾难恢复操作（与演练区分）

`restore-drill.sh` 只做隔离验证，**不会**改动生产数据。若确需用备份回滚生产数据（如迁移/脏数据事故），按以下顺序人工执行：

```bash
cd /root/workspace/bookfriend-platform
set -a; . /etc/bookfriend/backup.env; set +a
BACKUP=/var/backups/bookfriend/<YYYYMMDD-HHMMSS>       # 选定备份
(cd "$BACKUP" && sha256sum -c SHA256SUMS)               # 1) 先验 SHA
# 2) 停止写入服务（restore.sh 自身不会停写；务必先停，避免恢复期间写入/半恢复）
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps stop quota-gateway mock-payment commerce-core
# 3) 恢复 DB + uploads/python-data/archive 卷（会先做 pre-restore 安全 dump 到备份目录）
bash scripts/restore.sh "$BACKUP"
# 4) 确认恢复结果（tables/users/orders/payments/refunds 摘要）后启动服务
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps start commerce-core mock-payment quota-gateway
curl -fsS http://127.0.0.1:8080/actuator/health/readiness
```

- 恢复后必须先核对：`restore.sh` 输出的 DB 摘要、`bash scripts/recon-sql-check.sh --compose-project bookfriend-platform`、`EXPECT_UPSTREAM=404 bash scripts/compose-smoke.sh`（可选）、最新 `recon_reports`/`mockpay_recon_reports` 非 MISMATCH、`metadata.txt` 与备份目录 `SHA256SUMS`。
- 生产环境停写会中断服务；恢复窗口应选择维护时段并记录开始/结束时间；恢复前建议先对当前故障库再做一次 `backup.sh`（或至少保留 `restore.sh` 自动生成的 `pre-restore-*` 安全 dump）。
- 恢复演练证明的是“备份可恢复且应用可验证”，不能替代恢复决策；数据回滚仍需人工确认影响范围与对账结果。

## 4. RPO marker 与端到端演练 `scripts/backup-dr-drill.sh`

### 4.1 设计

RPO marker 是写入 `common_audit` 的一行随机 token（不改迁移、不建新表）：`action='RPO_MARKER'`、`target_type='backup_dr'`、`request_id=<token>`、`detail_json={"marker":"<token>","phase":"pre|post","label":"...","written_at":...,"written_at_epoch":...}`。

- `pre`：备份**前**写入；备份成功 → 恢复后**必须存在** ⇒ 恢复点不早于 pre 写入时刻。
- `post`：备份**后**写入；恢复后**必须不存在** ⇒ 恢复点不晚于 post 写入时刻（备份完成前）。
- 二者夹住备份窗口；`rpo_upper_bound_seconds = data_snapshot_completed_epoch − pre_marker.target_id`（`target_id` 为 marker 写入时的 Unix 秒；等价 `written_at_epoch`；不使用 `UNIX_TIMESTAMP(created_at)`，避免生产/隔离 MySQL 时区不一致造成 8 小时偏差；保守上界；quiesce 窗口内无写入时实际丢失为 0，但本指标不假设无写入）。`post` 仅用于证明恢复点不越过备份完成；恢复库存在 post 即失败。
- 演练结束清理源库 pre/post marker（`rpo-marker.sh cleanup`，按 token 精确 `DELETE ... WHERE action='RPO_MARKER' AND INSTR(detail_json, ...)`）；`--keep-markers` 可保留排查。失败时 `trap` 也会尝试清理。marker 只写 `common_audit`，不影响业务表/对账。

子命令：

```bash
# 手动
bash scripts/rpo-marker.sh write --phase pre --label manual            # stdout 输出 token
bash scripts/rpo-marker.sh verify --pre <t1> --post <t2> --compose-project bookfriend-platform
bash scripts/rpo-marker.sh cleanup --token <t1> --token <t2>
```

### 4.2 端到端演练

```bash
cd /root/workspace/bookfriend-platform
set -a; . /etc/bookfriend/backup.env; set +a
# 生产演练：强制 quiesce + 数据集标签；报告/TSV 写入 /var/backups/bookfriend/drill-reports
BOOKFRIEND_BACKUP_QUIESCE=1 bash scripts/backup-dr-drill.sh \
  --dataset-label production-small \
  --report-dir /var/backups/bookfriend/drill-reports
```

流程：pre marker → `backup.sh`（停写窗口，完成即恢复服务）→ post marker → 源库 marker 校验 → 定位本次备份 → `restore-drill.sh --rpo-pre/--rpo-post`（隔离恢复+应用冒烟+对账+RPO 校验+RTO）→ 清理源库 marker（并复核 absent）→ 生成：

- `drill-reports/backup-dr-drill-<stamp>.md`（RPO/RTO 报告，含实测表与关键验证项）
- `drill-reports/restore-drill-<stamp>.report`（明细）
- `drill-reports/rpo-rto-measurements.tsv`（追加一行，表头见 `scripts/lib/backup-lib.sh`；字段：`timestamp dataset backup_stamp consistency backup_size users books orders payments refunds manifests backup_duration_seconds quiesce_duration_seconds snapshot_duration_seconds rpo_upper_bound_seconds db_restore_ms volumes_restore_ms app_start_seconds rto_seconds drill_result report_file`）

常用选项：`--quiesce`/`--no-quiesce`、`--keep`、`--skip-app`、`--no-mockpay-recon`、`--keep-markers`、`--report-dir`。失败时仍写 `<...>.md`（FAILED/失败阶段）并清理 marker；备份失败时不会进入 restore-drill。

预期结果（生产小库）：`backup+restore drill OK`；`rpo_marker_pre=present`、`rpo_marker_post_in_restore=absent`；`rpo_upper_bound_seconds` 为 pre marker → 数据快照完成的秒数（预期个位数~十几秒）；`restore_rto_seconds` 为 DB 恢复+应用启动+冒烟+对账总耗时（小库预期 30–90s 量级，以实测为准）；`docker ps` 无遗留 `bf-restore-drill-*`；生产 3 个应用容器保持 healthy。

## 5. RPO/RTO 实测

### 5.1 定义

- **RPO**：本次以 marker 夹逼窗口的上界（`data_snapshot_completed − pre_marker_written`）表示；每日备份的实际 RPO 上界还包含备份间隔（`bookfriend_backup_last_rpo_seconds` = 距上次成功的间隔）。不把“小库 1.6s 恢复”当作生产 RTO。
- **RTO**：隔离恢复开始（DB restore 起点）→ 应用冒烟与最终对账完成；不含故障发现、决策、DNS/入口切换与人工确认。实际灾难恢复 RTO = 该值 + 发现/决策/操作时间。
- **备份时长**：`backup_duration_seconds`（整个脚本），`data_snapshot_duration_seconds`（dump+tar），停写窗口 `quiesce_duration_seconds`。
- **磁盘**：报告含备份目录 `du -sh`/bytes；`amplify-drill` 另记录生成文件数。

### 5.2 实测表（模板 + 待生产回填）

> 生产实测由 lead 执行后回填到 `.team/item7-deploy-record.md`；本表同时是 runbook 模板。`rpo-rto-measurements.tsv` 是脚本自动追加的机器可读版本。

| 日期/环境 | 数据集 | 备份大小 | users/books/orders/payments/refunds/manifests | 备份耗时(s) | 停写窗口(s) | RPO 上界(s) | DB 恢复(ms) | 应用启动(s) | RTO(s) | 结果 |
|---|---|---|---|---|---|---|---|---|---|---|
| 本机 Git Bash（fake Docker 单测，**非真实恢复**） | 单元测试 fixture | — | 3/2/3/2/1/2 | — | — | 15（构造） | 0（fake） | 0（fake） | 0（fake） | PASS（仅编排） |
| 本机 MySQL 8.0.44（**仅 SQL/数据验证**） | 10 万订单+10 万审计（无应用/无 Docker） | 本地 dump 6.34MB（gzip） | 1/0/100001/100000/0/0 | 本地 dump 8.0s（Windows 本地盘） | 0（离线注入） | NA | — | — | — | 23 项对账 0 不一致；注入 1 分钱后 `salesPayable` 与 `orderPaymentLedgerConsistency` 均检出 |
| 生产小库 `production-small` | `backup-dr-drill.sh` | 待测 | 待测 | 待测 | 待测 | 待测 | 待测 | 待测 | 待测 | **待 lead 实测** |
| 放大数据 `amplified-100k-orders` | `amplify-drill.sh` | 待测 | 待测 | 待测 | 0（离线） | NA | 待测 | 待测 | 待测 | **待 lead 实测** |

说明：本机单测的恢复/启动/RTO 是 fake docker/curl 编排值，不代表真实恢复性能；本机 MySQL 数字用于验证 SQL 正确性与量级（Windows 本地盘、8.0.44，非生产 4C8G 服务器与 8.4.13 容器）。生产实测必须真实执行 `restore-drill.sh`/`amplify-drill.sh`。

### 5.3 放大数据脚本 `scripts/amplify-drill.sh`

```bash
cd /root/workspace/bookfriend-platform
set -a; . /etc/bookfriend/backup.env; set +a
# 标准放大：10 万订单 + 10 万审计 + 1000 归档 + 1000 上传；随后自动跑 restore-drill（应用级默认开启）
bash scripts/amplify-drill.sh \
  --orders 100000 --audit-rows 100000 --archive-files 1000 --upload-files 1000 \
  --dataset-label amplified-100k-orders \
  --report-dir /var/backups/bookfriend/drill-reports
# 时间紧可只做数据层：加 --skip-app（RTO 不含应用启动/冒烟）
# 仅复核渲染 SQL（不启动 Docker）：bash scripts/amplify-drill.sh --print-sql --orders 100000
# 仅校验参数/种子备份：bash scripts/amplify-drill.sh --dry-run
```

流程：校验种子备份 → 启动隔离 MySQL（`bf-amplify-*`）恢复种子备份 → 注入放大数据（订单/明细/支付/PAYMENT 账本交易 + 2 条分录/审计/归档文件+manifest/上传文件）→ 校验 23 项核心对账 SQL 与归档 manifest → 以备份格式 `mysqldump | gzip` + `tar czf` 计时 → 写 `metadata.txt`（`consistency=offline-isolated`、`dataset=...`）+ `SHA256SUMS` → 调 `restore-drill.sh` 做真实隔离恢复/应用冒烟/RTO → 报告 `amplify-drill-<stamp>.md` + TSV 行。输出目录 `<backup-root>/amplified-<stamp>`（不匹配保留正则，不会被 `backup.sh` 清理）；演练后可 `rm -rf /var/backups/bookfriend/amplified-*` 回收空间。

放大数据设计（保持 23 项对账通过）：
- 每个合成订单：1 条 `ord_order_items` + 1 条 `SUCCEEDED` `pay_payments` + 1 条 `PAYMENT` `wlt_pay_txns` + `PAY_CLEARING(D)`/`SALES_PAYABLE(C)` 两条 `wlt_pay_entries`；不生成 credit lot/token 流水（避免与 `wlt_accounts` 不一致）。
- 合成支付 `channel_payment_no`/`external_txn_id` 为 NULL 且 `created_at=NOW()-180d`（早于 V27 迁移时间）：mockpay 通道对账将其归入 `legacyPaymentsIgnored`（informational），不会误报 `CHANNEL_PAYMENT_MISSING`；其余金额/状态/回调对账仍真实执行。
- 归档文件真实生成并计算 SHA-256，manifest 行与文件一一对应；`verify-archive-manifests` 在恢复后再次全量校验。
- 10 万订单下 `recon-checks.sql` 的 `orderPaymentLedgerConsistency` 已由相关子查询改写为集合（group by + hash join）查询；本机 100k 实测 4.7s（原相关子查询在 100k 下 >3 分钟未返回）。**Java `ReconService` 仍为原相关子查询**：生产小库（个位数订单）无影响；未来数据量增长需为该查询补 `(ref_type, ref_id)` 索引或同样改写，属于已记录边界。

### 5.4 本机验证证据（可复现）

```bash
# 1) 用本机 MySQL 8.0.44 从 V1–V29 迁移建库（临时库 bf_item7_local），验证 recon SQL 与放大 SQL：
#    - 空库：23 项检查 0/0
#    - 100 行放大：23 项 0 不一致
#    - 100k 订单 + 100k 审计：放大 SQL 46s；23 项 4.7s，0 不一致
#    - 注入 1 分钱差异：salesPayable 与 orderPaymentLedgerConsistency 均报 MISMATCH；恢复后 0
#    - 本地 mysqldump(8.0.44) 100k 数据：8.0s / gzip 6.34MB（仅本地量级参考）
```

> 上述为本地开发机 MySQL 8.0.44 的 SQL 正确性/量级验证；生产 MySQL 8.4.13 容器与 4C8G 的放大/小库实测由 lead 执行并回填。

## 6. 定时任务与失败通知

### 6.1 systemd（推荐）

```bash
cd /root/workspace/bookfriend-platform
# 安装单元 + env 模板 + metrics/logs 目录（幂等；不覆盖已有 env）
sudo bash scripts/install-backup-schedule.sh
# 按需编辑非密钥配置（不要写密码/token；生产密钥仍在仓库根 .env）：
sudo vi /etc/bookfriend/backup.env
# 确认 COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml、BOOKFRIEND_BACKUP_QUIESCE=1
# 可选：BOOKFRIEND_BACKUP_REMOTE=rclone:oss:bookfriend-backups 或 /mnt/offsite/bookfriend
# 校验定时表达式（systemd >= 235 支持时区后缀）：
systemd-analyze calendar '*-*-* 03:00:00 Asia/Shanghai'
systemd-analyze calendar 'Sun *-*-* 04:30:00 Asia/Shanghai'
systemctl list-timers 'bookfriend-*' --all --no-pager
```

- 单元：`bookfriend-backup.service` + `.timer`（每日 03:00）；`bookfriend-restore-drill.service` + `.timer`（周日 04:30）；均 `WorkingDirectory=<repo>`、`EnvironmentFile=/etc/bookfriend/backup.env`、`Type=oneshot`、失败即 unit 失败（`systemctl --failed` 可见）。
- 时区：timer 用 `Asia/Shanghai` 后缀；若节点 systemd < 235 不支持时区后缀，安装时改 `OnCalendar` 为宿主机时区（确认 `timedatectl` 为 Asia/Shanghai；UTC 节点改为 `19:00`/`20:30` 前一日/周日）。`Persistent=true` 保证停机错过会补跑。
- 恢复演练 timer 与备份错开 1.5h；演练期间不停止生产（隔离实例）。
- 验证：`systemctl start bookfriend-backup.service` → `journalctl -u bookfriend-backup -n 100 --no-pager`；`cat /var/backups/bookfriend/metrics/bookfriend_backup.prom`；`systemctl start bookfriend-restore-drill.service` → 报告/指标。
- 卸载：`sudo bash scripts/install-backup-schedule.sh --uninstall`（删单元/禁用 timer，保留 env 与备份）。

### 6.2 cron（备选）

```bash
sudo bash scripts/install-backup-schedule.sh --mode cron
# 写入 /etc/cron.d/bookfriend-backup（每日 03:00 备份、周日 04:30 演练；source /etc/bookfriend/backup.env）
cat /etc/cron.d/bookfriend-backup
# 卸载：sudo bash scripts/install-backup-schedule.sh --mode cron --uninstall
```

cron 模式用 `set -a; . /etc/bookfriend/backup.env; set +a`，含空格的值需加引号；`COMPOSE_FILE` 等会导出给 compose。与 systemd 二选一，避免同一时刻重复备份（互斥锁会阻止并发，但会多一次失败日志/告警）。

### 6.3 失败通知链路与验证

- 主链路：`backup.sh` 失败 → `bookfriend_backup_last_status 0`（保留上次成功时间）→ Prometheus 规则（`BackupFailed`/`BackupStale`，第 6 项）→ Alertmanager → webhook/SMTP。恢复演练失败 → `bookfriend_restore_drill_last_status 0`（可选规则，建议 8 天过期）。
- 本地证据：`/var/backups/bookfriend/logs/backup.log`、`logs/restore-drill.log`、`logs/backup-dr-drill.log`、`logs/amplify-drill.log`；systemd `journalctl -u bookfriend-backup` / `-u bookfriend-restore-drill`。
- 兜底：`BOOKFRIEND_BACKUP_NOTIFY_CMD`（仅备份失败触发；不是主链路）。
- 生产验证建议：用第 6 项 alerting 的本地 webhook sink 或人工查询 Prometheus `ALERTS{alertname=~"Backup.*"}` 确认规则加载；不要为了制造失败而破坏生产备份——失败路径已由本地 `test_backup.sh`（dump 失败/重启失败）、`test_restore_drill.sh`、`test_backup_dr_drill.sh` 覆盖。若确需生产告警演练，可在维护窗口由 lead 与 alerting 协同（例如把 `bookfriend_backup_last_status` 临时置 0 的 textfile 测试文件？注意会触发真实外发）。

### 6.4 生产环境变量与 compose 保留段

- `/etc/bookfriend/backup.env`（`deploy/backup.env.example`）：`COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml`、`BOOKFRIEND_BACKUP_QUIESCE=1`、`BOOKFRIEND_BACKUP_METRICS_DIR=/var/backups/bookfriend/metrics`、`BOOKFRIEND_BACKUP_KEEP=7`，可选 `BOOKFRIEND_BACKUP_REMOTE`/`REMOTE_KEEP`、`BOOKFRIEND_DRILL_*`；**不含密钥**。
- 仓库根 `.env`：保持现有 prod 密钥（compose 自动加载）；cron/systemd `WorkingDirectory` 必须是仓库根。
- `docker-compose.yml`：保留第 7 项 `node-exporter` 的 `--collector.textfile.directory=/var/lib/node_exporter/textfile_collector` 与 `/var/backups/bookfriend/metrics:/var/lib/node_exporter/textfile_collector:ro`；与第 6 项 `alertmanager`/webhook sink 段落合并时两者都保留。生产需在 `monitoring` profile 下运行 node-exporter（现有部署已运行）。

## 7. 生产执行清单（lead）

> 前提：本分支合并 main、main CI 绿、服务器 `git pull --ff-only` 到合并提交；确认 `.env` 完整、`docker compose images` 有 `bookfriend-platform-commerce-core:latest` 与 `bookfriend-platform-mock-payment:latest`；`curl`、`openssl`、`sha256sum` 可用；40G 磁盘余量 ≥ 5G（放大演练建议 ≥ 8G）。以下命令均为**生产执行**；第 3 项部署并行时请避开窗口。

资源预检（4C8G 上隔离演练会与生产并存，务必先看内存/磁盘）：

```bash
free -m                    # 建议 available >= 2500MB 再跑完整应用级演练
df -h /var/backups /var/lib/docker
docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}\t{{.CPUPerc}}' | head -20
```

若可用内存 < 2.5G：先用 `restore-drill.sh --skip-app`（只起隔离 MySQL，约几百 MB）测数据层，或 `BOOKFRIEND_DRILL_MOCKPAY=0` 不启动隔离 mockpay（会跳过 recon run，冒烟仍测用户/目录/上传/既有数据/管理端只读）；也可在低峰/维护窗口重跑完整应用级演练。不要为演练停止生产服务或修改生产数据。

### 7.1 首次部署与定时安装

```bash
cd /root/workspace/bookfriend-platform
git pull --ff-only
git status --short
bash scripts/install-backup-schedule.sh
sudo vi /etc/bookfriend/backup.env   # 确认 COMPOSE_FILE + QUIESCE=1；按需配置 REMOTE
systemd-analyze calendar '*-*-* 03:00:00 Asia/Shanghai'
systemctl list-timers 'bookfriend-*' --all --no-pager
ls -ld /var/backups/bookfriend /var/backups/bookfriend/metrics
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile monitoring ps node-exporter
```

预期：4 个单元 + env 就绪；`metrics` 755；timer 处于 active (waiting)；node-exporter 运行。

### 7.2 手工 quiesce 备份（验证停写/恢复与指标）

```bash
cd /root/workspace/bookfriend-platform
set -a; . /etc/bookfriend/backup.env; set +a
BOOKFRIEND_BACKUP_QUIESCE=1 bash scripts/backup.sh
```

预期输出/结果：

- 日志出现 `stopping writer services: quota-gateway mock-payment commerce-core` → `writer services stopped; quiesce window started` → `dumping foundation database` → `volume archived: ...` → `writer services restarted; quiesce window duration_seconds=N` → `backup published: ...` → `backup ok: ... consistency=quiesced ...`；
- `BACKUP FAILED` 不出现；退出码 0；
- 新备份目录 `ls -dt /var/backups/bookfriend/20* | head -1`：`sha256sum -c SHA256SUMS` 通过；`metadata.txt` 中 `consistency=quiesced`、`quiesce_restore_status=restored`、`quiesce_services_stopped=quota-gateway mock-payment commerce-core`、`quiesce_started/completed` 非 `-`、`quiesce_duration_seconds` 合理（预期秒级）；
- 服务恢复核对（**必须**）：
  ```bash
  docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps ps
  docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps ps -q --status running quota-gateway mock-payment commerce-core
  curl -fsS http://127.0.0.1:8080/actuator/health/readiness
  EXPECT_UPSTREAM=404 bash scripts/compose-smoke.sh   # 可选，会新增 smoke 用户/书（既往部署亦如此）
  ```
  预期：3 个应用容器 running/healthy；readiness `UP`；gateway 8080 正常。
- 指标：`cat /var/backups/bookfriend/metrics/bookfriend_backup.prom` → `last_status 1`、`last_consistency_quiesced 1`、`last_success_timestamp_seconds` 为当前时间、`last_duration_seconds` 合理；
- 日志确认停写顺序与恢复顺序（`logs/backup.log`）。

### 7.3 RPO/RTO 端到端演练（`production-small`）

```bash
cd /root/workspace/bookfriend-platform
set -a; . /etc/bookfriend/backup.env; set +a
BOOKFRIEND_BACKUP_QUIESCE=1 bash scripts/backup-dr-drill.sh \
  --dataset-label production-small \
  --report-dir /var/backups/bookfriend/drill-reports
```

预期（约 1–3 分钟，其中停写仅备份窗口秒级）：

- 控制台出现 `backup+restore drill OK: backup=...`、`report=.../backup-dr-drill-<stamp>.md`、`restore_drill_report=...`、`measurements=...`；
- `rpo-rto-measurements.tsv` 新增一行 `production-small`，`drill_result=PASS`，`rpo_upper_bound_seconds` 为数字（预期个位数~十几秒），`rto_seconds` 为数字（小库预期 30–90s 量级，以实测为准），`db_orders` 等与生产当前接近（若期间有新写入，`prod_reference_match=0` 仅信息提示）；
- restore 报告 `drill_status=OK`、`rpo_marker_pre=present`、`rpo_marker_post_in_restore=absent`、`archive_manifest_verification=ok`（或 `ok-with-orphans`：孤儿文件仅警告，需记录数量）、`recon_sql_ok=1`、`recon_latest=OK`、`mockpay_recon_latest=OK`、`smoke_ok=1`、`smoke_existing_order_get=ok`、`smoke_existing_payment_get=ok`、`smoke_admin_ops_summary=ok`、`smoke_mockpay_recon_run=OK`、`recon_latest_final=OK`；
- 清理核对：`docker ps -a | grep bf-restore-drill` 无输出；`docker volume ls | grep bf-restore-drill` 无输出；`docker network ls | grep bf-restore-drill` 无输出；生产 3 个应用容器仍 running/healthy；`common_audit` 中 `action='RPO_MARKER'` 应为 0（`--keep-markers` 时除外）：
  ```bash
  docker compose -f docker-compose.yml -f docker-compose.prod.yml exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation -e "SELECT COUNT(*) FROM common_audit WHERE action = '\''RPO_MARKER'\'';"'
  ```
- 若失败：保留 `logs/restore-drill.log`、`logs/backup-dr-drill.log`、报告文件；按 `failed_stage` 排查。`--keep` 仅用于排查（记得清理）。

### 7.4 放大数据实测（建议）

```bash
cd /root/workspace/bookfriend-platform
set -a; . /etc/bookfriend/backup.env; set +a
df -h /var/backups /var/lib/docker
bash scripts/amplify-drill.sh \
  --orders 100000 --audit-rows 100000 --archive-files 1000 --upload-files 1000 \
  --dataset-label amplified-100k-orders \
  --report-dir /var/backups/bookfriend/drill-reports
```

预期：

- 耗时：种子恢复 + 数据注入（生产 4C8G 估计 30–120s；本机 8 核 Windows MySQL 8.0.44 为 46s）+ 放大 dump/tar + restore-drill（应用启动 + 冒烟 + mockpay recon 加载 10 万支付可能多几十秒）；总时长以实测为准，建议预留 10 分钟；
- 磁盘：放大 MySQL 容器卷约数百 MB，输出目录约几十 MB（本机 100k/100k dump gzip 6.34MB），演练后 `rm -rf /var/backups/bookfriend/amplified-*` 可回收；
- 结果：`amplify-drill-<stamp>.md` PASS；`rpo-rto-measurements.tsv` 新增 `amplified-100k-orders` 行（`rpo_upper_bound_seconds=NA`、`rto_seconds` 为实测）；`recon_sql_ok=1`、`archive_manifest_verification=ok`；应用冒烟默认开启（`smoke_ok=1`）；如只想测数据层可加 `--skip-app`（RTO 不含应用）。
- 如 mockpay recon run 在放大数据上超时/失败：先确认失败检查项（报告只显示 status，可查容器日志或 `mockpay_recon_reports`）；若为通道响应超时可用 `--no-mockpay-recon` 重跑并在记录中说明边界；不要修改生产数据去“通过”对账。

### 7.5 定时首次触发验证（替代手工）

```bash
systemctl start bookfriend-backup.service
systemctl status bookfriend-backup.service --no-pager
journalctl -u bookfriend-backup -n 120 --no-pager
systemctl start bookfriend-restore-drill.service     # 会完整跑隔离恢复+应用冒烟（约 1–2 分钟）
journalctl -u bookfriend-restore-drill -n 120 --no-pager
```
预期 unit `Active: inactive (dead)` 且 `Result=success`；日志/报告/指标同 7.2–7.3；`systemctl --failed` 无 bookfriend 单元。若单元失败：`journalctl -u ...` + `logs/*.log` + 报告 `failed_stage`。

### 7.6 清理/回滚

- 回退定时：`sudo bash scripts/install-backup-schedule.sh --uninstall`（保留 env/备份）。
- 回退代码：`git revert`/回退到上一提交；本项无 Flyway 迁移、无业务数据变更（除备份/演练 marker 已清理与文档/脚本），无需回滚 DB。
- 成功备份保留按 `BOOKFRIEND_BACKUP_KEEP=7` 自动轮转；生产当前已有 `20261217-000557` 等历史备份。
- 记录：把 7.2–7.5 的真实输出/耗时/磁盘/报告路径写入 `.team/item7-deploy-record.md`（由 lead 写），包括 `rpo-rto-measurements.tsv` 内容与 `rpo-rto` 报告路径。

### 7.7 灾难恢复（仅在真实数据事故时）

按 §3.4 执行：先验备份 SHA → 停三个写入服务 → `restore.sh <backup>` → 启动服务 → readiness/对账/smoke → 记录。生产停写与数据回滚属于高风险操作，必须由 lead 确认维护窗口后执行；演练本身不会触发。

## 8. 测试与 CI

本地/CI 可运行的不依赖 Docker 测试（fake docker / fake curl / fake flock）：

```bash
bash tests/backup/run.sh                 # 全部
bash tests/backup/run.sh test_backup     # 子集（按文件名匹配）
```

测试文件：

- `test_backup.sh`：quiesce 停写/恢复顺序与 trap 失败恢复、online-best-effort、snapshot hook、overlay `-f`、锁、元数据/SHA、保留、异地本地模式（含校验/保留/边界拒绝）、缺失卷、失败指标/通知/人工恢复命令。
- `test_verify_archive_manifests.sh`：全匹配/孤儿 WARN/缺失失败/哈希失败/非法路径/mysql 模式/空 archive。
- `test_recon_sql_check.sh`：23 项全过、任一不一致、漏项、非数字、容器模式。
- `test_rpo_marker.sh`：写入/校验/期望 absent/清理/参数校验/未知 token。
- `test_app_smoke.sh`：用户/既有数据/管理端路径、JWT sub 与角色校验、失败注入、跳过逻辑、最新对账状态。
- `test_restore_drill.sh`：完整 happy path（DB/卷/manifest/RPO/对账 SQL/应用冒烟/清理/指标）、`--keep`、SHA 缺失、manifest 缺失/哈希不一致、RPO pre 缺失/post 存在、对账 SQL 不一致、镜像缺失、JWT 不匹配、`--skip-app`、恢复失败清理。
- `test_backup_dr_drill.sh`：端到端 marker 语义（pre 在恢复库/post 不在/源库清理）、报告/TSV、`--keep-markers`、备份失败/恢复失败路径。
- `test_install_schedule.sh`：systemd/cron 渲染、env 模板不覆盖、metrics 目录、compose textfile 契约、卸载、非法 repo。

CI 接入：本分支已在 `.github/workflows/java-ci.yml` 的 `Prometheus rule tests` 之后加入一个 step（最小改动；合并时 alerting 会把前一步替换为 `Alerting config checks (promtool + amtool)`，保留两个 step 即可）：

```yaml
      - name: Backup/DR script tests
        run: bash tests/backup/run.sh
```

本地真实结果（2026-12-17 03:00–03:06，Git Bash）：`bash tests/backup/run.sh` → `passed=8 failed=0`，全套约 9 分钟（MSYS 进程 fork 慢；Linux CI 预计 30–60s）。各测试文件覆盖见上；`test_rpo_marker` 的 stderr 日志已重定向，CI 输出保持干净。

本地/CI 环境差异：Git Bash/MSYS 下进程 fork 慢，`test_backup` 约 2 分钟、`test_restore_drill` 约 2–3 分钟；Linux CI 预计整套 30–60s。本机验证结果与 CI run 记录见 `.team/item7-design.md` 与最终回报。

## 9. 文件清单

| 文件 | 用途 |
|---|---|
| `scripts/backup.sh` | 一致性备份主脚本（quiesce/snapshot/remote/metrics） |
| `scripts/lib/backup-lib.sh` | 公共函数（日志/时间/指标/JWT 签发/查询/TSV 追加） |
| `scripts/verify-archive-manifests.sh` | 归档 manifest 全量校验 + 孤儿报告 |
| `scripts/recon-sql-check.sh` + `scripts/recon-checks.sql` | 23 项核心对账只读 SQL 检查 |
| `scripts/rpo-marker.sh` | pre/post RPO marker 写/验/清理 |
| `scripts/restore-drill-app-smoke.sh` | 应用级冒烟（隔离实例） |
| `scripts/restore-drill.sh` | 隔离恢复演练主脚本 |
| `scripts/backup-dr-drill.sh` | marker+备份+恢复演练端到端编排与 RPO/RTO 报告 |
| `scripts/amplify-drill.sh` + `scripts/amplify-drill-data.sql` | 10 万订单/审计/归档放大实测 |
| `scripts/install-backup-schedule.sh` | systemd/cron 安装/卸载 |
| `deploy/systemd/*`、`deploy/cron/bookfriend-backup`、`deploy/backup.env.example` | 定时模板与非密钥 env 模板 |
| `tests/backup/*` | 不依赖 Docker 的自动化测试（fake docker/curl/flock） |
| `docs/backup-dr-runbook.md` | 本手册 |
| `.team/item7-design.md`、`.team/item7-deploy-record.md` | 设计/面试素材草稿；生产演练记录（lead 写） |
