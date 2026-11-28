# 服务间通信设计（第八周）

本文档说明图书借阅系统的跨服务同步通信链路、OpenFeign 客户端配置、客户端负载均衡与异常边界。

## 1. 跨服务业务流程

选择个人项目中最核心的跨服务业务流程：**图书借阅与归还**。

- **调用方**：`loan-service`（`18088 -> 8080`），通过 OpenFeign + Spring Cloud LoadBalancer 按服务名发起同步 HTTP 调用。
- **被调用方**：
  - `reader-service`（`18086 -> 8080`）：校验读者是否存在及账号是否处于可借阅状态。
  - `book-service`（双实例：`book-service` `18087 -> 8080` 与 `book-service-2` `18089 -> 8080`，共享 `book_db`）：执行馆藏副本借出与归还状态变更。

### 接口路径与调用关系

| 业务动作 | 调用方入口 | 远端被调用方 | 远端接口路径 | 作用 |
| --- | --- | --- | --- | --- |
| 借书（第 1 步） | `POST /api/loans` | `reader-service` | `GET /api/readers/{id}` | 校验读者存在且 `active=true` |
| 借书（第 2 步） | `POST /api/loans` | `book-service` | `POST /api/copies/{id}/borrow` | 校验副本存在且未借出，标记 `borrowed=true` |
| 借书（第 3 步） | `loan-service` 本地 | `loan_db` | `loans` 表写入 | 远端均成功后保存借阅记录并返回 `201` |
| 还书（第 1 步） | `POST /api/loans/{id}/return` | `book-service` | `POST /api/copies/{id}/return` | 将副本状态恢复为 `borrowed=false` |
| 还书（第 2 步） | `loan-service` 本地 | `loan_db` | `loans` 表更新 | 设置 `returnedAt` 并返回 `200` |

## 2. 跨服务调用链路图

```mermaid
sequenceDiagram
    autonumber
    actor Client as 客户端 / e2e-test.sh
    participant Loan as loan-service (:18088)
    participant LB as Spring Cloud LoadBalancer
    participant Nacos as Nacos 3 (LIBRARY_GROUP)
    participant Reader as reader-service (:18086)
    participant Book1 as book-service-1 (:18087)
    participant Book2 as book-service-2 (:18089)

    Note over Reader,Book2: 各服务启动后注册到 Nacos (public / LIBRARY_GROUP)
    Client->>Loan: POST /api/loans {readerId, copyId}
    Loan->>LB: ReaderFeignClient.findReader(readerId)
    LB->>Nacos: 获取 reader-service 可用实例
    LB->>Reader: GET /api/readers/{id}
    Reader-->>Loan: 200 OK {id, name, active}
    alt 读者不存在(404)或不可借(active=false)
        Loan-->>Client: 404 / 409 (中止借阅，不调用 book-service，不写 loans)
    else 读者校验通过
        Loan->>LB: BookFeignClient.borrowCopy(copyId)
        LB->>Nacos: 获取 book-service 实例列表 [book-service-1, book-service-2]
        alt 轮询选中实例 1
            LB->>Book1: POST /api/copies/{id}/borrow
            Book1-->>Loan: 200 OK + Header X-Service-Instance: book-service-1
        else 下一次请求轮询选中实例 2
            LB->>Book2: POST /api/copies/{id}/borrow
            Book2-->>Loan: 200 OK + Header X-Service-Instance: book-service-2
        end
        Loan->>Loan: 保存借阅记录到 loan_db
        Loan-->>Client: 201 Created + Header X-Book-Service-Instance
    end

    Client->>Loan: POST /api/loans/{id}/return
    Loan->>LB: BookFeignClient.returnCopy(copyId)
    LB->>Book2: POST /api/copies/{id}/return (按轮询分发)
    Book2-->>Loan: 200 OK + Header X-Service-Instance
    Loan->>Loan: 更新 loans.returnedAt
    Loan-->>Client: 200 OK + Header X-Book-Service-Instance
```

## 3. OpenFeign 与负载均衡配置

- **声明式客户端**：
  - [ReaderFeignClient.java](../../services/loan-service/src/main/java/com/zjgsu/wch/loan/client/ReaderFeignClient.java)：`@FeignClient(name = "reader-service")`
  - [BookFeignClient.java](../../services/loan-service/src/main/java/com/zjgsu/wch/loan/client/BookFeignClient.java)：`@FeignClient(name = "book-service")`
  - 入口 [LoanApplication.java](../../services/loan-service/src/main/java/com/zjgsu/wch/loan/LoanApplication.java) 启用 `@EnableFeignClients`，全程按服务名寻址，不写死任何容器 IP 或端口。
- **实例标识与负载均衡**：
  - `book-service` 通过 [InstanceIdentityFilter.java](../../services/book-service/src/main/java/com/zjgsu/wch/book/config/InstanceIdentityFilter.java) 为响应写入 `X-Service-Instance` 响应头，并在处理 `/api/**` 请求时输出 `Book instance [<id>] handling <METHOD> <URI>` 日志。
  - `loan-service` 使用 `spring-cloud-starter-loadbalancer` 默认轮询策略（`RoundRobinLoadBalancer`）在 `book-service-1` 与 `book-service-2` 间分发请求，并通过 `X-Book-Service-Instance` 响应头与 `Feign POST book-service ... -> instance=...` 日志回传实际命中的实例。
- **超时与重试策略**（[application.yml](../../services/loan-service/src/main/resources/application.yml)）：
  - `connect-timeout`: 默认 `2000ms`（可通过 `CONNECT_TIMEOUT_MS` 覆盖）
  - `read-timeout`: 默认 `3000ms`（可通过 `READ_TIMEOUT_MS` 覆盖）
  - 关闭 LoadBalancer 重试（`spring.cloud.loadbalancer.retry.enabled: false`），Feign 默认使用 `Retryer.NEVER_RETRY`，防止非幂等写操作（借出/归还）重复提交。
  - 关闭 LoadBalancer 本地缓存（`spring.cloud.loadbalancer.cache.enabled: false`），以便被调用实例上下线后调用方能及时感知实例集合变化。

## 4. 失败处理与写操作超时边界

`LibraryClient` 将远端失败统一映射为清晰的 `BusinessException`（由 `GlobalExceptionHandler` 输出 RFC 7807 `ProblemDetail` JSON）：

| 失败场景 | 捕获异常 / 状态 | 返回 HTTP 状态码 | 业务状态与错误语义 |
| --- | --- | --- | --- |
| 读者或副本不存在 | `FeignException` (`404`) | `404 Not Found` | `读者不存在` / `馆藏副本不存在`；不写入 `loans` |
| 读者不可借或副本已借出/已归还 | `FeignException` (`409`) | `409 Conflict` | `读者不可借阅` / `副本状态冲突，无法完成操作`；不写入 `loans` |
| 注册中心无可用实例 | `FeignException` (`503` 且含无实例提示) | `503 Service Unavailable` | `依赖服务无可用实例：<service>`；不写入 `loans` |
| 连接拒绝或下游 5xx | `RetryableException` / `FeignException` (`5xx`) | `503 Service Unavailable` | `依赖服务不可用：<service>` 或 `依赖服务不可用或响应异常：<service>`；不写入 `loans` |
| 远端写操作读超时 | `RetryableException`（原因链含 `SocketTimeoutException` / `HttpTimeoutException`） | `503 Service Unavailable` | `调用 book-service 超时，远端写操作结果可能未知`；不写入 `loans` 且不自动重试 |

### 写操作超时后的结果不确定性

当 `POST /api/copies/{id}/borrow` 或 `POST /api/copies/{id}/return` 发生读取超时（Read Timeout）时，请求报文可能已经到达 `book-service` 并在 `book_db` 中完成提交，只是响应未能在 `read-timeout` 内回到 `loan-service`。因此：

1. 写操作超时**不能等价于“远端一定失败”**，远端副本状态可能已变更，也可能未执行，结果处于**未知**状态。
2. 禁止对非幂等写接口配置自动重试，否则在“远端已成功但响应超时”的场景下会触发重复借出或无意义的冲突错误。
3. 本阶段如发生写操作超时，`loan-service` 返回 `503` 并明确提示“远端写操作结果可能未知”，不贸然写入本地 `loans` 记录，人工或后续异步对账/幂等键机制再负责状态对齐。
