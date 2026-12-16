# 告警、Alertmanager 与外部通知运维手册

> 对应 `docs/java-line-closure-plan.md` 第 6 项、`docs/java-line-solo-plan.md` Bus 4。覆盖 Alertmanager 服务、Prometheus 告警规则、webhook/SMTP 配置、静默与抑制、值班处理入口、演练步骤、真实外发边界。
> 配套文件：`monitoring/alertmanager.yml`（模板 + 本地默认值）、`monitoring/render-alertmanager-config.sh`、`monitoring/alertmanager-entrypoint.sh`、`monitoring/alert-sink.py`、`monitoring/prometheus*.yml`、`monitoring/alerts*.yml`、`scripts/alert-drill.sh`、`scripts/alert-drill-check.py`、`scripts/check-alerting.sh`。
> 生产部署/演练由负责人在服务器执行，结果记录到 `.team/item6-deploy-record.md`；设计与面试素材见 `.team/item6-design.md`。

## 1. 结论与边界（先看这里）

- **已实现**：Alertmanager 容器（仅 `127.0.0.1:9093`，`monitoring` profile）；Prometheus `alerting.alertmanagers -> alertmanager:9093`；告警规则补齐到 **24 条**（新增 `QuotaUnbilledUsers`、`BackupFailed`、`BackupStale`）；webhook 必填 / SMTP 可选的配置渲染与启动自检；隔离 `alert-drill` profile + `scripts/alert-drill.sh` 端到端演练；`promtool`/`amtool` 校验与 CI。
- **真实外发边界**：仓库与 Compose **不写任何真实 webhook URL、邮箱或 SMTP 密码**；当前生产 `.env` 未配置 webhook/SMTP，Alertmanager 以 **UI-only + 启动 WARN** 模式运行（需显式 `BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1`，见 §3.3），告警可在 Alertmanager UI / Prometheus `/alerts` 查看但不外发；真实值班外发只保留配置位（§3.2）。
- **已验证**：Prometheus 规则单测（`promtool test rules`）、配置校验（`promtool check config`）、Alertmanager 配置渲染 + `amtool check-config` 7 种组合、本地真实 Prometheus 2.55.1 + Alertmanager 0.27.0 + webhook sink 端到端演练（本地 Windows，无 Docker）。
- **未验证/未做**：真实第三方 webhook/SMTP 投递（需用户提供接收端后在生产验证一次）；Alertmanager 集群/高可用（单实例，符合 4C8G 约束）；短信/电话/值班轮转平台；Alertmanager 自身 metrics 抓取（当前不新增 scrape target）；备份恢复演练过期告警（第 7 项可选，见 §9）。
- **单机边界**：Alertmanager 与 Prometheus、业务同机（4C8G）；机器整体宕机时无法外发，属已知取舍。

## 2. 组件、端口与文件

| 组件 | Compose 服务 | Profile | 监听 | 说明 |
|---|---|---|---|---|
| Prometheus | `prometheus` | `monitoring` | `127.0.0.1:9090` | `monitoring/prometheus.yml`；每 15s 评估 `alerts.yml`；`alerting.alertmanagers -> alertmanager:9093` |
| Alertmanager | `alertmanager` | `monitoring` | `127.0.0.1:9093` | `prom/alertmanager:v0.27.0`（busybox 基础）；`./monitoring` 挂载 `/etc/alertmanager:ro`；数据卷 `alertmanager-data`（silences/nflog） |
| node-exporter | `node-exporter` | `monitoring` | `127.0.0.1:9100` | 第 7 项增加 textfile collector 暴露备份指标（§9） |
| 演练 webhook sink + 指标源 | `alert-sink` | `alert-drill` | `127.0.0.1:19099` | `monitoring/alert-sink.py`，仅演练；同时提供 `/alerts`、`/metrics`、`/inject`、`/events` |
| 演练 Prometheus | `prometheus-drill` | `alert-drill` | `127.0.0.1:19090` | `monitoring/prometheus-drill.yml`，只抓 `alert-sink`，复用真实 `alerts.yml` |
| 演练 Alertmanager | `alertmanager-drill` | `alert-drill` | `127.0.0.1:19093` | 隔离实例，webhook 固定指向 `alert-sink`；不接触生产 Alertmanager/真实接收端 |

关键文件：

| 文件 | 作用 |
|---|---|
| `monitoring/alertmanager.yml` | 路由/抑制/接收端模板 + 本地默认值（raw 文件本身是合法配置：webhook 指向 `alert-sink:9099`；CI 直接 `amtool check-config`） |
| `monitoring/render-alertmanager-config.sh` | 按环境变量渲染配置：webhook/SMTP/无接收端裁剪、`amtool` 前自检、不留占位符、输出 `chmod 600`、不打印密钥 |
| `monitoring/alertmanager-entrypoint.sh` | 容器入口：渲染 → `amtool check-config` → `exec /bin/alertmanager --config.file=/tmp/bookfriend-alertmanager.yml ...` |
| `monitoring/prometheus.yml` | 生产 Prometheus：`rule_files` + `alerting.alertmanagers` + 既有 5 个 scrape job |
| `monitoring/prometheus-drill.yml` | 演练专用 Prometheus（5s 评估/抓取，只抓 `alert-sink:9099`） |
| `monitoring/alerts.yml` / `alerts.test.yml` | 24 条告警规则 / `promtool test rules` 单测（含新增 3 条） |
| `scripts/alert-drill.sh` | 演练编排：`compose`（隔离 profile）或 `local`（本机二进制，无 Docker） |
| `scripts/alert-drill-check.py` | 演练校验器：注入指标、等待 firing/resolved webhook、校验 payload、核对 Prometheus/Alertmanager 状态、计算延迟、写证据 JSON |
| `scripts/check-alerting.sh` | 本地/CI 静态校验：脚本语法、promtool、amtool、渲染正/负向、演练参数、Compose 结构 |
| `.github/workflows/java-ci.yml` | CI：原「Prometheus rule tests」步骤替换为 `bash scripts/check-alerting.sh`（`ALERTING_TOOL_MODE=docker`） |

## 3. 配置：webhook 与邮件

### 3.1 环境变量

| 变量 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `BOOKFRIEND_ALERT_ENV` | 否 | `local` | prod overlay 固定为 `prod`；`prod` 启用“无接收端默认失败”校验 |
| `BOOKFRIEND_ALERT_WEBHOOK_URL` | prod 配置外发时必填（webhook 或 SMTP 至少其一） | 空；`local`/`drill` 默认 `http://alert-sink:9099/alerts` | 必须 `http://` 或 `https://`，≤2048 字符；不写仓库；可含 token，仅渲染进容器内 `/tmp/bookfriend-alertmanager.yml`（600） |
| `BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER` | 否 | `0` | 仅 prod 显式 `=1` 才允许无接收端降级（UI-only + WARN）；否则 prod 无 webhook/SMTP 启动失败（exit 2） |
| `BOOKFRIEND_ALERT_SMTP_HOST` | 配 SMTP 时必填 | 空 | SMTP 主机名/IP，不含端口与协议 |
| `BOOKFRIEND_ALERT_SMTP_PORT` | 否 | `587` | 数字端口 |
| `BOOKFRIEND_ALERT_SMTP_FROM` | 配 SMTP 时必填 | 空 | 发件地址 |
| `BOOKFRIEND_ALERT_SMTP_TO` | 配 SMTP 时必填 | 空 | 收件地址，逗号分隔（不要空格） |
| `BOOKFRIEND_ALERT_SMTP_USERNAME` / `PASSWORD` | 可选，必须成对 | 空 | 不需要认证的中继（如本机 25 端口）可都不设；密码可含 `&`、`'` 等，渲染时按 YAML 单引号转义 |
| `BOOKFRIEND_ALERT_SMTP_REQUIRE_TLS` | 否 | `true` | `true`=STARTTLS（默认）；`false`=不要求 TLS（仅可信内网/本机中继） |

Compose 已在 `alertmanager` 服务中透传上述变量（默认值见 `docker-compose.yml`；`docker-compose.prod.yml` 固定 `BOOKFRIEND_ALERT_ENV=prod` 并透传 webhook 与 `ALLOW_NO_RECEIVER`）。

### 3.2 接收端组合与行为

| 配置 | 渲染结果 | 路由行为 |
|---|---|---|
| webhook 已配 | webhook 接收端 + 全部 severity 子路由（critical/warning/其它） | 所有告警发 webhook；`send_resolved: true` |
| webhook + SMTP | 两个接收端 | critical 额外发邮件；warning 额外发邮件；webhook 不丢（`continue: true`） |
| 仅 SMTP（无 webhook） | 仅 email 接收端 + critical/warning 邮件路由 | critical/warning 发邮件；其它 severity 落兜底接收端（仅 UI） |
| 都未配 + local/drill | 默认 webhook→本地演练 sink `http://alert-sink:9099/alerts` | 仅演练/本地 Compose；不对外 |
| 都未配 + prod + `ALLOW_NO_RECEIVER=0`（默认） | **不启动**（exit 2） | 必填校验：日志明确提示 `BOOKFRIEND_ALERT_WEBHOOK_URL is required in prod ...` |
| 都未配 + prod + `ALLOW_NO_RECEIVER=1` | 仅兜底接收端（无外发配置） | 启动成功但打印多行 WARN；告警仅在 UI/API 可见（UI-only） |

路由/分组（`monitoring/alertmanager.yml`）：

- `group_by: ['alertname', 'severity']`；critical：`group_wait 5s`、`group_interval 30s`、`repeat_interval 1h`；warning：`group_wait 15s`、`group_interval 2m`、`repeat_interval 4h`；`resolve_timeout: 5m`。
- `inhibit_rules`：① `ServiceDown` 抑制同一 `job` 的 warning/critical 告警（避免目标宕机时刷屏）；② 同一 `alertname` 同时存在 critical 与 warning 时只发 critical。
- webhook 侧收到 `events[]` 中同时含 firing 与 resolved；`resolved` 通知延迟受 `group_interval` 影响（本地实测约 25s，见 §7）。

渲染与启动自检：

- 容器入口 `/etc/alertmanager/alertmanager-entrypoint.sh`：`render-alertmanager-config.sh` → `/bin/amtool check-config /tmp/bookfriend-alertmanager.yml` → `exec /bin/alertmanager --config.file=... --storage.path=/alertmanager --web.listen-address=:9093 --cluster.listen-address=`（单实例，禁用 gossip 集群监听）。
- 渲染脚本自检：URL 必须 http(s)、无空格/换行；SMTP 配置完整性；无残留模板标记/占位符；输出原子写入并 `chmod 600`；**日志不输出 URL/SMTP 账号密码**。
- 渲染失败或 `amtool` 失败 → 容器退出非 0，日志有 `[alertmanager-config] ERROR` / `[alertmanager-entrypoint] ERROR`。

### 3.3 配置真实 webhook / 邮件

在服务器 `/root/workspace/bookfriend-platform/.env` 增加（**不要提交到仓库**；参考 `.env.example` 若无对应项直接追加）：

```dotenv
# 真实告警接收端（webhook 必填其一；SMTP 可选）
BOOKFRIEND_ALERT_WEBHOOK_URL=https://<真实接收端地址>
# 可选：邮件通知
BOOKFRIEND_ALERT_SMTP_HOST=smtp.example.com
BOOKFRIEND_ALERT_SMTP_PORT=587
BOOKFRIEND_ALERT_SMTP_FROM=alertmanager@example.com
BOOKFRIEND_ALERT_SMTP_TO=oncall@example.com
BOOKFRIEND_ALERT_SMTP_USERNAME=alertmanager@example.com
BOOKFRIEND_ALERT_SMTP_PASSWORD=<从密钥管理/人工注入，不入库>
# 配好真实接收端后，移除 ALLOW_NO_RECEIVER；保持默认 0 即强制外发通道必填
```

然后重建/启动 Alertmanager 并查看渲染日志：

```bash
cd /root/workspace/bookfriend-platform
compose=(docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile monitoring)
"${compose[@]}" up -d alertmanager
"${compose[@]}" logs --tail=60 alertmanager
# 期望看到：
# [alertmanager-config] rendered mode=webhook webhook_source=env smtp=configured output=/tmp/bookfriend-alertmanager.yml
# Checking '/tmp/bookfriend-alertmanager.yml'  SUCCESS
# [alertmanager-entrypoint] ... (Alertmanager 启动日志)
```

> 真实外发前建议先做一次受控验证：临时把 `BOOKFRIEND_ALERT_WEBHOOK_URL` 指向一个可观察的测试接收端，或配置后在生产用 `amtool` 手工发一条告警（`amtool alert add ...`），确认接收端收到、再切回正式地址。仓库默认不代发测试告警。

### 3.4 当前无外发通道时的生产启动（UI-only，显式降级）

当前生产 `.env` 无 webhook/SMTP。二选一：

```bash
cd /root/workspace/bookfriend-platform
# 方式 A（推荐，重启后仍生效）：显式写入 .env
grep -q '^BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=' .env || echo 'BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1' >> .env
compose=(docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile monitoring)
"${compose[@]}" up -d alertmanager

# 方式 B：仅本次命令前缀（不落 .env；重启容器时需重新带）
BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1 "${compose[@]}" up -d alertmanager
```

期望日志（明确告警、不静默）：

```text
[alertmanager-config] rendered mode=ui-only webhook_source=none smtp=off output=/tmp/bookfriend-alertmanager.yml
[alertmanager-config] WARN: no external notification receiver configured (webhook and SMTP both unset)
[alertmanager-config] WARN: alerts will only be visible in Alertmanager UI/API; no webhook/email delivery will happen
[alertmanager-config] WARN: set BOOKFRIEND_ALERT_WEBHOOK_URL (recommended) or BOOKFRIEND_ALERT_SMTP_* to enable external notifications
[alertmanager-config] WARN: BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1 is active; startup succeeded in degraded UI-only mode
```

此时：

- 告警在 Alertmanager UI（`127.0.0.1:9093`，需 SSH 隧道）与 Prometheus `/alerts` 可见，但**不发出任何外部通知**；
- 不要长期停留该模式；配置真实 webhook 后**删除或改为 0**，否则必填校验不会生效；
- 启动失败（未配接收端且未显式降级）是预期行为，日志会提示 `BOOKFRIEND_ALERT_WEBHOOK_URL is required in prod ...`。

## 4. 告警规则与处置入口

规则总数 **24**（`monitoring/alerts.yml`，单一 group `bookfriend-platform`）。`for` 为持续时间；所有规则均带 `severity`（`critical`/`warning`）。处置入口与详细步骤见对应 runbook：

| 告警 | 触发（简） | for | severity | 处置入口 |
|---|---|---|---|---|
| `ServiceDown` | `up == 0` | 1m | critical | `docker compose ps`、目标容器/健康检查/网络；`ServiceDown` 会抑制同 `job` 其它告警 |
| `HostDiskSpaceLow` | 根分区可用 <15% | 5m | warning | `df -h`、清理旧备份/镜像/日志；见 §9 备份保留 |
| `HostDiskWillFillIn4Hours` | 预测 4h 内写满 | 10m | critical | 同上，立即处理 |
| `OutboxDeadEvents` | `bookfriend_outbox_dead > 0` | 2m | warning | 查 `common_outbox` DEAD；`scripts/replay_outbox.sh <id>`；`GET /commerce/admin/ops/summary` |
| `ReconciliationMismatch` | `bookfriend_recon_ok == 0` | 5m | critical | 查 `recon_reports` 最新 `diff_json`；`scripts/audit-legacy-refund-claw.sql`；修复后等下一次 02:00 日对账或按对账修复流程验证 |
| `ReconciliationMismatchRecent` | 24h 内出现 MISMATCH | 5m | critical | 同上 |
| `ReconciliationStale` | 无 OK 对账超过 25h | 10m | warning | 检查核心日志中 `ReconService` 日任务（默认 `0 0 2 * * *`）与 DB 可用性 |
| `PaymentCallbackFailures` | 10m 内 `payment_callback_failed_total` 突增 | 2m | warning | 见 `docs/mockpay-channel-runbook.md` §4.1/§4.4 |
| `FlashSaleRedisDegraded` | 10m 内秒杀 Redis 降级 >10 | 2m | warning | 见 `docs/redis-resilience-runbook.md` |
| `RedisCircuitOpen` | `redis_resilience_state > 0` | 1m | warning | 见 `docs/redis-resilience-runbook.md`（按 `component`） |
| `RedisSlowDegraded` | 10m 内 slow 降级 | 1m | warning | 见 `docs/redis-resilience-runbook.md` |
| `DLTMessagesGrowing` | 10m 内 `mq_dlt_total` 增长 | 1m | warning | 查 DLT；`scripts/replay_dlt.sh <topic>` |
| `QuotaUnbilledGrowing` | 10m 内新记入 unbilled | 2m | critical | 见 `docs/quota-credit-runbook.md` §3/§4；管理端未结清总览与还款/核销 |
| `QuotaExpiredUnreported` | 过期/释放预留 10m 内无 usage | 5m | warning | 见 `docs/quota-credit-runbook.md`、`docs/java-line-closure-plan.md` 第 4 项；检查 Python 续期/零用量上报，不得绕过守卫 |
| `QuotaUnbilledAged` | 最早未结清账龄 >24h | 10m | warning | 见 `docs/quota-credit-runbook.md` §4：`GET /commerce/admin/quota/unbilled`、催收/还款/核销 |
| `QuotaCreditLimitRejected` | 10m 内出现授信拒绝 | 1m | warning | 见 `docs/quota-credit-runbook.md` §1/§4：核对用户授信与欠款，按需 `PUT /commerce/admin/quota/credit-limits/{userId}` |
| `PaymentCallbackInboxDead` | DEAD 回调 >0 或 10m 内新增 | 1m | critical | 见 `docs/mockpay-channel-runbook.md` §4.1：`GET /commerce/admin/payments/callbacks?status=DEAD` → `POST .../{id}/replay` |
| `PaymentCallbackInboxBacklog` | 最老待处理回调 >5m | 5m | warning | 见 `docs/mockpay-channel-runbook.md` §4.1：查 worker/DB，不要直接改表 |
| `RefundUnknownAged` | 退款 UNKNOWN 超过阈值 | 2m | critical | 见 `docs/mockpay-channel-runbook.md` §4.2：等 `RefundChannelQueryWorker` 收口，禁止手改 SUCCEEDED |
| `MockPayReconMismatch` | 最新渠道对账 mismatch >0（含支付/退款/回调差异） | 1m | critical | 见 `docs/mockpay-channel-runbook.md` §4.3：`POST /commerce/admin/payments/mockpay-recon/run`、`GET .../latest`、`scripts/audit-mockpay-recon.sql` |
| `PaymentChannelDegraded` | 渠道 UNKNOWN >3 或熔断打开 | 2m | critical | 见 `docs/mockpay-channel-runbook.md` §4.4：等 sync job 或 `POST /commerce/admin/payments/{paymentNo}/sync` |
| `QuotaUnbilledUsers`（新增） | `quota_unbilled_users > 0` | 5m | warning | 见 `docs/quota-credit-runbook.md` §4：未结清用户总览/还款/核销；与 `QuotaUnbilledGrowing`/`QuotaUnbilledAged` 互补（用户数/账龄维度） |
| `BackupFailed`（新增） | `bookfriend_backup_last_status == 0` | 2m | critical | 见 §9：`/var/backups/bookfriend/logs/backup.log`；修复后重跑 `bash scripts/backup.sh` 并校验 `SHA256SUMS` |
| `BackupStale`（新增） | 最近成功备份 >25h 或从未成功（时间戳 0） | 10m | critical | 见 §9：检查 cron/systemd timer、备份指标文件、备份目录；`bash scripts/restore-drill.sh` 验证可恢复 |

说明：

- 你收到的 webhook/邮件应包含 `alertname`、`severity`、`summary`（新增规则另含 `description` 与 runbook 提示）；`generatorURL` 可跳回 Prometheus 规则图。
- `MockPayReconMismatch` 已覆盖退款侧渠道对账差异（`refundMissingCore`、`refundStateMismatch` 等），与 `RefundUnknownAged` 一起覆盖“退款 UNKNOWN/渠道对账 mismatch”。
- 未接入真实值班平台时，“值班处理入口”= 本 runbook + 对应专题 runbook + Prometheus/Alertmanager UI + 服务器日志/只读 SQL；工单/电话升级流程待真实接收端接入后补充。

## 5. 静默、抑制与停用

### 5.1 临时静默（维护/已知故障）

静默只抑制通知，告警仍在 Prometheus/Alertmanager 中可见；静默保存在 `alertmanager-data` 卷，重启不丢；**操作完请及时 expire**。

```bash
cd /root/workspace/bookfriend-platform
compose=(docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile monitoring)

# 按告警名静默 2 小时
"${compose[@]}" exec -T alertmanager amtool --alertmanager.url=http://127.0.0.1:9093 \
  silence add alertname=RedisCircuitOpen --duration=2h --comment="Redis 维护窗口"

# 按 job/严重级别静默（例如某服务发布窗口）
"${compose[@]}" exec -T alertmanager amtool --alertmanager.url=http://127.0.0.1:9093 \
  silence add job=commerce-core severity=warning --duration=30m --comment="commerce-core 发布窗口"

# 查看/过期
"${compose[@]}" exec -T alertmanager amtool --alertmanager.url=http://127.0.0.1:9093 silence query
"${compose[@]}" exec -T alertmanager amtool --alertmanager.url=http://127.0.0.1:9093 silence expire <silence-id>
```

也可用 Alertmanager UI（SSH 隧道后 `http://127.0.0.1:9093`）创建/过期静默。静默匹配用 Prometheus 标签（`alertname`、`severity`、`job`、`component` 等）；批量静默慎用，避免把真实故障一起吞掉。

### 5.2 抑制规则

- `ServiceDown` → 同 `job` 的 warning/critical 告警被抑制（源告警恢复后自动解除）。
- 同一 `alertname` 的 critical 抑制 warning。
- 抑制规则在 `monitoring/alertmanager.yml` 的 `inhibit_rules`；改动后需重建/重载 Alertmanager 并跑 `scripts/check-alerting.sh`。

### 5.3 停用/降级

- 不建议停用 Alertmanager；临时维护用 §5.1 静默。
- 无外发通道时通过 `BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1` 显式降级为 UI-only（§3.4），启动日志会 WARN，**不静默**。
- 修改规则/路由后必须：`ALERTING_TOOL_MODE=local|docker bash scripts/check-alerting.sh` → 部署 → 确认 Prometheus `/api/v1/rules` 规则数（24）与 `/api/v1/alertmanagers` 有 active target。

## 6. 值班/排查入口

- **告警列表**：`curl -fsS http://127.0.0.1:9090/api/v1/alerts | jq -r '.data.alerts[] | [.labels.alertname,.labels.severity,.state,.annotations.summary] | @tsv'`
- **Prometheus 规则/目标**：`curl -fsS http://127.0.0.1:9090/api/v1/rules | jq '[.data.groups[].rules[]] | length'`（应为 24）；`/api/v1/targets`、`/api/v1/alertmanagers`。
- **Alertmanager UI/API**（仅本机）：`ssh -L 9093:127.0.0.1:9093 -L 9090:127.0.0.1:9090 -L 3000:127.0.0.1:3000 root@116.62.62.211`，本地浏览器打开 `http://127.0.0.1:9093`、`http://127.0.0.1:9090/alerts`、`http://127.0.0.1:3000`（Grafana）。
  - API：`curl -fsS http://127.0.0.1:9093/api/v2/alerts?active=true | jq`；`curl -fsS http://127.0.0.1:9093/api/v2/silences | jq`。
- **日志**：`"${compose[@]}" logs --tail=100 alertmanager`（看渲染模式、webhook 发送失败、SMTP 错误）；`logs prometheus`（规则评估/告警发送错误）；`logs commerce-core`（业务指标刷新）。
- **通知失败排查**：Alertmanager 向 webhook/SMTP 投递失败会记日志（`Notify for alerts failed`）；检查接收端可达性、TLS、URL 是否被截断、网络出口；`send_resolved: true` 下恢复通知同样依赖接收端。
- **常用只读 SQL**（经 `docker compose exec -T mysql`）：`common_outbox`、`recon_reports`、`mockpay_recon_reports`、`pay_callbacks`、`pay_refunds`；脚本 `scripts/audit-mockpay-recon.sql`、`scripts/audit-legacy-refund-claw.sql`。
- **专题 runbook**：`docs/mockpay-channel-runbook.md`、`docs/quota-credit-runbook.md`、`docs/redis-resilience-runbook.md`、`docs/release-deploy-runbook.md`。

## 7. 端到端演练（firing → webhook → resolved）

### 7.1 设计

`scripts/alert-drill.sh` 两种模式共用同一套真实规则与校验器：

- **compose 模式**（服务器/有 Docker 环境）：`docker compose -p bookfriend-alert-drill -f docker-compose.yml --profile alert-drill` 启动隔离栈（`alert-sink`、`alertmanager-drill`、`prometheus-drill`）；脚本同时用 `-p` 与 `COMPOSE_PROJECT_NAME=bookfriend-alert-drill` 覆盖 compose 顶层 `name: bookfriend-platform`，独立项目名 + 独立卷，**不触碰生产 alertmanager/prometheus，不向真实接收端外发**；结束后只对该演练项目执行 `down -v --remove-orphans` 清理。
- **local 模式**（无 Docker 的本机，如 Windows Git Bash）：用本机 `prometheus`/`alertmanager` 二进制（官方 release，如 v2.55.1 / v0.27.0）+ 本机 Python 运行同一配置；云主机/CI 也可用。
- 演练流程：注入指标 → 真实 `monitoring/alerts.yml` 规则 `for` 到期 firing → Prometheus → Alertmanager → webhook sink 收到 payload → 校验字段 → 注入恢复值 → resolved webhook → 确认 Prometheus/Alertmanager 已清除 → 计算通知延迟并写证据 JSON。
- 默认 7 个告警（约 5–7 分钟）：`PaymentCallbackInboxDead`(1m)、`MockPayReconMismatch`(1m)、`RedisCircuitOpen`(1m)、`RefundUnknownAged`(2m)、`BackupFailed`(2m)、`QuotaExpiredUnreported`(5m)、`QuotaUnbilledUsers`(5m)。
- `--alerts all` 额外含慢用例 `BackupStale`(10m)、`QuotaUnbilledAged`(10m)；也可 `--alerts A,B` 指定子集（如只跑 1m 用例约 2 分钟）。

### 7.2 本地/隔离演练命令

```bash
# 服务器（或任意有 Docker Compose v2 的环境）；隔离项目，不触碰生产
cd /root/workspace/bookfriend-platform
bash scripts/alert-drill.sh --mode compose --label prod-drill
# 快速冒烟（约 2 分钟）
bash scripts/alert-drill.sh --mode compose --alerts PaymentCallbackInboxDead,MockPayReconMismatch --label prod-smoke

# 无 Docker 本机（本地已验证路径）
PROMETHEUS_BIN=/path/to/prometheus ALERTMANAGER_BIN=/path/to/alertmanager \
AMTOOL_BIN=/path/to/amtool PROMTOOL_BIN=/path/to/promtool PYTHON_BIN=python \
  bash scripts/alert-drill.sh --mode local --label local-win
# 可用 --keep 保留进程/容器排查；--evidence-dir 改证据目录；--fire-timeout/--resolve-timeout 调超时
```

证据与日志（默认 `.alert-drill/`，已 gitignore）：

- `.alert-drill/alert-drill-<时间戳>.json`：`checks`（逐项 PASS/FAIL）、`cases`（注入/恢复时间、payload 摘要、延迟）、`webhook_events`（Alertmanager 原始 payload）、`latency_summary`、`passed`。
- `.alert-drill/run-<时间戳>/`：local 模式的渲染配置、Prometheus 配置与三进程日志。
- compose 模式失败时自动打印 `docker compose ps` 与三服务日志尾部；`--keep` 可保留容器用 `docker compose -p bookfriend-alert-drill ... down -v` 手工清理。

### 7.3 本地实测结果（2026-12-17，Windows 无 Docker，真实二进制）

- 冒烟 2 告警（`PaymentCallbackInboxDead`、`MockPayReconMismatch`，真实 prometheus 2.55.1 + alertmanager 0.27.0）：**全部 PASS**，耗时 105.8s；firing 通知延迟 **5.014s / 5.015s**（= critical `group_wait` 5s）；resolved 通知延迟 **25.02s**（受 `group_interval` 影响）；`inject→firing webhook` 约 70.1s（`for: 1m` + 评估间隔）。
- 完整默认 7 告警演练：**全部 PASS**，耗时 **450.2s（约 7.5 分钟）**；证据 `.alert-drill/alert-drill-20261217-022725.json`（副本 `.team/item6-local-drill.json`、日志 `.team/item6-local-drill.log`）：
  - 通知延迟（`startsAt → webhook`）：critical 4 条 **5.005–5.016s**；warning 3 条 **15.011–15.012s**；平均 9.297s；
  - 恢复延迟（`endsAt → resolved webhook`）：critical **15.05s**；warning **115.01s**（warning `group_interval 2m`）；平均 57.90s；
  - `inject → firing webhook`：1m 规则约 70.2s、2m 规则约 130.2s、5m 规则约 320.2s（含 `for` + 评估/抓取/`group_wait`）；
  - 7 条告警的 firing/resolved payload 字段、Prometheus/Alertmanager 状态、恢复后清空均校验通过。
- `BackupStale`（10m）与 `QuotaUnbilledAged`（10m）为慢用例，已由 `promtool test rules` 覆盖；需要端到端验证可 `--alerts all`。
- 说明：本地 Windows 控制台中文可能显示乱码（代码页），证据 JSON 为 UTF-8；Linux/服务器无此问题。

### 7.4 生产部署与 Prometheus 重载（lead 执行）

> 前置：分支合并到 `main` 并 pull 到 `/root/workspace/bookfriend-platform`；本次不改数据库/迁移。

```bash
cd /root/workspace/bookfriend-platform
compose=(docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile monitoring)

# 1. 静态校验（服务器有 Docker；会拉 prom/prometheus:v2.55.1、prom/alertmanager:v0.27.0）
ALERTING_TOOL_MODE=docker bash scripts/check-alerting.sh

# 2. 启动 Alertmanager（当前无 webhook/SMTP -> 显式 UI-only 降级；见 §3.4）
grep -q '^BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=' .env || echo 'BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1' >> .env
"${compose[@]}" up -d alertmanager

# 3. 核对 Alertmanager 健康、渲染模式与配置
"${compose[@]}" ps alertmanager
"${compose[@]}" logs --tail=60 alertmanager
docker exec bookfriend-platform-alertmanager-1 wget -qO- http://127.0.0.1:9093/-/healthy; echo
docker exec bookfriend-platform-alertmanager-1 amtool check-config /tmp/bookfriend-alertmanager.yml

# 4. 让 Prometheus 加载新配置（alertmanagers + 24 条规则）
docker kill -s HUP bookfriend-platform-prometheus-1
sleep 2
curl -fsS http://127.0.0.1:9090/api/v1/alertmanagers | jq '.data.activeAlertmanagers, .data.droppedAlertmanagers'
# 期望：activeAlertmanagers 含 "http://alertmanager:9093/api/v2/alerts"；droppedAlertmanagers 为空
curl -fsS http://127.0.0.1:9090/api/v1/rules | jq '[.data.groups[].rules[]] | length'   # 期望 24
curl -fsS --get http://127.0.0.1:9090/api/v1/query --data-urlencode 'query=up' \
  | jq -r '[.data.result[] | select(.value[1] != "1")] | length'                    # 期望 0
curl -fsS http://127.0.0.1:9090/api/v1/alerts | jq -r '.data.alerts | length'        # 期望 0（或仅已知可解释告警）

# 5. 隔离端到端演练（不触碰生产 Alertmanager；约 6–8 分钟；证据在 .alert-drill/）
bash scripts/alert-drill.sh --mode compose --label prod-drill

# 6. 记录：把证据摘要、容器状态、/api/v1/alertmanagers 输出写入 .team/item6-deploy-record.md
```

注意：

- `--profile monitoring` 才会启动 `alertmanager`/`prometheus`/`node-exporter`/`grafana`/`jaeger`；只带 `--profile apps` 不会创建 Alertmanager。`scripts/deploy.sh` 目前只带 `--profile apps`，本次 Alertmanager 需按上面命令单独启动；提示项可在后续把 `--profile monitoring` 纳入部署脚本（本项未改 `deploy.sh`，避免与第 3/7/8 项冲突）。
- Prometheus 只改了挂载的配置文件，容器无需重建；`docker kill -s HUP bookfriend-platform-prometheus-1` 即热加载（handoff 中同一方式）。若新增环境变量/改动 compose 服务定义，再用 `"${compose[@]}" up -d alertmanager` 重建。
- `bookfriend-platform-alertmanager-1` 名称以 `docker compose ps` 实际输出为准。
- 演练会拉取 `python:3.13-alpine`（sink）与 `prom/prometheus`/`prom/alertmanager`（若未缓存），使用 `bookfriend-alert-drill` 独立项目与独立卷；`down -v` 只清理该项目。

## 8. 校验与 CI

### 8.1 本地/CI 静态校验

```bash
# 有本地 promtool/amtool（本地 Windows 验证方式）
ALERTING_TOOL_MODE=local PROMTOOL_BIN=/path/promtool AMTOOL_BIN=/path/amtool PYTHON_BIN=python \
  bash scripts/check-alerting.sh

# 仅 Docker（CI 方式）
ALERTING_TOOL_MODE=docker bash scripts/check-alerting.sh
```

覆盖（当前本地 52 项 PASS）：

1. `sh -n`（渲染/入口脚本）、`bash -n`（演练/校验脚本）、Python 语法；
2. `promtool check rules monitoring/alerts.yml`（24 rules）、`promtool test rules monitoring/alerts.test.yml`；
3. `promtool check config monitoring/prometheus.yml`、`monitoring/prometheus-drill.yml`；断言 `alerting.alertmanagers` 指向 `alertmanager:9093`；
4. `amtool check-config`：raw `monitoring/alertmanager.yml` + 渲染组合 `local-default`、`webhook+smtp`（特殊字符 URL/口令、默认 STARTTLS）、`webhook-only`、`smtp-only`（无认证、`require_tls: false`）、`prod-ui-only`；
5. 负向渲染：prod 无接收端且未显式降级 → exit 2；非法 URL → exit 2；SMTP 缺 FROM/TO、USERNAME 无 PASSWORD → exit 2；`ALLOW_NO_RECEIVER=1` 时必须输出 WARN；
6. 演练脚本参数：非法 `--mode`、非正 `--fire-timeout`、非法 `--alerts`、未知告警名、缺失二进制 → exit 2；
7. Compose：`docker compose config -q`（base + profiles；base + prod overlay 用 dummy env）或 PyYAML 结构断言（alertmanager 仅 `127.0.0.1:9093`、monitoring profile、alert-drill profile、env、Prometheus alerting）。

### 8.2 CI

`.github/workflows/java-ci.yml` 中仅替换原 Prometheus 步骤：

```yaml
      - name: Alerting config checks (promtool + amtool)
        env:
          ALERTING_TOOL_MODE: docker
        run: bash scripts/check-alerting.sh
```

- 保留原 `promtool test rules` 能力，并新增 `promtool check rules/config`、`amtool check-config`、渲染负向断言、脚本参数校验与 compose config 校验；Maven 步骤与 artifact 上传未改。
- 第 7 项如需在 CI 跑 shell 测试，可在此步骤之后追加独立 step；workflow 中本项改动仅此一处（约 37–40 行）。
- CI 预计新增耗时：拉取 `prom/alertmanager:v0.27.0`（~30MB）+ 若干校验，约 30–60s。

## 9. 备份告警对接（第 7 项）

指标契约（与第 7 项对齐，backup-dr 实现；仓库不重复定义）：

| 指标 | 类型 | 含义 | 写入方 |
|---|---|---|---|
| `bookfriend_backup_last_status` | gauge | 1=成功，0=失败（失败但从未成功也写 0） | `scripts/backup.sh` → `/var/backups/bookfriend/metrics/bookfriend_backup.prom` |
| `bookfriend_backup_last_success_timestamp_seconds` | gauge | 最近一次成功备份完成 Unix 秒；失败保留上次值；从未成功写 0 | 同上 |
| 可选：`bookfriend_backup_last_attempt_timestamp_seconds`、`bookfriend_backup_last_failure_timestamp_seconds`、`bookfriend_backup_last_duration_seconds`、`bookfriend_backup_last_consistency_quiesced`、`bookfriend_backup_last_rpo_seconds` | gauge | 排障/后续扩展 | 同上 |
| 恢复演练（可选）：`bookfriend_restore_drill_last_status`、`bookfriend_restore_drill_last_success_timestamp_seconds`、`bookfriend_restore_drill_last_rto_seconds`、`bookfriend_restore_drill_last_rpo_seconds` | gauge | 恢复演练记录；本轮未加告警规则（可扩展 8 天阈值） | `scripts/restore-drill.sh` → `bookfriend_restore_drill.prom` |

采集链路：node-exporter textfile collector（第 7 项在 `docker-compose.yml` 的 `node-exporter` 服务加 `--collector.textfile.directory=/var/lib/node_exporter/textfile_collector` 与只读挂载 `/var/backups/bookfriend/metrics:/var/lib/node_exporter/textfile_collector:ro`；不引入 pushgateway）。Prometheus 既有 `node-exporter` job 自动抓取。

告警语义（`monitoring/alerts.yml`）：

- `BackupFailed`：`bookfriend_backup_last_status == 0` 持续 2m → critical；失败时写 status=0 并保留 last_success；恢复后下一次成功备份写 1。
- `BackupStale`：`bookfriend_backup_last_success_timestamp_seconds == 0 or (time() - ...) > 90000` 持续 10m → critical；阈值 **90000s = 25h**（每日备份 + 1h 容忍窗口），即上次成功备份 25h10m 后触发；从未成功（写 0）同样触发。
- 若备份指标文件尚未生成（第 7 项未部署/从未运行），对应 series 不存在 → Prometheus 缺失 series 不触发告警；`backup.sh` 首次运行/失败应写入 status 与 last_success（失败写 0）以让 `BackupFailed`/`BackupStale` 生效。
- 恢复演练过期告警（`RestoreDrillStale`，建议阈值 8 天）本轮未添加，避免超出“备份失败/过期”范围；如需可复用同模式扩展。
- 排查命令：

```bash
# 宿主查看备份指标原始文件（无密钥）
cat /var/backups/bookfriend/metrics/bookfriend_backup.prom
# Prometheus 查询
curl -fsS --get http://127.0.0.1:9090/api/v1/query --data-urlencode 'query=bookfriend_backup_last_status' | jq '.data.result'
curl -fsS --get http://127.0.0.1:9090/api/v1/query --data-urlencode 'query=time() - bookfriend_backup_last_success_timestamp_seconds' | jq '.data.result'
# 备份日志与恢复演练
tail -n 100 /var/backups/bookfriend/logs/backup.log
bash scripts/backup.sh
bash scripts/restore-drill.sh
```

故障处置：`BackupFailed` → 看 `backup.log`（MySQL 导出/卷 tar/校验失败），修复后重跑 `bash scripts/backup.sh` 并核对 `SHA256SUMS` 与 metadata；`BackupStale` → 检查 cron/systemd timer 是否执行、指标目录是否被 node-exporter 挂载、是否长期失败；恢复后确认 `bookfriend_backup_last_status=1` 且 timestamp 更新。备份失败不会自动重试；第 7 项另提供 `BOOKFRIEND_BACKUP_NOTIFY_CMD` 直连 hook 位（默认空），外部通知统一走本手册的 Alertmanager 链路。

## 10. 真实外发边界与已知风险

- **未接入真实接收端**：仓库默认无 webhook/SMTP；当前生产以 UI-only 运行（§3.4），演示/演练使用本地 webhook sink。接入真实接收端需用户提供地址/账号，生产配置后做一次受控验证。
- **SMTP 投递未实测**：仅做到配置渲染、`amtool check-config` 校验、字段断言；真实 SMTP 服务器（STARTTLS/认证/端口/退信）需在生产或测试 SMTP 上验证一次。默认 `587 + STARTTLS`；若用本机/内网明文中继，设 `BOOKFRIEND_ALERT_SMTP_REQUIRE_TLS=false`。
- **webhook 接收端未实测**：真实外发依赖接收端可用性与鉴权（URL 中的 token）；Alertmanager 默认 webhook 超时 10s、无自定义重试配置（失败记日志）；本地演练已验证 payload 结构与延迟。
- **无 Alertmanager 高可用/联邦**：单实例，机器宕机即失联；符合 4C8G 单人约束。后续可加 `--cluster.*` 或在外部平台做 dead-man switch（未做）。
- **无审计/鉴权**：Alertmanager UI/API 无登录，仅绑定 `127.0.0.1:9093`，通过 SSH 隧道访问；不要映射到公网。silence 操作本身无本地审计（可后续用 `--web.config.file` 加 basic auth）。
- **敏感信息**：`.env` 中的 webhook URL/SMTP 密码会出现在容器环境变量（`docker inspect` 可见）与容器内 `/tmp/bookfriend-alertmanager.yml`（600）；仓库不落盘、渲染日志不输出；请沿用现有 `.env` 权限（600）管理。
- **告警可达性**：`ServiceDown` 等依赖 Prometheus 自身存活；Prometheus 挂了不会告警（同机单点）。主机级宕机另需外部监控（未做）。
- **外发失败可观测性**：当前未抓取 Alertmanager 自身 metrics（未加 scrape target）；失败信息看 `alertmanager` 容器日志。后续可在 `prometheus.yml` 增加 `alertmanager:9093` job 并加 `alertmanager_notifications_failed_total` 告警（未做，避免本次改变 target 数量/部署门禁预期）。
- **不在生产做故障注入**：端到端演练用隔离栈/本地二进制；生产仅验证配置加载、target 与隔离演练（按 lead 安排执行）。

## 11. 常见问题

| 现象 | 排查/处理 |
|---|---|
| `alertmanager` 容器反复重启 | `docker compose ... logs alertmanager`：渲染失败（环境变量非法/缺失）、`amtool` 校验失败；按日志修 `.env` 后 `up -d alertmanager` |
| 启动日志 `mode=ui-only` + WARN | 未配置 webhook/SMTP 且 `ALLOW_NO_RECEIVER=1`；按 §3.2 配真实接收端并移除该变量 |
| 启动失败 `... is required in prod` | 生产未配 webhook/SMTP；配真实接收端，或按 §3.4 显式 `ALLOW_NO_RECEIVER=1` 降级 |
| Prometheus `/api/v1/alertmanagers` 为空/dropped | Alertmanager 未启动或未在 `monitoring` profile；`up -d alertmanager`；确认 `monitoring/prometheus.yml` 已挂载并 HUP |
| `/api/v1/rules` 不是 24 条 | Prometheus 未加载新 `alerts.yml`；确认已 pull 新提交并 `kill -s HUP` 或重建；`promtool check rules` |
| webhook 没收到（演练） | 看 `.alert-drill/...json` 的 checks/errors 与 `run-*/` 日志；`--keep` 排查；确认 `--alerts` 名称与 `for` 时间、超时设置 |
| 告警不恢复（resolved 未到） | 恢复注入值是否符合规则（如 `BackupFailed` 需写 1 而非 0）；`group_interval` 影响 resolved 延迟（本地约 25s，warning 最长约 2m） |
| 静默后仍收到通知 | 静默是否覆盖全部匹配标签（含 severity/job）；silence 是否已过期；Alertmanager 收到通知时静默是否生效 |
| `amtool check-config` 失败 | 本地 `bash scripts/check-alerting.sh` 复现；检查模板标记是否成对、渲染占位符是否残留、URL/SMTP 格式 |

## 12. 变更记录

- 2026-12-17：新增 Alertmanager 服务、Prometheus alerting、`QuotaUnbilledUsers`/`BackupFailed`/`BackupStale` 规则与 promtool 用例、演练脚本与 sink、`scripts/check-alerting.sh`、CI 步骤，本手册；本地真实二进制演练与静态校验通过。
