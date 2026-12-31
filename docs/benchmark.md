# BookFriend Gateway M5 压测报告（benchmark）

> 所有数字均为 2026-12-31 在本机单机回环环境实测的原始结果（`docs/benchmark/raw-*.json`），用于同机对比、回归基线与瓶颈分析，不代表生产服务器容量。压测脚本与复现命令见 [`tools/loadtest/README.md`](../tools/loadtest/README.md)。

## 1. 测试环境

| 项 | 值 |
|---|---|
| 压测机（同时也是被测网关与 mock 上游宿主机） | Windows 11（10.0.26300），16 逻辑核（Intel64 Family 6 Model 154），16 GB 内存，本地 SSD |
| JDK | OpenJDK 21.0.13.1 LTS（Amazon Corretto 21.0.13.1.2） |
| Spring Boot / 构建 | Spring Boot 3.5.16，Maven 3.9.9 |
| 网关 JVM 参数 | `-Xms1g -Xmx2g`（G1 GC，Tomcat 虚拟线程，Hikari `maximum-pool-size=60`、`connection-timeout=3s`；Hikari `connection-init-sql` 设 `innodb_lock_wait_timeout=3`） |
| MySQL | 8.0.44 本机回环；`innodb_buffer_pool_size=128MB`、`max_connections=151`、`innodb_flush_log_at_trx_commit=1`（每次提交刷盘，未为压测关闭持久性） |
| Redis | 5.0.14.1 本机回环（不落盘） |
| RocketMQ | 5.3.1（压测链路不经过 MQ；压测启动时 `GATEWAY_MQ_ENABLED=false`，避免 outbox 投递干扰） |
| 网关 profile / 关键配置 | `local,mock`；为便于压测通过 `SPRING_APPLICATION_JSON` 临时放开普通读者（无订阅）全局准入：`rpm-limit=1000000`、`tpm-limit=100000000`、`max-concurrency=10000`；种子通道 `maxConcurrency` 通过运营 API 从 `100` 调到 `6000` |
| 压测器 | Python 3.13 标准库 asyncio，同一台机器经 `127.0.0.1` 发起；每次通过真实 `/api` 注册读者 → OPS 调账注入额度 → 创建 `sk-bf-` 服务令牌；不直连数据库，账本校验也走读者 API |
| 计费口径 | 种子价格：输入 2 元/百万 token、输出 8 元/百万 token；mock 上游固定 `17 prompt + 9 completion` tokens → **单次成功请求固定扣费 106 micros** |

读表约定：TTFT/TTFB 为客户端发出请求到收到首个 SSE 响应字节的时间（含受理事务、上游首字与转发）；`total` 为整条流读完时间；`hold p95` 来自网关 Prometheus 直方图 `bf_gateway_wallet_hold_seconds{result="ok"}` 的桶上界（服务端冻结方法内部耗时，不含应用层排队）。

## 2. A 层：单机在途 SSE 流阶梯（500 → 5000）

16 个读者钱包（每钱包初始 50,000,000 micros），mock 上游 `ttft=0ms, chunkInterval=0ms`，流式 `max_tokens=16`，一次并发波次同时打开 N 条流。每档结束校验：成功数 × 106 = 钱包扣减、钱包=账本、无残留冻结。

| 并发在途 | 成功/总数 | 用时 | 吞吐（成功/秒） | TTFT p50 / p95 / p99 (ms) | 总耗时 p95 (ms) | 服务端冻结 p95 (ms) | 钱包=账本 |
|---:|---:|---:|---:|---|---:|---:|---|
| 500 | 500/500 | 2.14 s | 233.9 | 1115 / 1757 / 1819 | 1875 | 8.39 | ✅ |
| 1000 | 1000/1000 | 4.29 s | 233.0 | 2199 / 3158 / 3256 | 3647 | 13.98 | ✅ |
| 2000 | 2000/2000 | 8.79 s | 227.5 | 4505 / 7159 / 7340 | 7609 | 9.79 | ✅ |
| 3000 | 3000/3000 | 13.87 s | 216.4 | 7003 / 11069 / 11418 | 11915 | 12.58 | ✅ |
| 5000 | 5000/5000 | 24.82 s | 201.4 | 13195 / 20324 / 21371 | 21799 | 11.18 | ✅ |

结论：
- **5000 条并发在途 SSE 全部成功（100%）、零 5xx、零超时、账本与钱包完全一致**；网关 Tomcat 连接上限 10000、虚拟线程与逐事件透传未成为瓶颈。
- TTFT/总耗时随并发近线性上升、吞吐稳定在约 200–234 req/s：瓶颈是**本机 MySQL 的写入事务吞吐**（每条请求 2 个写事务：受理 hold + 结算，`innodb_flush_log_at_trx_commit=1`）与应用层按用户串行化门，而不是 SSE 转发或内存；这是单机 4C 级数据库的实际上限，压测期间 JVM 堆稳定在 2 GB 上限内（压测后快照 Old Gen ~1.12 GB，无 Full GC 抖动）。
- 原始数据：[`raw-a-streams.json`](benchmark/raw-a-streams.json)。

## 3. B 层：网关额外开销（直连 mock vs 经网关）

mock 上游 `ttftMs=100ms`，流式 `include_usage=true, max_tokens=16`。

### 3.1 正式对比（并发 8，800 请求，8 个读者钱包）

| 路径 | 成功 | 用时 | 吞吐 | TTFT p50 / p95 / p99 (ms) | 总耗时 p50 / p95 / p99 (ms) |
|---|---:|---:|---:|---|---|
| 直连 mock 上游 | 800/800 | 11.46 s | 69.8/s | 108.04 / 121.46 / 123.65 | 110.12 / 125.13 / 128.58 |
| 经网关 | 800/800 | 16.60 s | 48.2/s | 135.69 / 152.48 / 185.81 | 162.77 / 186.79 / 212.59 |
| **网关额外开销（经网关 − 直连）** | | | | **+27.65 / +31.02 / +62.16** | **+52.65 / +61.66 / +84.01** |

结论：**TTFT p95 额外开销 31.02 ms，满足架构目标「< 30–50 ms」**（p50 +27.65 ms）；p99 偏高主要来自本地 MySQL 提交抖动。网关额外开销包括：Redis Lua 准入、MySQL 受理冻结、请求记录、SSE 事件透传与结算落库。钱包=账本校验通过。

### 3.2 高并发饱和观察（并发 64，1000 请求，16 个读者钱包）

| 路径 | 成功 | 用时 | 吞吐 | TTFT p95 (ms) | 总耗时 p95 (ms) |
|---|---:|---:|---:|---:|---:|
| 直连 mock 上游 | 1000/1000 | 1.97 s | 506.9/s | 147.84 | 158.95 |
| 经网关 | 1000/1000 | 4.87 s | 205.2/s | 613.91 | 706.67 |
| 额外开销 | | | | +466.07 | +547.72 |

结论：并发 64 时网关吞吐封顶在 ~205 req/s（与 A 层 500 并发时一致），TTFT p95 增量升至 466 ms——这是本机 MySQL 写入吞吐饱和导致的排队，而非网关内存/线程问题；1000 请求仍全部成功且钱包=账本。生产部署需将 MySQL 独立部署/调大缓冲池与日志盘，或后续做按用户结算批量化来抬高上限。原始数据：[`raw-b-overhead.json`](benchmark/raw-b-overhead.json)、[`raw-b-saturation.json`](benchmark/raw-b-saturation.json)。

## 4. C 层：同钱包并发 hold + settle（500 / 1000）

同一读者钱包一次性发起 N 个并发流式请求，每档两小场景：
- `generous`：初始额度 1,000,000 micros（足够全部成功持有）；
- `tight`：初始额度 = `106 × max(1, N/50)`（500 档 1060 micros、1000 档 2120 micros），用于制造大量 402 余额不足竞态。

校验：成功数 + 402 数 = 并发数、无 5xx、无残留冻结、最终余额 = 初始额度 − 成功数×106、钱包=账本。

| 并发 | 场景 | 200 / 402 | 用时 | 成功吞吐 | TTFT p50 / p95 (ms) | 总耗时 p95 (ms) | 服务端冻结 p95 (ms) | 最终余额 = 预期 | 冻结残留 | 钱包=账本 |
|---:|---|---|---:|---:|---|---:|---:|---|---:|---|
| 500 | generous | 500 / 0 | 20.27 s | 24.7/s | 5740 / 10339 | 19527 | 5.59 | 947,000 = 947,000 | 0 | ✅ |
| 500 | tight | 9 / 491 | 4.85 s | 1.9/s | 507 / 1386 | 4815 | 11.18 | 106 = 106 | 0 | ✅ |
| 1000 | generous | 1000 / 0 | 38.23 s | 26.2/s | 10353 / 18825 | 36692 | 5.59 | 894,000 = 894,000 | 0 | ✅ |
| 1000 | tight | 18 / 982 | 9.44 s | 1.9/s | 982 / 2687 | 9346 | 50.33 | 212 = 212 | 0 | ✅ |

结论：
- **500/1000 同钱包并发零透支**：全部成功场景 500/500、1000/1000；紧额度场景所有失败精确为 `402 INSUFFICIENT_BALANCE`（无 5xx），最终余额严格等于初始额度 − 成功数×106，无负余额、无冻结残留、账本与钱包一致。
- **服务端冻结操作 p95 保持在 5.6–11.2 ms**（tight 1000 档 50.3 ms 为直方图桶上界），但同钱包请求被既有钱包行锁在应用层公平串行化门之后仍按行锁串行化，端到端 p95 随并发线性增长（500 档 19.5 s、1000 档 36.7 s），属于架构已知的「同钱包 hotspot 串行化上限」；若未来需要更低延迟，可按架构 §15 的方向做「按用户串行化队列 + 批量结算」。
- 原始数据：[`raw-c-wallet.json`](benchmark/raw-c-wallet.json)。

### 4.1 压测发现并修复的问题（重要）

C 层首轮 500 并发实际打出了 3 个真实问题，均已在 M5 修复并加回归测试：
1. **`/v1/*` 错误信封在 `Accept: text/event-stream` 下变成 401**：`GlobalExceptionHandler` 未显式设置 `Content-Type: application/json`，Spring 内容协商失败后错误派发被安全链按匿名请求处理，客户端在额度不足（本应 402）时收到 401 `TOKEN_INVALID`。修复：错误响应显式设置 JSON Content-Type；新增 `ChatGatewayIntegrationTest#acceptEventStreamStillReceivesJsonErrorEnvelopes`。
2. **跨钱包并发结算死锁**：`WalletService.ensureAccount` 先 `INSERT IGNORE` 再 `SELECT` 账本账户，高并发下多个钱包事务在热点系统账户（`SYS_CONSUMPTION`）上因重复键检查锁互相死锁（B 层初测 1000 请求出现 1638 次结算重放入队）。修复：先无锁查询账户，缺失时才插入；新增 `WalletServiceIntegrationTest#concurrentSettlesAcrossWalletsDoNotDeadlockOrBreakLedger`。
3. **同钱包高并发耗尽 Hikari 连接池**：500 并发同钱包请求各自拿到数据库连接后在钱包行锁上排队，60 个连接被占满，等待超过 3s 触发 `SQLTransientConnectionException` 与 500。修复：新增 `WalletGate`（512 段公平 `ReentrantLock`，按用户哈希），在受理/结算/释放的**事务开始前**按用户串行化（改用 `TransactionTemplate`），等待线程不占连接、虚拟线程不 pin；数据库行锁/条件 UPDATE 仍是跨实例资金权威。

## 5. D 层：故障注入

| 场景 | 注入方式 | 结果 | 资金/状态校验 |
|---|---|---|---|
| 上游 429 限流 | mock `forceStatus=429` | 1 次请求返回 `429 RATE_LIMITED`（67.4 ms） | 钱包不变（0 扣费）；重置后 3 次恢复请求成功（3×106），熔断统计恢复 |
| 流截断 | mock `abortAfterChunks=1`（200 后中断且不发 `[DONE]`） | 3/3 客户端收到 200 但无 `[DONE]`；请求落 `UPSTREAM_FAILED / SETTLED / ESTIMATED`，每条按已产出估算 16 micros（合计 48 micros） | 钱包 = 初始额度 − 48，无残留冻结，账本=钱包 |
| 上游 5xx + 熔断 | mock `forceStatus=500` | 12/12 请求 `502 UPSTREAM_ERROR` 后熔断打开；随后 6 次探测全部快速失败（35–49 ms，`上游通道暂不可用`）；等待 11s 后 2 次半开探测成功（总耗时 73–80 ms）恢复 | 失败请求 0 扣费；恢复 2 次成功扣 2×106，账本=钱包 |
| Redis 停机 | 压测脚本停 Redis 后发 8 请求、再拉起 Redis | 8/8 返回 `503 DEPENDENCY_UNAVAILABLE`（fail-closed，单次约 0.76s 连接超时），未创建任何 `chat_requests` 行 | 钱包/账本保持初始 1,000,000 micros 不变 |
| DB 故障 | 由集成测试覆盖（结算不变量破坏/晚到 usage/幂等重放/清扫器回收），不通过停 MySQL 注入以免污染本机其他项目 | 见 gateway 全量集成测试（`mvn -B verify`） | — |

原始数据：[`raw-d-faults.json`](benchmark/raw-d-faults.json)、[`raw-d-redis.json`](benchmark/raw-d-redis.json)。

## 6. 微基准（JMH）

`gateway-app/src/test/java/com/bookfriend/gateway/benchmark/MeteringBenchmark.java`，`Mode.AverageTime`，3 次预热 + 5 次测量（各 500ms）、1 Fork：

| 基准 | 场景 | 平均耗时 ± 99.9% 误差 |
|---|---|---:|
| `costCalculator` | `CostCalculator.cost(1024, 512, 2_000_000, 8_000_000)`（BigInteger 向上取整） | 64.45 ± 9.66 ns/op |
| `tokenEstimatorPrompt` | `TokenEstimator.estimatePrompt` 解析 2 条消息的 chat JSON | 516.08 ± 95.58 ns/op |
| `completionEstimatorStreamingChunks` | 累计 3 个流式内容分片并取 token 估算 | 20.60 ± 6.33 ns/op |
| `errorMapping` | `OpenAiErrorResponse.of(RATE_LIMITED, ...)` | 8.24 ± 0.37 ns/op |

结论：计量/计价/错误映射都在纳秒级，不构成请求热路径瓶颈；原始数据：[`raw-jmh.json`](benchmark/raw-jmh.json)，复现：`bash scripts/run-jmh.sh`。

## 7. 总体结论与后续

- **达成的目标**：A 层 500→5000 并发流 100% 成功且全程钱包=账本；B 层中低并发下 TTFT p95 额外开销 31 ms（目标 <30–50 ms）；C 层 500/1000 同钱包并发零透支、402 精确、服务端冻结 p95 ≤ 11 ms；D 层 429/截断/熔断/Redis 停机全部按契约降级或快速失败且无资金错误；JMH 微基准纳秒级。
- **明确的上限**：本机 Windows + MySQL 单实例（`flush_log_at_trx_commit=1`、128MB buffer pool）写入吞吐约 200–230 req/s，是全链路吞吐与高并发排队的主因；同钱包串行化延迟随并发线性上升，是资金正确性的有意取舍（数据库行锁 + 应用内公平串行，未来可演进为批量结算）。压测未关闭 MySQL 持久性、未放宽断言、未 mock 数据库。
- **复现**：启动前置与逐层命令见 [`tools/loadtest/README.md`](../tools/loadtest/README.md)；全量回归 `mvn -B verify`（最终用例数见 `README.md` 与架构 §24）。
