# BookFriend Gateway 项目展示包（架构图 / 取舍故事 / 简历条目）

> 配套事实源：`README.md`（接口与运行）、`../架构设计.md`（v1.9 完整设计 + M0–M5 执行记录）、`docs/benchmark.md`（实测数字与原始 JSON）。本文只做展示层提炼，数字均可在 benchmark 报告核对。

## 1. 一句话定位

BookFriend 订阅接入网关：给本地 AI 读书伴侣 BookFriend 提供**云端模型接入（OpenAI 兼容）、读者订阅/额度计费、复式账本、虚拟支付渠道与运营/对账后台**的本地单用户网关（Java 21 / Spring Boot 3 / MyBatis XML / MySQL 8 / Redis / RocketMQ）。

## 2. 角色 → 痛点 → 设计映射

| 角色 | 痛点 | 设计回答 |
|---|---|---|
| 读者 | 不知道钱花在哪、余额不透明 | 两桶钱包（订阅/额度包）+ 只追加复式账本 + 余额/明细/用量/通知 API + CSV 导出；每次对话先冻结（hold）后按 usage 结算，没产出不扣费 |
| 技术型读者 / 脚本 | OpenAI 客户端接入要改代码、Key 易泄漏 | `/v1/chat/completions` 与 `/v1/models` 兼容 OpenAI 线（SSE 逐字节透传、`tools` 透传、usage 帧注入）；`sk-bf-` 服务令牌只存 SHA-256、即时吊销；设备码配对 |
| 运营管理员 | 改价影响历史账单、上游 Key 泄漏、调账无依据 | 价格版本只增不改并固化请求快照；通道 Key AES-256-GCM 只写不读、响应仅末 4 位、审计入参脱敏、baseUrl 域名白名单；人工调账原因必填 + 幂等 + 上限 + 事务内强一致审计 |
| 财务 / 审计 | 钱包、账本、渠道三处对不上，差异被静默改数 | 日终 `USAGE`/`LEDGER`/`PAYMENT` 对账；差异只追加 `OPEN` 台账、绝不改金额；处置（确认/忽略/关联调账）留痕；稳定去重键防重开 |
| SRE / 系统管理员 | 同钱包热点锁、上游雪崩、崩溃丢账 | 按用户串行化门 + 条件 UPDATE + 行锁保证资金权威；Resilience4j 熔断/隔离/超时；hold 清扫器 + 结算失败 outbox 重放；Prometheus 指标 + 慢 SQL + 结构化 JSON 日志 |
| 外部系统 | 协议兼容、回调可靠、对账可追溯 | VirtualPay 独立渠道模块（RSA2 双向签名、一次性 nonce、退避重试/死信、退款、日账单校验和）；outbox→RocketMQ 幂等消费 |

## 3. 系统架构

```mermaid
flowchart LR
    subgraph Client[调用方]
        Reader[读者/运营浏览器<br/>内置 /reader /ops /device 页面]
        BookFriend[BookFriend 本地客户端<br/>OpenAI 兼容 SDK + sk-bf- 令牌]
    end
    subgraph GW[gateway-app :8080]
        API["/api/** 读者与运营 API<br/>Spring Security 6 双过滤链"]
        V1["/v1/** OpenAI 兼容网关<br/>SSE 逐字节透传"]
        ADM["准入控制<br/>Redis Lua: RPM/并发/TPM/通道"]
        BILL["计量计价与结算<br/>TokenEstimator v1 · CostCalculator · 价格快照"]
        WALLET["WalletGate + 两桶钱包<br/>复式账本 · hold/settle/release"]
        PAY["支付域<br/>下单/回调验签/退款/补单"]
        OPS["运营域<br/>通道/价格/商品/调账/对账/审计"]
        OUTBOX["outbox 投递器<br/>RocketMQ 幂等消费者"]
        JOBS["定时任务<br/>hold 清扫 · 周期发放 · 支付补偿 · 日终对账"]
    end
    subgraph Data[中间件]
        MySQL[(MySQL 8<br/>24 表 · Flyway V1-V6)]
        Redis[(Redis<br/>准入 Lua · 令牌缓存)]
        MQ[(RocketMQ 5.3<br/>支付事件 · 结算重试)]
    end
    VP[virtualpay-simulator :8090<br/>RSA2 签名/收银台/回调/日账单]
    Upstream[上游模型通道<br/>mock 上游 / 真实模型 API]

    Reader --> API
    BookFriend --> V1
    API --> BILL
    API --> PAY
    API --> OPS
    V1 --> ADM --> BILL --> WALLET --> MySQL
    V1 -->|SSE 透传| Upstream
    ADM --> Redis
    BILL --> WALLET
    PAY -->|prepay/refund/query| VP
    VP -->|签名回调| API
    PAY --> OUTBOX --> MQ --> OPS
    OPS --> MySQL
    JOBS --> MySQL
```

### 数据与资金不变量

- `ledger_entries` 只 INSERT（`LedgerMapper` 无 update/delete，ArchUnit 守卫）；每个 `entry_group` 内 `SUM(amount_micros)=0`；任意用户桶 `SUM(entries)=wallets.*_balance_micros`。
- `wallets` 为余额缓存，唯一写入口 `WalletService` 带条件 UPDATE 与影响行数校验；`held <= balance >= 0` 由 DB CHECK 兜底。
- 请求生命周期 `ADMITTED(HELD) → STREAMING → SETTLED / RELEASED`；先结算落库再转发流结束 `[DONE]`；上游截断按已产出估算并标记 `usage_source=ESTIMATED`。
- 所有金额：额度用 `BIGINT micros`、现金用 `BIGINT fen`，禁止混用；计价用 `BigInteger` 向上取整。

## 4. 关键取舍故事（面试可直接讲）

1. **「本地单用户」不做降级**：没有用 H2/mock mapper/内存队列；持久层 MyBatis 3 + XML、真实 MySQL/Redis/RocketMQ，集成测试直连测试库。唯一「精简」是产品范围裁剪（不落对话正文、不做多租户/角色扮演）。
2. **为什么两桶钱包而不是单桶 + FEFO**：订阅周期额度会到期、额度包买断不过期；两桶让「本月套餐 / 额度包」一目了然，消费顺序固定「先订阅后额度包」，账本分录最多 3 条且可解释。
3. **为什么请求先冻结（hold）再结算**：流式请求结束前不知道真实 token；先按 `prompt 估算 + max_tokens` 冻结上限，结束按上游 usage 或估算多退少补；失败/取消全额释放，杜绝透支。
4. **SSE 逐字节透传而非解析重写**：只在含 `"usage"` 的帧做一次 JSON 解析；不解析 `messages/tools`，不重新序列化。事件到达即 `write+flush`，避免整包聚合拖慢 TTFT；单事件 >1MB 视为异常。
5. **虚拟线程但避开 pinning**：`spring.threads.virtual.enabled=true`，流写锁用 `ReentrantLock` 而非 `synchronized`；同钱包并发用条纹公平 `ReentrantLock` 在事务开始前串行化，避免「持有 Hikari 连接等行锁」把连接池打满（M5 压测定位的真实问题）。
6. **支付不信任客户端**：金额取服务端目录快照；回调 RSA2 验签 + ±300s 时间窗 + Redis nonce 防重放 + 事件幂等表唯一键；回调丢失由查单/补单/关单补偿任务收敛到同一幂等入账；退款只能整包未使用并冲销额度，已使用引导人工调整。
7. **差异不静默改数**：对账发现的钱包/账本/请求不一致只写入 `reconciliation_items(OPEN)` 台账；处置必须填说明并写审计；同 run 用稳定 `dedupe_key` 保证重跑与处置后不重开。
8. **业务时区统一为 `Asia/Shanghai`**：账单日/对账日/低余额去重日一致；存储与 API 时间戳仍是 UTC Instant；用 ArchUnit 禁止业务代码散落 `ZoneOffset`。
9. **压测驱动修根因**：M5 压测暴露并修复了 3 个真实缺陷（`Accept: text/event-stream` 下错误信封变 401、跨钱包结算在 `ledger_accounts` 热点行死锁、同钱包 500 并发耗尽连接池），都补了先红后绿的回归测试，而不是调大超时或跳过断言。

## 5. 简历条目（可直接改写）

**BookFriend 订阅接入网关（Java 21 · Spring Boot 3 · MyBatis XML · MySQL · Redis · RocketMQ）**
- 独立设计并实现面向本地 AI 读书客户端的云端接入网关：OpenAI 兼容 `/v1`（SSE 逐字节透传、工具调用、超时/熔断/通道隔离）、双过滤链鉴权（HS256 多 kid JWT + refresh 轮换族 + 设备码 + `sk-bf-` 服务令牌）、套餐级 Lua 准入限流（RPM/TPM/并发）。
- 设计两桶钱包 + 复式账本 + hold/settle/release 计费核心：BigInteger 计价、价格版本快照、条件 UPDATE + 行锁不变量、过期冻结清扫与结算失败重放；配套 Java 21 虚拟线程、Hikari、MyBatis XML 与 Flyway 24 表。
- 实现虚拟支付渠道闭环：独立 `virtualpay-simulator`（RSA2 双向签名、收银台 nonce、回调退避重试/死信、退款与日账单校验和）+ 商户侧下单幂等、回调单事务入账、查单补单、未使用额度包退款、支付/用量/账本日终对账与差异台账。
- 交付运营/审计能力：通道 Key AES-256-GCM 脱敏轮换与域名白名单、只增不改价格版本、人工调账（幂等/上限/原因/事务内审计）、`@AuditLog`/`@Idempotent`/`@WalletMutation` 切面链、OpenAPI 契约、CORS 白名单与 CSP 内置极简页。
- 建立质量与性能基线：ArchUnit/Spotless/SpotBugs/JaCoCo 门禁与 130+ 自动化测试；自研 Python asyncio 四层压测 + JMH 微基准，本机实测 5000 并发 SSE 流 100% 成功、TTFT p95 额外开销 31ms、同钱包 1000 并发零透支；通过压测定位并修复并发结算死锁、连接池耗尽与 SSE 错误信封 3 个真实缺陷。

## 6. 面试追问提纲

- **Q：余额为什么不能只放 Redis/缓存？** A：余额权威是 MySQL 账本；Redis 只做准入限流与可过期令牌缓存，故障时准入 fail-closed 503，不放行也不编造余额。
- **Q：同钱包热点锁怎么处理？** A：数据库条件 UPDATE + 行锁是跨实例权威；应用层 `WalletGate` 条纹公平锁在事务前串行化，避免连接池被等待行锁的请求占满；压测显示 500/1000 并发零透支，端到端延迟随串行化线性上升，后续可用批量结算优化。
- **Q：回调重复/乱序/丢失怎么办？** A：`(channel, notify_id)` 唯一键 + 订单条件状态迁移 + 账本幂等锚点；丢失由查单/补单任务收敛；关单竞态由渠道拒绝关单触发查单补单；对账差异只入台账。
- **Q：为什么用 outbox + RocketMQ？** A：支付入账与通知解耦且不丢事件；outbox 与业务同事务，投递器 `FOR UPDATE SKIP LOCKED` 抢占、失败退避/置 FAILED；消费者幂等。
- **Q：如何保证 SSE 不拖慢首字？** A：逐事件字节透传给客户端即 flush；不聚合、不重写；只对含 usage 的事件做一次解析；心跳只在空闲发送；压测 B 层验证 p95 额外开销 31ms。
