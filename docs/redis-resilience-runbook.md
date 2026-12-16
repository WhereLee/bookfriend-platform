# Redis 韧性运维手册

> 对应 `docs/java-line-closure-plan.md` 第 5 项、`docs/java-line-solo-plan.md` Bus 2。覆盖可配超时、熔断/bulkhead、fail-open/closed 策略、秒杀用户配额恢复对账、告警与故障演练。

## 1. 配置

| 配置 | 默认 | 环境变量 | 说明 |
|---|---|---|---|
| `spring.data.redis.timeout` | `400ms` | `REDIS_TIMEOUT` | 命令超时；生产 300–500ms，避免慢 Redis 占满请求线程 |
| `spring.data.redis.connect-timeout` | `400ms` | `REDIS_CONNECT_TIMEOUT` | 建连超时 |
| `bookfriend.redis-resilience.slow-threshold-ms` | `300` | `BOOKFRIEND_REDIS_SLOW_THRESHOLD_MS` | 单次调用超过该耗时计入 slow 失败（供熔断统计与告警） |
| `bookfriend.redis-resilience.window-size` | `10` | `BOOKFRIEND_REDIS_WINDOW_SIZE` | 熔断滑动窗口请求数（最小请求数） |
| `bookfriend.redis-resilience.failure-threshold` | `5` | `BOOKFRIEND_REDIS_FAILURE_THRESHOLD` | 窗口内 slow/失败达到该数打开熔断；`<= window-size` |
| `bookfriend.redis-resilience.open-millis` | `10000` | `BOOKFRIEND_REDIS_OPEN_MILLIS` | 熔断打开冷却时间；到期后进入 HALF_OPEN，单次试探 |
| `bookfriend.redis-resilience.max-concurrent` | `32` | `BOOKFRIEND_REDIS_MAX_CONCURRENT` | 单组件并发 bulkhead；超过立即拒绝（不排队） |

- `docker-compose.yml` 已为 `commerce-core`、`quota-gateway` 注入上述环境变量；`docker-compose.prod.yml` 显式注入 `REDIS_TIMEOUT`/`REDIS_CONNECT_TIMEOUT`，可在 `.env` 覆盖。
- 参数校验失败（如 `failure-threshold > window-size`）启动即失败，避免静默错误配置。
- `RedisResilience` 位于 `foundation-common`；core 通过 `scanBasePackages="com.bookfriend.foundation"` 扫描，gateway 显式扫描 `com.bookfriend.foundation.common.resilience`。

## 2. 组件与降级策略

| component | 位置 | fail 策略 | 说明 |
|---|---|---|---|
| `pricing` | `PricingCache` | **fail-open → DB** | 读/写/evict 失败或熔断时直接走 `PricingMapper`，下单结算不中断 |
| `catalog` | `CatalogCache` | **fail-open → DB** | 图书/商品缓存失败直接回源 |
| `flashsale` | `FlashSaleStockCache` | **fail-open → DB 行锁 + `fs_user_quotas`** | Redis 不可用时按 DB 库存/用户配额判定；熔断打开后直接走 DB；恢复后 `reconcile` 修复库存与用户已购 key |
| `login_guard` | `LoginAttemptGuard` | **fail-open** | 登录失败次数保护暂时降级（仍记录 `auth_login_guard_degraded_total`）；不发错口令、不锁死正常登录 |
| `token_version_cache` | `TokenVersionService`（core） | **best-effort 缓存** | 权威值始终来自 DB；缓存失败/被拒只影响命中率，`/internal/token-version` 仍可查 DB |
| `rate_limit` | `GatewayRateLimitFilter` | **fail-open** | Redis 不可用/熔断时放行，避免全站 429；记录 `gateway_rate_limit_degraded_total` |
| `token_version` | `GatewayTokenVersionFilter` | **Redis fail → core 回退；core 也失败 → 503 fail-closed** | 熔断打开时跳过 Redis 直接调 core；`local` profile 下 core 不可用才放行（开发便利），生产拒绝并返回 `token_version_unavailable` |
| `ws_ticket` | `WsTicketService` | issue **fail-fast**（`IllegalStateException`）；consume 失败返回 null | ticket 短时一次性，不能降级为无状态可伪造 |

统一行为：

- 调用前先取 bulkhead 信号量，再取熔断许可；熔断打开时立即抛 `RedisDegradedException(circuit_open)`，不等待 Redis；bulkhead 饱和抛 `(bulkhead)`，不占用熔断窗口。
- 单次调用抛异常或耗时超过 `slow-threshold-ms` 记为失败；窗口内失败数达到阈值 → OPEN；冷却后 HALF_OPEN 只允许一次试探，成功闭合、失败重新打开。
- 指标：
  - `redis_resilience_state{component}`：0=CLOSED、1=OPEN、2=HALF_OPEN（gauge）；
  - `redis_resilience_degraded_total{component,reason}`：`slow` 或异常类名；
  - `redis_resilience_rejected_total{component,reason}`：`circuit_open` 或 `bulkhead`。
- 兼容既有指标：`cache_operations_total{...,result=degraded}`、`flashsale_redis_degraded_total`、`flashsale_redis_decisions_total`、`gateway_token_version_cache_degraded_total`、`gateway_token_version_degraded_total`、`gateway_rate_limit_degraded_total`、`auth_login_guard_degraded_total` 保留。

## 3. 秒杀恢复对账

`FlashSaleStockCache.reconcile` 与 `rebuild` 现在同时做两件事：

1. **库存 key**：按 `fs_activities.quota - sold` 写回 `bf:fs:{id}:stock`；
2. **用户已购 key**：按 DB `fs_user_quotas(activity_id, user_id, used)` 重建 `bf:fs:{id}:user:{userId}`；DB 中不存在的旧 key、值与 DB 不一致的 key 删除后重建；`used=0` 的用户不保 key。

触发入口：`FlashSaleStatusJob` 轮询调用 `reconcileActive()`；管理端 `POST /api/admin/flashsales/{id}/reconcile` 与 `POST /api/admin/flashsales/{id}/rebuild-cache`。Redis 不可用/熔断时 reconcile 返回 `redisUnavailable=true`，不修改 DB；待 Redis 恢复后再次执行即可同时修复库存与限购计数。

对账后验证：`GET /api/admin/flashsales/{id}` 的 `sold` 与 Redis 库存一致；下一笔同用户购买受 `fs_user_quotas` 与 `perUserLimit` 约束。

## 4. 告警

`monitoring/alerts.yml` 新增：

- `RedisCircuitOpen`：`redis_resilience_state > 0` 持续 1m（按 `component` 告警）；
- `RedisSlowDegraded`：`increase(redis_resilience_degraded_total{reason="slow"}[10m]) > 0` 持续 1m；
- 既有 `FlashSaleRedisDegraded` 保留。

告警测试在 `monitoring/alerts.test.yml`（CI `promtool test rules`）。外部通知/Alertmanager 接入见第 6 项交付文档。

## 5. 故障演练与测试

- `RedisUnavailableIT`（既有）：连接拒绝时秒杀（含 10 线程并发，仅 1 单成功）与额度预留/结算降级到 DB；
- `RedisSlowResilienceIT`（新增）：mock Redis 客户端固定延迟 80ms，验证：
  - `PricingCache` 慢调用触发 slow 失败、窗口打满后 OPEN、后续调用快速回退 DB（<150ms）、冷却后 HALF_OPEN 试探恢复 CLOSED；
  - 秒杀 `reserve` 慢+异常时 DB 降级仍正确成交；熔断打开后不再等待 Redis；恢复后下一笔成功并闭合熔断；
- `RedisSlowSocketIT`（新增）：真实 Redis Testcontainer + 本地延迟代理（1.5s 延迟）+ `spring.data.redis.timeout=250ms`，验证真实命令超时在阈值附近返回、回退 DB、熔断快速拒绝、延迟移除后恢复；不在生产机运行；
- `GatewayTokenVersionFilterTest`：Redis 失败 → core 回退放行有效 token；熔断打开跳过 Redis；core 不可用 → 503 `token_version_unavailable`；缓存命中不调用 core；版本不符 401；
- `GatewayRateLimitFilterTest`：Redis 失败放行、熔断打开后不再调用 Redis；
- `QuotaFlashSaleFlowIT.reconcileRebuildsStockAndUserQuotaKeysFromDatabase`：破坏 Redis 库存/用户 key/陈旧 key 后 reconcile 修复，随后限购仍生效；
- `RedisResilienceTest`：fast/slow/异常/半开恢复/半开失败重开/bulkhead 不打开熔断/指标。

## 6. 已知边界

- 未引入 Toxiproxy 依赖；用本地 TCP 延迟代理覆盖真实 socket 超时，外加 mock 慢调用覆盖熔断窗口与恢复；不覆盖 Redis 集群故障转移/连接池耗尽专项压测。
- 登录失败保护在 Redis 故障时为 fail-open，属于可用性优先取舍；强认证的 token version 在 gateway 侧 fail-closed（503）。
- 熔断/超时只保护单实例；多实例各自统计；生产当前单实例部署（4C8G），与现状一致。
- 告警外发依赖第 6 项 Alertmanager；当前先由 Prometheus 规则触发并可在 `/alerts` 查看。
