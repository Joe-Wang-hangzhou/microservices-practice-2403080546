# 图书借阅系统微服务设计（第九周）

## 单体到服务的映射

保留 `monolith/` 的原有实现。在根目录 `services/` 维护四个独立 Maven/Spring Boot 工程（基础包均为 `com.zjgsu.wch` 的子包，不共享 Repository）：

| 模块 / 服务 | 包名 | 端口与网络暴露 | 数据库/账号 | 职责 |
| --- | --- | --- | --- | --- |
| gateway-service | com.zjgsu.wch.gateway | 宿主机 `8080` -> 容器 `8080` | 无数据库 | 统一 API 网关入口、动态路由（`lb://`）、JWT 验签、RBAC 鉴权、身份头防伪覆盖 |
| reader-service | com.zjgsu.wch.reader | 仅内网 `8080`（`expose`） | `reader_db` / `reader` | 读者管理、用户注册/登录、BCrypt 密码校验、HMAC-SHA JWT 签发与验签 |
| book-service (x2) | com.zjgsu.wch.book | 仅内网 `8080`（`expose`，双实例 `book-service-1` / `book-service-2`） | `book_db` / `book` | 书目与实体馆藏副本管理、副本借出与归还状态变更 |
| loan-service | com.zjgsu.wch.loan | 仅内网 `8080`（`expose`） | `loan_db` / `loan` | 借还编排、OpenFeign + LoadBalancer 跨服务调用与归属权校验 |

`book-service`（`book-service-1`）与 `book-service-2` 两个无状态实例共同连接 `book_db`。三个业务服务使用单独 MySQL 容器、数据库及非 root 账号，只在 Docker 内部 `backend` 网络暴露端口，外部客户端统一通过 `gateway-service:8080` 访问系统。

## 认证、网关路由与跨服务调用边界

1. 外部请求统一进入 `gateway-service`（`:8080`），网关先剥离客户端伪造的 `X-Auth-*` 与 `X-Internal-*` 请求头。
2. `POST /api/auth/login` 与 `POST /api/auth/register` 由网关附加 `X-Internal-Token` 后转发至 `lb://reader-service`；`reader-service` 使用 `BCryptPasswordEncoder` 校验密码哈希并签发 JWT。
3. 其余 `/api/**` 受保护接口需携带 `Authorization: Bearer <JWT>`：网关完成验签与角色检查后注入可信 `X-Auth-User-Id`、`X-Auth-Username`、`X-Auth-Role` 与 `X-Internal-Token`，通过 `lb://reader-service`、`lb://book-service`、`lb://loan-service` 路由至下游实例。
4. 下游服务通过 `InternalTrustFilter` 拒绝无有效 `X-Internal-Token` 的直连请求（`403`），并在控制器执行角色及数据归属校验。
5. `loan-service` 办理借还时通过 `InternalFeignAuthInterceptor` 自动附带 `X-Internal-Token` 与 `X-Internal-Caller: loan-service`，经 OpenFeign + Spring Cloud LoadBalancer 调用 `reader-service` 与双实例 `book-service`。超时、重试与异常边界仍沿用第八周设计（见 [服务间通信设计](service-communication.md)），安全架构详情见 [安全设计与网关鉴权](security.md)。

## 架构图

```mermaid
flowchart LR
    Client[客户端 / auth-test.sh] -->|统一入口 :8080 + JWT| GW[gateway-service :8080]
    Nacos[Nacos 3.2.4 / LIBRARY_GROUP]
    GW -. 注册与服务发现 .-> Nacos
    Reader -. 注册 .-> Nacos
    Book1 -. 注册 .-> Nacos
    Book2 -. 注册 .-> Nacos
    Loan -. 注册与发现 .-> Nacos
    GW -->|lb://reader-service + X-Internal-Token| Reader[reader-service 内网:8080]
    GW -->|lb://book-service + X-Internal-Token| Book1[book-service-1 内网:8080]
    GW -->|lb://book-service + X-Internal-Token| Book2[book-service-2 内网:8080]
    GW -->|lb://loan-service + X-Internal-Token| Loan[loan-service 内网:8080]
    Loan -->|OpenFeign + X-Internal-Token| Reader
    Loan -->|OpenFeign + LoadBalancer| Book1
    Loan -->|OpenFeign + LoadBalancer| Book2
    Reader --> ReaderDB[(reader_db / readers)]
    Book1 --> BookDB[(book_db / books, book_copies)]
    Book2 --> BookDB
    Loan --> LoanDB[(loan_db / loans)]
```
