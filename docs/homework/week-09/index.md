# 第九周：API 网关与认证授权

本周在图书借阅微服务系统中引入独立网关工程 `services/gateway-service/`，并在用户服务 `services/reader-service/` 实现基于 BCrypt 与 JWT 的认证能力，结合网关全局鉴权与下游防绕过过滤实现统一入口访问控制。系统设计详见 [安全架构与网关鉴权设计](../../security.md) 与 [微服务设计](../../microservices-design.md)。

## 1. API Gateway

### 实现思路

- 在 `services/gateway-service/` 新建独立 Spring Boot `4.0.8` + Spring Cloud `2025.1.0` 工程，引入 `spring-cloud-starter-gateway-server-webflux`、`spring-cloud-starter-loadbalancer`、`spring-cloud-starter-alibaba-nacos-discovery` 与 `spring-boot-starter-actuator`。
- 对外统一监听端口 `8080`（通过 `.env` 的 `GATEWAY_PORT` 映射），并将原 `reader-service`、`book-service`、`book-service-2`、`loan-service` 在 [compose.yaml](../../../compose.yaml) 中的 `ports` 收口为仅内网可见的 `expose: ["8080"]`。
- 在 [gateway-service/application.yml](../../../services/gateway-service/src/main/resources/application.yml) 使用 Spring Cloud Gateway 5.0 规范前缀 `spring.cloud.gateway.server.webflux.routes` 配置 4 条动态路由，全部通过 Nacos 服务名 `lb://` 寻址：
  - `auth-service`：`Path=/api/auth/**` -> `lb://reader-service`
  - `reader-service`：`Path=/api/readers/**` -> `lb://reader-service`
  - `book-service`：`Path=/api/books/**,/api/copies/**` -> `lb://book-service`
  - `loan-service`：`Path=/api/loans/**` -> `lb://loan-service`
- 通过 [GatewayHealthController.java](../../../services/gateway-service/src/main/java/com/zjgsu/wch/gateway/controller/GatewayHealthController.java) 与 Actuator 保留 `/api/health` 与 `/actuator/health` 健康检查入口。

### 运行命令与结果

```bash
docker compose up -d --build
docker compose ps
python3 scripts/nacos_admin.py list
curl -i http://127.0.0.1:8080/api/health
curl -i http://127.0.0.1:8080/actuator/health
```

- `docker compose ps`：`gateway-service` 映射 `0.0.0.0:8080->8080/tcp`，四个下游业务容器仅显示 `8080/tcp`（无宿主机端口暴露）。
- `python3 scripts/nacos_admin.py list`：`gateway-service`（1 实例）、`reader-service`（1 实例）、`book-service`（2 实例）、`loan-service`（1 实例）均在 Nacos `public / LIBRARY_GROUP` 显示 `healthy: true, enabled: true`。
- `GET http://127.0.0.1:8080/api/health` 返回 `HTTP 200`（`{"status": "UP", "service": "gateway-service"}`）；`GET http://127.0.0.1:8080/actuator/health` 返回 `HTTP 200`（`{"groups": ["liveness", "readiness"], "status": "UP"}`）。

## 2. 认证服务

### 实现思路

- 在 `services/reader-service/` 引入 `spring-security-crypto`（`BCryptPasswordEncoder`）与 `jjwt` `0.12.6`。
- 扩展 [Reader.java](../../../services/reader-service/src/main/java/com/zjgsu/wch/reader/model/Reader.java) 增加可空认证字段（`username`、`password_hash`、`role`），保留 `id=1..7` 历史读者记录兼容；`passwordHash` 标注 `@JsonIgnore` 并通过 [ReaderView.java](../../../services/reader-service/src/main/java/com/zjgsu/wch/reader/model/ReaderView.java) 彻底避免响应泄露密码哈希。
- [AuthAccountInitializer.java](../../../services/reader-service/src/main/java/com/zjgsu/wch/reader/config/AuthAccountInitializer.java) 仅保存预计算 `$2a$10$...` BCrypt 哈希，启动时幂等初始化内置 `ADMIN`（`admin`）与 `READER`（`reader`）演示账号，源码与数据库均不存明文密码。
- [AuthController.java](../../../services/reader-service/src/main/java/com/zjgsu/wch/reader/controller/AuthController.java) 与 [AuthService.java](../../../services/reader-service/src/main/java/com/zjgsu/wch/reader/service/AuthService.java) 实现 `POST /api/auth/login`、`POST /api/auth/register`（强制角色 `READER`）与 `GET /api/auth/me`；[JwtService.java](../../../services/reader-service/src/main/java/com/zjgsu/wch/reader/security/JwtService.java) 签发并验证包含 `iss`、`sub`、`uid`、`role`、`iat`、`exp` 的 HMAC-SHA JWT（签名密钥来自环境变量 `JWT_SECRET`）。

### 运行命令与结果

```bash
# 登录管理员与普通读者账号（密码不写入代码或镜像，仅做演示调用）
curl -i -X POST http://127.0.0.1:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"Admin@123456"}'
curl -i -X POST http://127.0.0.1:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"reader","password":"Reader@123456"}'

# 查看 reader_db.readers 中存储的 BCrypt 哈希前缀
docker compose exec -T reader-db sh -c \
  'mysql -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" reader_db -e "SELECT id, username, role, LEFT(password_hash, 7) AS hash_prefix FROM readers;"'
```

- 错误密码登录返回 `HTTP 401`（`{"detail": "用户名或密码错误"}`）；`admin`（`ADMIN`）与 `reader`（`READER`）登录均返回 `HTTP 200`，响应含 `accessToken`（签名段脱敏示例：`eyJhbGciOiJIUzUxMiJ9.eyJpc3MiOiJsaWJyYXJ5LXJlYWRlci1zZXJ2aWNlIiwic3ViIjoiYWRtaW4iLCJ1aWQiOjgsInJvbGUiOiJBRE1JTiIsImlhdCI6MTc5NTg2NDg0NCwiZXhwIjoxNzk1ODY4NDQ0fQ.<redacted>`）与 `user` 信息，不含 `passwordHash`。
- `POST /api/auth/register` 注册新读者返回 `HTTP 201`（`role=READER`），使用新账号可立即登录成功；`reader_db.readers` 中 `admin`、`reader` 及新注册账号的 `hash_prefix` 均为 `$2a$10$`。

## 3. 网关鉴权

### 实现思路

- **网关统一鉴权与防伪造**：[JwtAuthGatewayFilter.java](../../../services/gateway-service/src/main/java/com/zjgsu/wch/gateway/filter/JwtAuthGatewayFilter.java) 仅放行 `/api/health`、`/actuator/**` 及 `POST /api/auth/login`、`POST /api/auth/register`；其余 `/api/**` 请求未带或携带无效/篡改/过期 Bearer JWT 一律返回 `HTTP 401 Unauthorized` 并附带 `WWW-Authenticate: Bearer`。
- **角色校验**：网关阻断非 `ADMIN` 用户访问写书目接口（`POST /api/books`）、副本写接口（`POST /api/copies/**`）、读者管理入口（`GET/POST /api/readers`）以及全馆借阅记录（`GET /api/loans`），越权返回 `HTTP 403 Forbidden`。
- **身份请求头剥离与覆盖**：对所有路由请求先删除客户端传入的 `X-Auth-User-Id`、`X-Auth-Username`、`X-Auth-Role`、`X-Internal-Token`、`X-Internal-Caller`，再注入可信 JWT 解析结果与共享 `X-Internal-Token`。
- **防止绕过网关直接访问下游**：
  1. 容器端口隔离：下游业务服务仅 `expose: ["8080"]`，宿主机无法直连。
  2. 内部信任令牌：`reader-service`、`book-service`、`loan-service` 的 `InternalTrustFilter` 校验 `X-Internal-Token`，缺失或错误即返回 `403`（`禁止绕过网关直接访问下游服务`）；`loan-service` 通过 [InternalFeignAuthInterceptor.java](../../../services/loan-service/src/main/java/com/zjgsu/wch/loan/config/InternalFeignAuthInterceptor.java) 为 OpenFeign 调用自动附加 `X-Internal-Token` 与 `X-Internal-Caller: loan-service`。
  3. 下游服务二次授权与归属校验：各服务控制器继续校验角色及资源归属（如普通读者不能读取他人 `/api/readers/{id}` 或代他人 `POST /api/loans`）。

### 运行命令与结果

```bash
# 未登录访问返回 401（即使伪造 X-Auth-Role: ADMIN）
curl -i http://127.0.0.1:8080/api/books -H 'X-Auth-Role: ADMIN'

# 同一 Docker 内网容器绕过网关直接访问下游服务，即使伪造身份头也返回 403
docker compose exec -T nacos curl -s -o /dev/null -w '%{http_code}\n' \
  -H 'X-Auth-Role: ADMIN' -H 'X-Auth-User-Id: 1' http://book-service:8080/api/books
```

- 未登录及携带伪造 `X-Auth-Role: ADMIN` 访问 `/api/books` 返回 `HTTP 401`。
- 普通读者（`READER`）携带自身 Token 访问 `GET /api/books`、`GET /api/readers/{selfId}`、`POST /api/loans`（本人）、`GET /api/loans/my`、`POST /api/loans/{selfLoanId}/return` 均返回 `200`/`201`（`POST /api/loans` 正确透传 `X-Book-Service-Instance: book-service-1`）。
- 普通读者访问 `POST /api/books`（即使附带伪造头 `X-Auth-Role: ADMIN`）、`GET /api/readers`、`POST /api/readers`、`GET /api/loans`、他人 `/api/readers/{adminId}` 及代他人借书均返回 `HTTP 403`。
- 同一 Docker 内网直接访问 `http://reader-service:8080/api/readers`、`http://book-service:8080/api/books`、`http://loan-service:8080/api/loans`（携带伪造身份头但无内部信任令牌）均返回 `HTTP 403`。

## 4. 测试脚本

### 实现思路

- 创建可重复执行的自动化验证脚本 [scripts/auth-test.sh](../../../scripts/auth-test.sh)：动态读取 Compose 映射端口，等待 Nacos 所有服务与网关健康就绪，对输出中的 JWT 签名段统一做 `<redacted>` 脱敏处理，任一断言失败即返回非零退出码。
- 同时为四个微服务编写并执行隔离的本地单元测试与安全 Web 集成测试（H2 + 本地随机端口 HTTP Stub / `HttpClient`）。

### 运行命令与结果

```bash
# 1. 各服务本地单元测试与安全测试（JDK 25）
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
(cd services/reader-service && ./mvnw test)
(cd services/book-service && ./mvnw test)
(cd services/loan-service && ./mvnw test)
(cd services/gateway-service && ./mvnw test)

# 2. 端到端网关与认证授权脚本（连续执行两次验证可重复性）
bash scripts/auth-test.sh
```

| 验证项 | 实测结果 | 覆盖内容 |
| --- | --- | --- |
| `reader-service` 单元测试 | 5 通过，0 失败/错误/跳过 | 读者持久化、BCrypt 哈希与 JWT 签发验签、注册与查重、防绕过 `403`、下游 RBAC |
| `book-service` 单元测试 | 3 通过，0 失败/错误/跳过 | 书目/副本流转、防绕过 `403`、管理员建书 `201`、读者越权建书 `403` |
| `loan-service` 单元测试 | 12 通过，0 失败/错误/跳过 | 第八周 11 项 OpenFeign/LoadBalancer/超时测试（含内部信任头传递校验）+ 防绕过与借阅归属权限测试 |
| `gateway-service` 单元测试 | 3 通过，0 失败/错误/跳过 | `/api/health` 与 `/actuator/health`、登录剥离伪造头、缺/篡改/过期 JWT 返回 `401`、四条路由与 RBAC `403`/`200` |
| `bash scripts/auth-test.sh` | 连续两次退出码 `0`（`ALL AUTH & GATEWAY CHECKS PASSED`） | 未登录 `401` -> 登录/注册拿 Token -> 4 路由 + 跨服务借还 `200`/`201` -> 越权/伪造头/篡改 JWT/端口隔离与内网直连拦截 `403`/`401` |
