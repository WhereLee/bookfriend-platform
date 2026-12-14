# Bookfriend Platform 指南

本仓库是 Bookfriend 的独立 Java 平台服务（Spring Boot 4.2 + Java 21 + Maven 多模块）。Python AI 服务和 React 前端是独立仓库，不在本仓库内；本仓库的日常构建和测试不启动 Python、不跑前端测试。

## 模块与依赖方向

- `foundation-common`：公共错误码/ApiError、`HmacSigner`、`DevSecrets`、audit、outbox 等基础设施
- `foundation-contract`：ArchUnit `ModuleBoundaryTest`、HMAC 规范向量、`PythonLiveContractTest`（仅显式提供外部 Python 地址时运行）
- `foundation-account`：用户、角色、认证服务、刷新令牌、过期清理任务
- `foundation-catalog`：图书、商品、上传存储、会话归属登记（`SessionOwnerService`）
- `foundation-wallet`：钱包账户、CreditLot、支付/Token 账本
- `foundation-order`：订单状态机、订单超时任务
- `foundation-payment`：支付流水、退款、基于 outbox 的履约（`FulfillmentService`）；支付是 Mock 闭环
- `foundation-quota`：模型定价规则、额度预留/结算/释放/过期、usage 记录
- `foundation-flashsale`：秒杀活动、配额分配、用户配额、关单释放/状态任务
- `foundation-app-core`：`commerce-core`，HTTP `8081`；REST 控制器、Spring Security、JWT、`/internal/**` HMAC 过滤器、Flyway 迁移、prod fail-fast；迁移在 `src/main/resources/db/migration/`，当前到 V13
- `foundation-app-gateway`：`quota-gateway`，对外 HTTP `8080`；JWT/CORS/prod 守卫、归属校验、HTTP 转发、WS mux 代理与 ticket

## 请求链路

- `/commerce/**`、`/api/auth/**` → core
- `/api/**` → 检查 JWT、按解码路径校验 book/session 归属后转发外部 AI 服务；上传/替换旧路径返回 `410 USE_COMMERCE_UPLOAD`（改用 `/commerce/catalog/books`）
- `/api/remote.mux` 的 WS 升级由 `GatewayWebSocketConfig` / `MuxHandshakeInterceptor` / `WsTicketService` / `MuxProxyHandler` 处理，ticket 鉴权后转发外部 AI 服务
- gateway 调用 core 内部接口使用 `CoreInternalClient` + HMAC；core 的 `InternalHmacFilter` 校验时间窗、nonce、body SHA-256
- 关键类：`GatewayProxyController`、`GatewaySecurityConfig`、`GatewayUpstream`、`InternalHmacFilter`、`SecurityConfig`、`MustChangePasswordFilter`

## 约束

- 鉴权/路由判定必须使用解码后的路径（防 `%XX` 绕过）；gateway 与 core 的 HMAC 规范必须一致。
- prod profile 下 JWT secret / 内部共享密钥为空白或 dev 占位值必须启动失败；prod CORS 禁止空、`*`、本机来源；环境变量统一使用 `BOOKFRIEND_*` 前缀，`BOOKFRIEND_INTERNAL_AUTH_SECRET` 与 `X-Bookfriend-*` 头保持跨语言契约稳定。
- 钱包/额度/支付/退款/秒杀改动要遵守事务、幂等和锁序不变量；必须补充/运行反例测试（单测和 `*IT`）。
- 数据库迁移只追加，不修改已存在版本迁移；改完检查 testcontainers MySQL IT。
- 代码注释已清理；保持现有命名和结构，不新增解释性注释块。

## 验证命令

从仓库根目录运行：

```bash
mvn -B -ntp verify
```

局部模块：

```bash
mvn -B -ntp -pl foundation-payment -am test
mvn -B -ntp -pl foundation-app-core -am test
```

- `*Test` 由 surefire 运行；`*IT` 由 failsafe 运行，部分需要 Docker/Testcontainers（MySQL）。
- `PythonLiveContractTest` 默认跳过；只有显式设置 `BOOKFRIEND_PYTHON_BASE_URL` 和 `BOOKFRIEND_INTERNAL_AUTH_SECRET` 时才访问外部 Python 服务，属于独立集成测试，不是日常 Java CI 的一部分。
- Compose 基座在 `docker-compose.yml`：默认 mysql + redis；`--profile apps` 启动 core/gateway；`--profile mq` 才启动 kafka；生产 overlay 是 `docker-compose.prod.yml`（需要显式 env，绝不单独使用）。
- `scripts/compose-smoke.sh` 需要 `jq`。`scripts/backup.sh`、`restore.sh` 默认 compose 项目名为 `bookfriend-platform`、备份目录 `/var/backups/bookfriend`。
