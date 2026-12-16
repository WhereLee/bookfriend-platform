# Bookfriend Java 交易线收口：面试叙事与证据索引

> 更新时间：2026-12-17（Asia/Shanghai）。面向简历/面试：用“问题 → 取舍 → 机制 → 证据 → 边界”讲清交易线收口，而不是堆组件。
> 代码仓库：`bookfriend-platform`；跨服务：`bookfriend-ai`、`bookfriend-web`。运行约束：单人、4C8G/40G、单机 Docker Compose。
> 逐项细节：`.team/item2-design.md`、`item3-design.md`、`item4-java-design.md`、`item4-python-design.md`、`item5-design.md`、`item6-design.md`、`item7-design.md`、`item8-design.md`；部署/演练记录：`item3/6/7-deploy-record.md`（本文件末尾汇总）。

## 1. 一句话主线

**把“能下单支付”的学生项目，收口成一条可解释、可对账、可恢复、可发布的交易线**：额度/授信/退款守卫封住资金敞口，历史幂等回填与 claw 调账治理历史数据，Redis/渠道故障有降级边界，备份/恢复有停写窗口与演练证据，告警有真实端到端链路，发布有预检/备份/门禁。

## 2. 交易线全貌（面试可画在白板上的 6 层）

1. **入口与认证**：`quota-gateway`（8080）JWT/CORS/归属校验 → `/commerce/**` 转 core；`/api/**` 转 Python AI；内部调用 HMAC（时间窗 + nonce + body SHA-256）。
2. **交易核心**：订单状态机、Mock 支付渠道 + 回调 Inbox（去重/验签/DEAD 重放）、outbox 履约、退款渠道状态机与双向对账。
3. **资金/额度**：钱包账户与 token 账本、CreditLot；额度预留/结算/释放/过期；全额冻结 + postpaid 授信；unbilled 应收回流/核销；退款守卫（未决预留 + unbilled）。
4. **数据治理**：历史 `request_hash=NULL` 分类回填（dry-run/apply/备份门禁/AMBIGUOUS 清单）；退款 claw 差异导出 + 幂等批次调账（多回收自动回补、少回收人工清单）。
5. **韧性/可观测**：Redis 超时/熔断/bulkhead/fail-open-closed 边界与恢复对账；Prometheus 规则 + Alertmanager + 本地 webhook 演练；备份 textfile 指标。
6. **发布/灾备**：preflight 脏数据门禁 → 备份（SHA/元数据）→ 镜像构建 → core/gateway 顺序健康 → smoke/recon/Prometheus 门禁；quiesce 备份、隔离应用级恢复演练、RPO/RTO、systemd 定时。

## 3. 逐项“问题—取舍—机制—证据—边界”

### 3.1 第 2 项：额度与信用敞口闭环（V29）

- **问题**：部分冻结导致超估无担保；postpaid 无授信上限；unbilled 无主动还款/核销；退款守卫只看未决预留，可“买新包→退款”绕过旧欠款。
- **取舍**：默认 full-freeze（`available >= estimate`），旧 partial-freeze 只留开关；授信默认 0（不自动透支）；`actual+unbilled+written_off = 定价` 三列守恒，区分“实收/挂账/免除”；锁序统一 account → qt rows（与退款/履约一致）。
- **机制**：V29 增加 `qta_credit_limits`、`wlt_unbilled_adjustments`、`written_off_credits`；发额度后 best-effort 抵扣旧账、reserve 前严格全清、显式 repay；退款守卫检查未决预留 + unbilled；核销批次 `batch_key` 唯一 + 审计 + 指标；recon 新增 `unbilledWriteOffConsistency` 并扩展 usage 明细/定价一致性。
- **证据**：`item2-design.md` / `item2-deploy-record.md`；CI run `49811867075`（分支）、`49815158492`（main）；V29 生产 0.238s 应用；生产新接口/核销 422/还款 0/gauge 0 实测；当前 recon `daily OK`。
- **边界**：授信白名单/调账政策是业务输入；管理端页面未做（运维 API）；前端兼容见第 6 节。

### 3.2 第 3 项：历史幂等回填与退款 claw 调账（V30）

- **问题**：历史 NULL hash 靠宽限截止兼容，截止后会突然 409；部分退款 claw 偏差（多收/少收）无导出、无幂等调账。
- **取舍**：
  - 只回填可确定性推导的 orders（普通/秒杀）与 refunds（普通/late-refund）；payments/reservations/usages 标 AMBIGUOUS 不猜；
  - 回填离线 runner，默认 dry-run，apply 强制 `--confirm-backup`（dump/SHA/created_at 时效门禁），SQL `WHERE request_hash IS NULL` 幂等 + 审计；
  - claw：多收自动回补（账户/lot/token 账本/审计同事务），少收只登记人工清单；批次 `(batch_key, order_id)` 唯一 + 订单行锁 + ledger key 唯一；先锁订单再钱包/lot。
- **机制/证据**：
  - 分支 `a142bb8` → 分支 CI `49869996350`（app-core failsafe **141/141**；新 IT：Backfill 39.61s、Cutoff 32.82s、Claw 33.91s）→ main CI `49874594252` success；
  - 生产 V30 于 03:02:00 应用（0.082s）；dry-run `planned=9 ambiguous=6` → apply `updated=9 skipped=0`；剩余 `0/6/0/0/0`；audit 8 orders + 1 refund；`wlt_claw_adjustments=0`；claw drift SQL 空、gauge 0；monitor gauge 03:08:07 刷新为 `total=6 payments=6`；
  - 生产踩坑并沉淀：`backfill` 不能关闭 web 上下文（SecurityConfig 缺 HttpSecurity）；apply 必须挂载备份目录；已修正 runbook 并记录未写库失败尝试。
- **边界**：6 笔 payment 留人工清单；少收不自动扣款；不处理跨订单/多支付单拆分；admin 密码未入库，管理 API 用同口径 SQL + gauge + IT 验证。

### 3.3 第 4 项：跨服务续期/零用量（V31 + bookfriend-ai 最小接入）

- **问题**：长任务预留会过期；任务取消/异常若不上报零用量，会永久阻塞退款守卫；`renew` 需要明确终态语义；用量需要来源与请求号可审计。
- **取舍**：
  - Java：新增 `POST /internal/quota/reservations/{no}/finalize-unused`；RESERVED → RELEASED（释放冻结），EXPIRED/RELEASED 补零用量 CANCELLED usage；已有零用量幂等 200（含 SETTLED 零用量），非零/非 CANCELLED 409；V31 只加可空 `source/source_request_id` + 索引；来源不参与 fingerprint；
  - Python：最小但真实接入——QuotaClient（HMAC、重试、fail-closed 503、require_context 默认开）、网关上下文验签、`BookSessionRuntime` reserve → 周期 renew → idle 收口；正常完成走 usage，取消/异常全 0 才 finalize；取消有 token 走 `CANCELLED` 非零 usage；稳定 `source_request_id` 保证重试幂等；
  - 前端：补 402/409/503 失败详情展示（此前 detail 被通用文案吞掉）。
- **机制/证据**：
  - Java 分支 `9a168aa`，CI `49871850957` success：`InternalContractIT` 8/8、`RefundChannelFlowIT` 18/18（真实退款守卫放行）、app-core 149 IT 全过；
  - Python 分支 `4b2583d`，CI `49872003435` success，`968 passed, 4 skipped` + ruff；已合入 `origin/main`，main CI `49872631762` success；
  - 前端 `295ca38`/`1263be5`，`140/140` 单测 + 10/10 Chrome E2E，web main CI `49872663516` success；
  - 生产 V31 与端点只读核对见 `.team/item4-java-deploy` 相关记录（最终部署后回填）。
- **边界**：真实 Python↔Java 在线 E2E 未做（当前生产 compose 无 `python-ai` 容器）；以双方契约 IT + fake HTTP 单测 + 共享契约文档闭环；失败 attempt 的 token 未落事件、research 子 Agent 用量未计入主会话；生产启用 Python 需按设计文档 §10 配置，先保留 `QuotaExpiredUnreported` 告警。

### 3.4 第 5 项：Redis 韧性（已上线）

- **问题**：慢 Redis/连接池耗尽可能占满 Tomcat 线程；token version 回退链未真测；秒杀缓存与 DB 可能漂移。
- **取舍**：读缓存 fail-open、认证 token version fail-closed/转 DB 权威；超时/熔断/bulkhead/统一指标；恢复后 reconcile 重建用户限购 key；Redis 降级不等于业务静默失败。
- **证据**：`item5-design.md`/`item5-deploy-record.md`；慢 Redis 与恢复测试、网关回退测试；生产 10 容器 healthy；告警规则 `RedisCircuitOpen`/`RedisSlowDegraded`。
- **边界**：Redis 仍单实例；生产压测只做有限并发；慢故障演练在 CI/隔离环境。

### 3.5 第 6 项：Alertmanager 与外部通知

- **问题**：只有 Prometheus 规则，没有 Alertmanager/外部接收端；故障只能靠人看 `/alerts`；备份失败/过期无告警。
- **取舍**：Alertmanager 单实例 64m、仅 127.0.0.1:9093；模板 + 入口渲染（webhook 必填、SMTP 可选、prod 未配 receiver 默认启动失败，显式 `ALLOW_NO_RECEIVER=1` 才 UI-only 并打 WARN）；本地隔离 `alert-drill` 栈复用真实规则/渲染脚本做端到端演练；真实值班外发只留配置位。
- **证据**：分支 `f1f4b80`，CI `49877811061` success（Maven + alerting checks 54 PASS）；本地真实 Prometheus 2.55.1 + Alertmanager 0.27.0 + sink 完整 7 告警演练 PASS（450.2s；critical 5.0s、warning 15.0s 通知延迟；resolved 15.1s/115.0s）；规则 21→24（`QuotaUnbilledUsers`、`BackupFailed`、`BackupStale`）；生产部署/隔离演练见 `.team/item6-deploy-record.md`。
- **边界**：真实第三方 webhook/SMTP 未验证；Alertmanager 无 HA、无认证（仅回环）；未抓取 AM 自身 metrics；`deploy.sh` 未纳入 monitoring profile；备份告警依赖节点 textfile。

### 3.6 第 7 项：备份与灾备

- **问题**：mysqldump 与卷 tar 不在同一时点；无异常恢复；无应用级恢复验证/RPO/RTO；无定时任务；无异地/失败通知。
- **取舍**：默认 online-best-effort（兼容 deploy），定时/演练显式 `QUIESCE=1`（只停 quota-gateway→mock-payment→commerce-core，trap 恢复，记录停写时长）；staging 原子发布 + 全量 SHA；归档 manifest 正反向校验（缺失/哈希失败必失败，孤儿 WARN）；isolated restore drill 启动 MySQL/Redis/mockpay/commerce-core，验证 readiness/核心接口/既有数据/recon/归档/RPO marker；放大数据在隔离环境测；systemd timer + 真正失败通知交给 Alertmanager。
- **证据**：分支 `852681a`；本地非 Docker 测试 8/8；CI `49880320664`（最终 main CI 含 `tests/backup/run.sh`）；生产 quiesce 备份、`backup-dr-drill` 与 RPO/RTO 表见 `.team/item7-deploy-record.md`。
- **边界**：异地存储（rclone/独立挂载）未配置，仅配置位+告警；不做 LVM 快照实测（hook 仅实现/单测）；放大实测的 recon `orderPaymentLedgerConsistency` Java 原查询 O(n²) 风险已记录，脚本侧等价集合查询；生产停写窗口需维护时段。

### 3.7 第 8 项与发布门禁（已上线）

- 并发/死锁（ABBA 确定性）、P0 100/1000 轮、preflight 脏数据、deploy.sh 顺序门禁、DDL 审计、ENUM/生成列一致性；`item8-design.md`/`item8-deploy-record.md`；main CI 与 soak run 证据。

## 4. 面试高频追问（自测答案）

1. **为什么这么多状态机/幂等/守卫，而不是只靠数据库事务？** 事务只保证单次提交原子性；重复请求、并发、跨服务、渠道异步回调、进程崩溃都会引入“同一业务意图多次执行”。幂等键 + 状态机 + 行锁/唯一键 + outbox/Inbox + 对账，是把“至少一次”收敛到“恰好一次效果”的组合拳。
2. **幂等键为什么不能只用 request body hash？** 需要稳定业务键（idempotency_key）标识“同一次意图”，hash 用来防止同 key 不同参数被误复用；历史 NULL hash 无法还原时，用截止时间 + AMBIGUOUS 清单，而不是猜。
3. **为什么用 full-freeze，而不是预留估算上限？** partial-freeze 让超估必然产生无担保应收；要么全额冻结，要么显式授信。把风险选择变成配置/业务政策，而不是隐式默认。
4. **退款守卫、unbilled 与 claw 如何串起来？** 退款前检查未决预留 + unbilled；零用量需 finalize-unused 把预留收口；历史 claw 差异用调账批次处理；每日 recon/claw 差异查询作最终权威校验。
5. **Redis 挂了为什么不全部 fail-closed？** 读缓存/限购缓存可降级（有 DB 兜底/恢复 reconcile），认证 token version 属安全边界不能放行；按调用语义划分 fail-open/closed，并用熔断避免慢故障拖垮线程。
6. **备份为什么还要 quiesce/应用级演练？** 备份文件“能解压”不等于“业务能恢复”；quiesce 保证 DB/卷同一时点，应用级演练验证 readiness、核心接口、既有数据、对账、归档 SHA 和 RPO marker；RTO 以实测为准，不拿小库 1.6s 当生产 RTO。
7. **Alertmanager 配置怎么防“配了但没验证”？** 模板保持合法 + 渲染后 `amtool check-config`；CI 做 promtool/amtool/负向校验；隔离栈真实 Prometheus+Alertmanager+webhook 跑 firing→resolved 并量延迟；真实外发仅留配置位并明确边界。
8. **为什么 Python 只做“最小接入”？** 单人约束下优先把 Java 侧契约、幂等、来源审计、对账做扎实；Python 只在 turn 生命周期接入必要调用，并用 fake HTTP 契约测试 + 显式 fail-closed/降级边界；真实双服务 E2E 受生产无 python-ai 容器限制，不假装完成。
9. **发布门禁如何避免“脚本存在但没人跑”？** deploy.sh 强制顺序、失败回滚指引、jar hash/preflight/backup/smoke/recon/Prometheus 门禁；每项有 main CI + 生产记录；门禁与回滚命令写进 runbook。
10. **这轮最大的工程收获？** 把“正确性”拆成可验证的不变量：金额守恒、状态机、幂等、锁序、对账、恢复演练；把“无法闭环的外部依赖”显式列为边界，而不是用文档掩盖。

## 5. 关键证据索引

- 分支/CI/提交：`.team/item3-deploy-record.md`、`item6-design.md`、`item7-design.md`、`item4-java-design.md`、`item4-python-design.md`、`.team/frontend-compat.md`。
- 运行手册：`docs/release-deploy-runbook.md`、`docs/quota-credit-runbook.md`、`docs/legacy-idempotency-backfill-runbook.md`、`docs/refund-claw-adjustment-policy.md`、`docs/redis-resilience-runbook.md`、`docs/alerting-runbook.md`、`docs/backup-dr-runbook.md`。
- 生产记录：`.team/item2-deploy-record.md`、`item3-deploy-record.md`、`item6-deploy-record.md`、`item7-deploy-record.md`、`item8-deploy-record.md`（最终部署/演练以这些文件为准）。
- 本地演练证据：`.team/item6-local-drill*.json/log`、`.team/item7-local-*`（如有）。

## 6. 明确边界（不假装闭环）

- 异地存储：`BOOKFRIEND_BACKUP_REMOTE` 仅配置位与本地/挂载模式实现；生产未配置 rclone/对象存储，未做跨地域恢复演练。
- 真实值班外发：生产当前无 webhook/SMTP，Alertmanager 以显式 UI-only 降级运行；本地隔离 webhook 演练已做，真实第三方接收端/短信/电话/值班轮转未接。
- Python 部署：当前生产 compose 无 `python-ai` 容器；最小接入以双仓契约测试和 fake HTTP 验证，生产联调需另起服务并配置 env/网络。
- 管理端：claw 调账、退款渠道失败原因、额度核销/授信未做前端页面，运维走 ADMIN API/curl；admin 密码不在仓库。
- 规模：生产为小库；10 万级放大实测只在隔离环境/本地 MySQL 验证，不外推到百万行/高并发生产 SLA。

## 7. 最终收口状态（2026-12-17）

- 最终代码提交：`a0830be`（main；`4dbb8c6` 为第 3/4/6/7 项、runbook 修正、RPO 时区修复、放大种子卷解包修复与脚本语法测试；`a0830be` 仅 docs/CI 工具安装调整）；最终 main CI 结果（Maven verify + Alerting checks + Backup/DR tests）记录见 `.team/final-closure-record.md` 与最终汇报。`46bf1f5` 的 run `49882747497`、各分支 run 均已有 success 证据；`4dbb8c6` 的 run `49892382905` 因 Docker Hub 429 限流在 alerting 步骤失败（非代码），已改 GitHub Release 下载工具后重跑。
- 生产部署：`46bf1f5` 于 03:39 部署（`DEPLOY OK`），V31 03:39:37 应用（0.130s）；随后 `c017b21`、`4dbb8c6` 仅脚本/文档修复并 pull 到服务器；当前生产 git `4dbb8c6`；core/gateway/V31 已验证。
- Alertmanager：生产 `bookfriend-platform-alertmanager-1` healthy，`127.0.0.1:9093`，UI-only 显式降级（无外部接收端）；Prometheus 24 规则、active alertmanager 1、firing 0；隔离端到端 7 告警演练 PASS（451s，5.0–15.0s 通知延迟）。
- 备份/RPO/RTO：生产 quiesce 备份 34s 停写/恢复、SHA/metadata/metrics 通过；`production-small` RPO 上界 **7s**、RTO **45s**；`amplified-100k-orders` RTO **90s**、备份 5.7MB、23 项对账与 1001 manifest 全过；systemd 每日 03:00 备份/周日 04:30 演练 timer active；异地存储未配置（仅边界）。
- 前端：兼容核对 + 失败详情最小修复已合入 `origin/main`；Python 最小接入已合入 `origin/main`；生产无 `python-ai` 容器，真实双服务 E2E 为明确边界。
- 详细证据：`.team/item3-deploy-record.md`、`item4-deploy-record.md`、`item6-deploy-record.md`、`item7-deploy-record.md`、`.team/item7-artifacts/`、`.team/item6-prod-drill.json`。
