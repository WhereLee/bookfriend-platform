# Java 交易线收口：单人 / 4C8G / 面试导向执行计划

> 本文件是对 `docs/java-line-closure-plan.md` 的执行裁剪，不改变原计划的问题定义与验收精神；只调整范围、顺序与验证方式，使项目可以在**一个人、4 核 8G / 40G 服务器、以简历与面试为核心目标**的前提下真正做完。

## 1. 约束与原则

- **一个人做完**：不引入需要额外团队长期维护的组件；所有新增能力默认由单个 Java 服务/脚本/Compose 服务承载。
- **4C8G / 40G**：生产只增加轻量容器（Alertmanager 约 30MB）；重型测试（慢 Redis、并发 1000 轮、放大数据、DDL 影子库、恢复演练）只在 CI / 本机隔离容器跑，不在生产机压测。
- **面向简历与面试**：优先做"能讲清楚设计取舍 + 有可复现证据"的题：资金风控与一致性、幂等与并发、故障降级、数据治理、发布安全；纯运维接线做到可演示、可验证即可，不追求真实值班/异地多活。
- **不做假闭环**：无法在单人条件下闭环的外部依赖（异地存储目标、真实 webhook 接收端、财务调账政策），保留明确配置边界 + 本地演练 + 文档，并在面试叙事中说明边界，不写成"已实现"。
- **迁移顺序**：V1–V26 已上线；V27/V28 已被第 1 项使用；后续从 **V29** 开始，遵循"加可空列/新表 → 回填 → 约束"模式；生产部署前必须 preflight + backup + 验证 + 记录回滚点。

## 2. 范围裁剪

| 原计划项 | 处理 | 说明 |
|---|---|---|
| 1 MOCK 支付渠道化 | ✅ 已完成并上线 | 含标准取消/支付语义、生产对账 OK；无需再改核心 |
| 2 额度与信用敞口闭环 | **完整做** | 面试最高价值：部分冻结/授信上限/unbilled 闭环/退款守卫/管理核销；V29 迁移 |
| 3 历史幂等与 claw 调账 | **做技术闭环** | 审计脚本 + 回填工具(dry-run/apply) + 截止指标/测试；claw 提供差异导出+dry-run/apply+幂等批次+审计；调账规则以文档固化默认策略 |
| 4 Python 续期与零用量 | **Java 完整 + Python 最小接入** | `finalize-unused` 端点/幂等/测试；`bookfriend-ai` 在 job 生命周期里接入 renew/零用量；不做大改重写 |
| 5 Redis 韧性 | **完整做** | RedisResilience（超时/熔断/bulkhead/统一指标）、fail-open/closed 边界、恢复 reconcile、慢 Redis 测试、告警 |
| 6 Alertmanager 与外部通知 | **轻量做** | Compose 增加 Alertmanager + webhook 配置；本地 webhook sink 演练 + amtool CI；真实外部值班/邮件只留配置位 |
| 7 备份与灾备 | **轻量做** | 保留现有备份/校验和/restore-drill；增加 quiesce 一致性、应用级恢复校验、服务器 cron/systemd 定时、RPO/RTO 记录；不做异地多活/百万行放大（改为适度放大样本并记录） |
| 8 测试、门禁与迁移安全 | **完整做** | ABBA 死锁、并发轮次配置/1000 轮记录、deploy.sh、preflight 脏数据 CI、枚举/生成列一致性、DDL 审计表与结论；前端只做兼容性核对 |
| 前端回归 | **兼容核对** | `bookfriend-web` 仅核对新增字段/409/新退款状态，必要时最小改动 |

## 3. 执行顺序（每波独立可验收）

1. **Bus 1：额度与信用敞口（第 2 项）**
   - V29：`qta_credit_limits`、`wlt_unbilled_adjustments`（+必要索引）。
   - full-freeze 默认开启（`allow-partial-freeze=false`），保留旧开关兼容测试。
   - postpaid 授信上限（默认 0），超限拒绝结算；管理员设置接口 + 审计。
   - unbilled 多触发（发额度后 / reserve 前 / 显式还款）、`POST /api/quota/unbilled/repay`、管理端查询与核销批次、退款守卫加入 unbilled 检查、指标与告警、并发/审计测试。
2. **Bus 2：Redis 韧性与门禁（第 5 + 8 项）**
   - `RedisResilience`（超时/熔断/bulkhead/指标）接入核心缓存与网关限流/token-version；慢 Redis 与恢复 reconcile 测试；`RedisCircuitOpen` 告警。
   - ABBA 确定性死锁测试、P0 并发轮次可配（CI 100–200、nightly 1000 记录）、`deploy.sh`、preflight 脏数据 CI、枚举/生成列一致性、DDL 审计文档。
3. **Bus 3：幂等与 claw 治理 + 灾备（第 3 + 7 项）**
   - `audit-legacy-idempotency.sql`、离线回填 runner（dry-run/apply、AMBIGUOUS、备份门禁、幂等 SQL、`legacy_null_hash_remaining` 指标/启动日志、截止后 409 测试）。
   - claw 差异导出 + dry-run/apply 调账批次（规则文档化、幂等批次号、审计、指标、并发测试）。
   - backup quiesce + metadata 一致性 + restore-drill 应用级健康/核心接口验证 + 服务器 cron + RPO/RTO 记录。
4. **Bus 4：跨服务续期/零用量 + 告警（第 4 + 6 项）**
   - `POST /internal/quota/reservations/{no}/finalize-unused`（幂等、来源、审计、指标）；`InternalContractIT` 覆盖续期/终态/零用量/退款守卫放行。
   - `bookfriend-ai` 最小接入：任务运行续期、取消/异常零用量上报；双服务 E2E 或契约测试。
   - Alertmanager + webhook(SMTP) 配置、`amtool` CI、本地 webhook sink 演练、运行文档。
5. **Bus 5：收口**
   - 前端兼容核对；最终 `mvn verify` + promtool/amtool；生产 preflight → backup → 部署 → smoke/只读核对 → 记录；更新面试叙事文档（可讲点 + 证据 + 边界）。

## 4. 完成定义（单人版）

- 第 2–8 项在"保留/轻量"范围内的代码、迁移、测试、指标、告警、文档全部落地；
- 面试主线可讲清：**资金风控（额度/授信/退款守卫）→ 分布式一致性（幂等/锁序/对账）→ 故障韧性（渠道/Redis/回调）→ 数据治理（回填/调账）→ 发布安全（预检/备份/恢复/门禁）**；
- 每个声称"已完成"的能力有：测试（单测/IT）+ CI 证据 + 生产只读核对或本地演练记录；
- 明确列出"未做/外部依赖"清单及原因（异地存储、真实值班、百万行 DDL 等），不假装闭环；
- 生产维持 4C8G/40G 健康运行，无新增重型常驻组件。

## 5. 面试叙事与边界（写作素材）

- **强项**：支付渠道状态机 + 回调 Inbox + DB nonce + 幂等锁序/死锁重试 + 取消/支付单赢家 + 退款补偿 + 双向对账 + 渠道故障降级；
- **会继续被追问、本轮补齐**：额度敞口/退款套利、Redis 慢故障与恢复一致性、历史幂等截止与 claw 调账、并发/死锁/发布门禁、跨服务续期/零用量、备份恢复一致性；
- **固有边界**：缓存/灾备无法归零风险，只能定义阈值、降级策略与恢复验证；RPO/RTO、授信政策、调账规则、外部通知接收端属于业务/外部输入，代码提供能力与默认策略，不替代决策。

## 6. 执行进度（2026-12-17 收口，Asia/Shanghai）

| 项 | 状态 | 代码/CI 证据 | 生产/验证证据 |
|---|---|---|---|
| 1 MOCK 渠道化 | ✅ 已上线 | `.team/item1-design.md`、`item1-deploy-record.md` | 渠道/回调/对账闭环 |
| 2 额度与信用敞口 | ✅ 已上线（V29） | `.team/item2-design.md`、CI `49811867075`/`49815158492` | `.team/item2-deploy-record.md`；recon 最新 `daily OK` |
| 3 历史幂等 + claw 调账 | ✅ 完成（V30 + 生产回填） | `a142bb8`；分支 CI `49869996350`（failsafe 141/141）；main CI `49874594252` | `.team/item3-deploy-record.md`：V30 0.082s；回填 9/9，剩余 6 payments；claw drift=0；gauge `total=6` |
| 4 跨服务续期/零用量 | ✅ Java 已部署（V31）；Python/前端代码+CI 完成；真实双服务 E2E 列为边界 | Java `9a168aa` / CI `49871850957`（149 IT）；Python `4b2583d` / `49872003435`、main `49872631762`；前端 `1263be5` / `49872663516` | `.team/item4-deploy-record.md`：V31 0.130s；列/索引/recon 只读核对；生产无 `python-ai` 容器 |
| 5 Redis 韧性 | ✅ 已上线 | `.team/item5-design.md`、`item5-deploy-record.md` | 慢 Redis/恢复测试、网关回退、告警 |
| 6 Alertmanager + 本地 webhook | ✅ 完成（生产 UI-only 显式降级 + 隔离端到端演练） | `f1f4b80`；分支 CI `49877811061`（alerting checks 54 PASS）；final main CI 含 alerting checks | `.team/item6-deploy-record.md`：生产 Alertmanager healthy、24 规则、active alertmanager 1；隔离演练 7 告警 PASS（451s，firing 5–15s） |
| 7 备份与灾备 | ✅ 完成（quiesce / 应用级恢复 / 定时 / RPO-RTO / 放大） | `852681a`；CI `49880320664`（backup tests 8/8）；修复 `c017b21`/`4dbb8c6` | `.team/item7-deploy-record.md`：quiesce 备份 34s/恢复；RPO 7s、RTO 45s；100k 放大 RTO 90s；systemd timers 生效；异地仅配置边界 |
| 8 并发/门禁/DDL | ✅ 已上线 | `.team/item8-design.md`；CI `49853422679`、soak `49853441316` | `.team/item8-deploy-record.md` |
| 前端兼容 | ✅ 完成 | `.team/frontend-compat.md`；`295ca38`/`1263be5`；web-ci `49872442289`/`49872663516` | 402/409/422/503 详情展示；管理端 claw 仍 API/curl |

- 最终代码收口提交：`a0830be`（`4dbb8c6` 含第 3/4/6/7 项与 RPO/放大修复；`a0830be` 为 docs/CI 工具安装调整）；最终 main CI 结果（Maven verify + Alerting checks + Backup/DR tests）记录见 `.team/final-closure-record.md`。过程：`46bf1f5` 的 run `49882747497` success；`4dbb8c6` 的 run `49892382905` Maven verify 通过但 alerting 步骤因 Docker Hub 429 失败（非代码），已改为从 GitHub Release 下载 promtool/amtool 后重跑。
- 面试叙事与证据索引：`.team/java-line-interview-narrative.md`（仓库内同步版 `docs/java-line-interview-narrative.md`）。
- 明确保留边界：异地存储/真实值班外发/Python 生产部署/管理端页面/百万行压测；均不写成“已闭环”。
