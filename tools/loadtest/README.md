# BookFriend Gateway Load Test (M5)

纯标准库 Python 3.11+ 压测器（`loadtest.py`），按架构 §15.7 覆盖四层：

| 层 | 目标 | 说明 |
|---|---|---|
| A | 单机在途 SSE 流 | 500 / 1k / 2k / 3k / 5k 并发流式请求，测 TTFT/总耗时/成功率，并校验钱包=账本、无残留冻结 |
| B | 网关额外开销 | 直连 mock 上游 vs 经网关的 TTFT p95 差值（目标 < 30–50ms） |
| C | 同钱包并发 | 同一用户 500/1000 并发 hold+settle：充足额度全部成功、紧额度出现 402 但零透支；校验最终余额=初始额度−成功数×106、钱包=账本、无 5xx；从 Prometheus 直方图读取冻结延迟 p95/p99 |
| D | 故障注入 | 上游强制 429、流截断（按估算结算）、熔断打开/半开恢复、Redis 停机 fail-closed 503 且不落请求 |

## 前置

本地需要 MySQL、Redis 已启动；网关用 `local,mock` profile 启动（自带 mock 上游 18090 与 OPS 种子账号 `ops@bookfriend.local / BookFriend#2026`）。压测需要放开普通读者（无订阅，回退全局准入参数）的准入限制，推荐启动方式：

```bash
cd bookfriend-gateway
export GATEWAY_MQ_ENABLED=false
export SPRING_APPLICATION_JSON='{"bf":{"gateway":{"admission":{"rpm-limit":1000000,"tpm-limit":100000000,"max-concurrency":10000}}}}'
mvn -q -pl gateway-app spring-boot:run -Dspring-boot.run.profiles=local,mock \
  -Dspring-boot.run.jvmArguments="-Xms1g -Xmx2g"
```

说明：
- 压测脚本每次通过公开 API 注册新读者 → OPS 人工调账注入额度 → 读者创建 `sk-bf-` 服务令牌，全程不直连数据库（账本校验也走读者 API）。
- 定价使用种子规则（输入 2 元 / 输出 8 元每百万 token），mock 上游固定 17 prompt + 9 completion token，因此每次成功请求固定扣费 `106 micros`。
- `mock` 上游额外提供本地控制端点 `POST /__mock/control`（`X-Mock-Control-Key: Bearer mock-upstream-key`），可动态设置 `ttftMs`、`chunkIntervalMs`、`includeUsage`、`forceStatus`（如 429/500）、`abortAfterChunks`（截断流且不发 `[DONE]`），供 B/D 层注入故障。
- 默认 `tools/loadtest` 只发给本机回环网关，不经过公网隧道。

## 运行

```bash
# A 层：在途 SSE 流阶梯（默认 500,1000,2000,3000,5000）
python tools/loadtest/loadtest.py a --output docs/benchmark/raw-a-streams.json

# B 层：直连 mock vs 经网关（默认 1000 请求 / 并发 64 / mock TTFT 100ms）
python tools/loadtest/loadtest.py b --output docs/benchmark/raw-b-overhead.json

# C 层：同钱包并发 hold+settle（默认 --c-concurrency-list 500,1000；每个并发跑 generous 与 tight 两档）
python tools/loadtest/loadtest.py c --output docs/benchmark/raw-c-wallet.json

# D 层：mock 故障注入（429、截断、熔断）
python tools/loadtest/loadtest.py d --scenarios 429,truncate,circuit \
  --output docs/benchmark/raw-d-faults.json

# D 层 Redis 停机（脚本先注册读者，再执行 stop 命令、发压、最后执行 start 命令恢复 Redis）
python tools/loadtest/loadtest.py d --scenarios redis --expect-redis-503 \
  --redis-stop-cmd 'taskkill /IM redis-server.exe /F' \
  --redis-start-cmd 'start "" /B "F:/Redis/redis-server.exe" --port 6379 --bind 127.0.0.1 --save "" --appendonly no' \
  --output docs/benchmark/raw-d-redis.json
```

常用参数：`--concurrency-list`（A 层阶梯）、`--c-concurrency-list`（C 层阶梯，默认 `500,1000`）、`--users`（A/B 层读者钱包池，默认 16）、`--channel-capacity`（默认 6000：脚本会通过 `GET/PATCH /api/ops/channels` 把 ACTIVE 通道 `maxConcurrency` 至少调到该值，否则 500+ 并发会先命中通道并发上限返回 502“上游通道繁忙”）、`--credit-micros`、`--max-tokens`、`--model`、`--gateway`、`--ops-email/--ops-password`、`--no-verify-ledger`（默认校验）。脚本在断言失败时以退出码 2 结束并打印 `LOADTEST ASSERTION FAILED`。

A/B 层使用多用户钱包池分发请求（避免单钱包行锁污染容量/开销结论）；C 层刻意使用单钱包以验证同钱包并发零透支与行锁串行化上限。

## 结果

- 原始 JSON 输出在 `docs/benchmark/raw-*.json`（含每个场景的 p50/p95/p99、状态码分布、钱包与账本校验、冻结延迟直方图分位）。
- 汇总报告见 [`docs/benchmark.md`](../../docs/benchmark.md)（硬件、JVM 参数、中间件版本、原始数字、拐点与结论）。
- 微基准（JMH）：见 `gateway-app/src/test/java/com/bookfriend/gateway/benchmark/MeteringBenchmark.java` 与 `docs/benchmark.md`。

## 注意

- 本机同时运行压测客户端、网关与 mock 上游，数字用于同机对比与回归，不代表生产容量；`docs/benchmark.md` 会记录实际硬件/软件环境。
- A 层 3k/5k 并发会占用大量本地端口与内存；如失败请先看网关日志/系统限制，并在报告中如实记录拐点而不是放宽断言。
