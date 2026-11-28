# 安全架构与网关鉴权设计（第九周）

本文档说明图书借阅微服务系统的统一网关入口、JWT 认证流程、密码安全存储、角色权限矩阵、请求头防伪造及防绕过网关保护机制。

## 1. 认证与鉴权整体流程

```mermaid
sequenceDiagram
    autonumber
    actor Client as 客户端 / auth-test.sh
    participant GW as gateway-service (:8080)
    participant Nacos as Nacos 3 (LIBRARY_GROUP)
    participant Reader as reader-service (内网 :8080)
    participant Loan as loan-service (内网 :8080)
    participant Book as book-service x2 (内网 :8080)

    Client->>GW: POST /api/auth/login {username, password}
    GW->>GW: 剥离伪造 X-Auth-* / X-Internal-* 请求头<br/>注入 X-Internal-Token & X-Internal-Caller=gateway-service
    GW->>Nacos: 解析 lb://reader-service
    GW->>Reader: POST /api/auth/login
    Reader->>Reader: BCryptPasswordEncoder.matches() 校验哈希
    Reader-->>GW: 200 OK {accessToken (JWT), tokenType, expiresIn, user}
    GW-->>Client: 返回 JWT（不含 passwordHash）

    Client->>GW: GET /api/books (Authorization: Bearer <JWT>)
    GW->>GW: GatewayJwtVerifier 验签 + 校验 iss / exp<br/>校验路由权限并覆盖 X-Auth-* 与 X-Internal-Token
    GW->>Book: GET /api/books (lb://book-service)
    Book->>Book: InternalTrustFilter 校验 X-Internal-Token + BookController 角色检查
    Book-->>GW: 200 OK
    GW-->>Client: 200 OK

    Client->>GW: POST /api/loans {readerId, copyId} (Authorization: Bearer <READER JWT>)
    GW->>Loan: POST /api/loans (X-Auth-User-Id, X-Auth-Role=READER, X-Internal-Token)
    Loan->>Loan: InternalTrustFilter + 校验 readerId == X-Auth-User-Id
    Loan->>Reader: OpenFeign GET /api/readers/{id} (X-Internal-Token, X-Internal-Caller=loan-service)
    Loan->>Book: OpenFeign POST /api/copies/{id}/borrow (X-Internal-Token, X-Internal-Caller=loan-service)
    Loan-->>GW: 201 Created + X-Book-Service-Instance
    GW-->>Client: 201 Created
```

## 2. JWT 令牌规范

- **签发服务**：`reader-service`（[JwtService.java](../services/reader-service/src/main/java/com/zjgsu/wch/reader/security/JwtService.java)）
- **验签入口**：`gateway-service`（[GatewayJwtVerifier.java](../services/gateway-service/src/main/java/com/zjgsu/wch/gateway/security/GatewayJwtVerifier.java)）与 `reader-service` `GET /api/auth/me`
- **签名算法**：HMAC-SHA（`Keys.hmacShaKeyFor` 依据密钥长度自适应选择：`>= 64` 字节使用 `HS512`，`>= 32` 字节使用 `HS256`；本地 64 字节密钥签发 `HS512` 令牌）
- **关键声明（Claims）**：
  - `iss`：签发者，默认 `library-reader-service`（通过 `JWT_ISSUER` 配置）
  - `sub`：登录用户名（`username`）
  - `uid`：读者/账号主键 ID（`Long`）
  - `role`：系统角色（`ADMIN` 或 `READER`）
  - `iat` / `exp`：签发时间与过期时间（默认有效期 `3600` 秒，通过 `JWT_EXPIRATION_SECONDS` 配置）
- **密钥管理**：签名密钥 `JWT_SECRET`（至少 32 字节）仅保存在被 `.gitignore` 忽略的本地 `.env` 中，通过 Docker Compose 环境变量注入 `gateway-service` 和 `reader-service`，禁止提交真实密钥到仓库。
- **示例格式（签名段已脱敏）**：

```text
Authorization: Bearer eyJhbGciOiJIUzUxMiJ9.eyJpc3MiOiJsaWJyYXJ5LXJlYWRlci1zZXJ2aWNlIiwic3ViIjoiYWRtaW4iLCJ1aWQiOjgsInJvbGUiOiJBRE1JTiIsImlhdCI6MTc5NTg2NDg0NCwiZXhwIjoxNzk1ODY4NDQ0fQ.<redacted-signature>
```

## 3. 密码安全存储策略

- 使用 Spring Security `BCryptPasswordEncoder`（`$2a$10$...` 加盐自适应单向哈希）存储密码，位于 `reader_db.readers.password_hash` 列。
- 代码与数据库中均**不存储明文密码**；[AuthAccountInitializer.java](../services/reader-service/src/main/java/com/zjgsu/wch/reader/config/AuthAccountInitializer.java) 仅保存预计算的 BCrypt 哈希，并在启动时校验哈希前缀。
- 新用户通过 `POST /api/auth/register` 注册时自动加密为 BCrypt 哈希且强制分配最低权限角色 `READER`。
- 实体字段标注 `@JsonIgnore` 且控制器统一返回 `ReaderView` DTO，确保任何接口响应中均不会泄露 `passwordHash`。

## 4. 角色权限矩阵

系统内置两种角色：`ADMIN`（图书/系统管理员）与 `READER`（普通读者）。

| 接口路径 | 方法 | 无需登录 | `READER` | `ADMIN` | 校验位置 |
| --- | --- | --- | --- | --- | --- |
| `/api/health`、`/actuator/health` | `GET` | 允许 | 允许 | 允许 | 网关直出 |
| `/api/auth/login` | `POST` | 允许 | 允许 | 允许 | `gateway-service` 白名单 + `reader-service` |
| `/api/auth/register` | `POST` | 允许 | 允许 | 允许 | `gateway-service` 白名单 + `reader-service`（强制角色 `READER`） |
| `/api/auth/me` | `GET` | `401` | 允许（本人） | 允许（本人） | `gateway-service` + `reader-service` |
| `/api/books` | `GET` | `401` | 允许 | 允许 | `gateway-service` + `book-service` |
| `/api/books` | `POST` | `401` | `403` | 允许 | `gateway-service` + `book-service` |
| `/api/copies`、`/api/copies/{id}` | `GET` | `401` | 允许 | 允许 | `gateway-service` + `book-service` |
| `/api/copies/{id}/borrow`、`/return` | `POST` | `401` | `403` | 允许（或 `loan-service` 内部调用） | `gateway-service` + `book-service` |
| `/api/readers` | `GET` / `POST` | `401` | `403` | 允许 | `gateway-service` + `reader-service` |
| `/api/readers/{id}` | `GET` | `401` | 仅限本人 `id`（他人 `403`） | 允许（或 `loan-service` 内部调用） | `gateway-service` + `reader-service` |
| `/api/loans` | `GET` | `401` | `403` | 允许 | `gateway-service` + `loan-service` |
| `/api/loans/my` | `GET` | `401` | 允许（仅本人记录） | 允许 | `gateway-service` + `loan-service` |
| `/api/loans` | `POST` | `401` | 仅限 `readerId == 本人`（他人 `403`） | 允许 | `gateway-service` + `loan-service` |
| `/api/loans/{id}` | `GET` | `401` | 仅限本人借阅（他人 `403`） | 允许 | `gateway-service` + `loan-service` |
| `/api/loans/{id}/return` | `POST` | `401` | 仅限本人借阅（他人 `403`） | 允许 | `gateway-service` + `loan-service` |

## 5. 网关路由表

配置位于 [services/gateway-service/src/main/resources/application.yml](../services/gateway-service/src/main/resources/application.yml)（Spring Cloud Gateway 5.0 WebFlux 命名空间 `spring.cloud.gateway.server.webflux.routes`），统一对外端口 `8080`，全部目标 URI 使用 Nacos 服务名 `lb://<service-id>`：

| 路由 ID | 目标服务名 (`lb://`) | 路径断言 | 说明 |
| --- | --- | --- | --- |
| `auth-service` | `lb://reader-service` | `/api/auth/**` | 登录、注册、当前身份查询 |
| `reader-service` | `lb://reader-service` | `/api/readers/**` | 读者列表、新增、详情查询 |
| `book-service` | `lb://book-service` | `/api/books/**,/api/copies/**` | 书目与副本查询/管理（经 LoadBalancer 负载均衡至双实例） |
| `loan-service` | `lb://loan-service` | `/api/loans/**` | 借阅、归还、我的借阅与全馆借阅查询 |

此外，网关本身保留 `/api/health` 与 `/actuator/health` 两个健康检查入口（无需鉴权）。

## 6. 请求头防伪造与下游防绕过网关机制

仅靠网关做一层校验存在“客户端伪造身份头”和“攻击者绕过网关直连下游服务”两类风险。本系统采取纵深防御措施：

1. **网关强制剥离并覆盖身份请求头（Anti-Spoofing）**：
   - [JwtAuthGatewayFilter.java](../services/gateway-service/src/main/java/com/zjgsu/wch/gateway/filter/JwtAuthGatewayFilter.java) 对所有进入路由的请求（包括 `/api/auth/login` 与 `/api/auth/register` 公开接口）一律先移除客户端传入的 `X-Auth-User-Id`、`X-Auth-Username`、`X-Auth-Role`、`X-Internal-Token`、`X-Internal-Caller` 请求头。
   - 受保护接口在 JWT 验签通过后，由网关依据令牌可信声明重新写入 `X-Auth-User-Id`、`X-Auth-Username`、`X-Auth-Role` 以及共享内部令牌 `X-Internal-Token`、`X-Internal-Caller: gateway-service`。即使普通读者在请求头中伪造 `X-Auth-Role: ADMIN`，也会被网关剥离覆盖或直接拒绝。
2. **容器网络与端口隔离**：
   - 在根目录 [compose.yaml](../compose.yaml) 中，仅 `gateway-service` 通过 `ports: ["${GATEWAY_PORT:-8080}:8080"]` 对宿主机暴露端口；`reader-service`、`book-service`、`book-service-2`、`loan-service` 全部改为仅声明 `expose: ["8080"]`，只在 Docker 私有 `backend` 网络内部互通，从网络边界阻断宿主机或外部客户端直连下游服务。
3. **下游共享内部信任令牌校验（`InternalTrustFilter`）**：
   - `reader-service`、`book-service`、`loan-service` 均注册了 `InternalTrustFilter`，对 `/api/**` 请求使用常量时间比对（`MessageDigest.isEqual`）校验 `X-Internal-Token`（仅 `/actuator/**` 健康探针豁免）。
   - 任何同一内网容器或未持有 `INTERNAL_SERVICE_TOKEN` 的直连调用（即使伪造了 `X-Auth-Role: ADMIN`）都会被下游过滤器直接拦截并返回 `HTTP 403 Forbidden`。
   - `loan-service` 通过 [InternalFeignAuthInterceptor.java](../services/loan-service/src/main/java/com/zjgsu/wch/loan/config/InternalFeignAuthInterceptor.java) 为跨服务 OpenFeign 请求自动附加 `X-Internal-Token`、`X-Internal-Caller: loan-service` 及当前透传的身份头，保证服务间调用链可信互通。
4. **下游服务二次授权与资源归属校验**：
   - 下游控制器（`ReaderController`、`BookController`、`LoanController`）依然保留角色与资源归属检查（例如普通读者只能读取自身读者信息、只能为本人借还书、只能查看 `/api/loans/my`），避免出现“网关后内网请求无条件全信任”的单点风险。
