# 第八周：服务通信与负载均衡

本周在个人图书借阅项目原仓库上实现第八周“服务通信与负载均衡”实践：将 `loan-service` 的跨服务调用从手工 `DiscoveryClient + RestTemplate` 改造为声明式 **OpenFeign + Spring Cloud LoadBalancer**，并将被调用方 `book-service` 扩展为双实例部署以验证客户端负载均衡。以下结果于 2026-11-28 在本机 JDK 25 与 Docker Compose 实测通过。

## 1. 选择一个跨服务业务流程

选择个人项目中最核心的跨服务业务流程：**图书借阅与归还**。

- **调用方**：`loan-service`（宿主机端口 `18088` -> 容器 `8080`）。
- **被调用方**：
  - `reader-service`（宿主机端口 `18086` -> 容器 `8080`）：在借出前校验读者存在且 `active=true`。
  - `book-service`（双实例：`book-service` 映射 `18087:8080`、`book-service-2` 映射 `18089:8080`，共享 `book_db`）：负责副本借出与归还状态变更。
- **调用链路与接口路径**（详见 [服务间通信设计](../../service-communication.md)）：
  1. 借书 `POST /api/loans` → `loan-service` 通过 OpenFeign 调用 `reader-service` `GET /api/readers/{id}` 校验读者状态。
  2. 读者校验通过后，通过 OpenFeign + LoadBalancer 调用 `book-service` `POST /api/copies/{id}/borrow` 标记副本 `borrowed=true`。
  3. 远端均成功后，`loan-service` 保存本地 `loans` 记录并返回 `HTTP 201`。
  4. 还书 `POST /api/loans/{id}/return` → `loan-service` 调用 `book-service` `POST /api/copies/{id}/return` 恢复 `borrowed=false`，随后更新本地 `loans.returnedAt` 并返回 `HTTP 200`。

## 2. 使用 OpenFeign

- **依赖与启用**：在 [loan-service/pom.xml](../../../services/loan-service/pom.xml) 引入由 Spring Cloud BOM `2025.1.0` 管理的 `spring-cloud-starter-openfeign` 与 `spring-cloud-starter-loadbalancer`（解析版本 `5.0.0`），并在 [LoanApplication.java](../../../services/loan-service/src/main/java/com/zjgsu/wch/loan/LoanApplication.java) 添加 `@EnableFeignClients`。
- **声明式接口（按服务名调用，不写死 IP）**：
  - [ReaderFeignClient.java](../../../services/loan-service/src/main/java/com/zjgsu/wch/loan/client/ReaderFeignClient.java)：`@FeignClient(name = "reader-service")`，声明 `GET /api/readers/{id}`。
  - [BookFeignClient.java](../../../services/loan-service/src/main/java/com/zjgsu/wch/loan/client/BookFeignClient.java)：`@FeignClient(name = "book-service")`，声明 `POST /api/copies/{id}/borrow` 与 `POST /api/copies/{id}/return`。
- **超时、重试与错误处理**：
  - [loan-service/src/main/resources/application.yml](../../../services/loan-service/src/main/resources/application.yml) 配置默认 `connect-timeout: 2000`、`read-timeout: 3000`、`logger-level: basic`，关闭 `spring.cloud.loadbalancer.cache.enabled` 与 `spring.cloud.loadbalancer.retry.enabled`（配合 Feign 默认 `Retryer.NEVER_RETRY` 避免非幂等写操作重复提交）。
  - [LibraryClient.java](../../../services/loan-service/src/main/java/com/zjgsu/wch/loan/service/LibraryClient.java) 捕获 `RetryableException` 与 `FeignException` 并转换为 `BusinessException`（由 `GlobalExceptionHandler` 返回 `ProblemDetail` JSON）：`404` 映射 `读者不存在` / `馆藏副本不存在`；`409` 映射 `读者不可借阅` / `副本状态冲突，无法完成操作`；无可用实例、连接拒绝、超时或下游 `5xx` 映射 `503`；其余 `4xx` 映射 `502`。
- **实测结果**：
  - `POST /api/loans`（有效 `readerId=6, copyId=6`）返回 `HTTP 201`，`loan-service` 日志输出 `Feign GET reader-service /api/readers/6 -> active=true` 与 `Feign POST book-service /api/copies/6/borrow -> instance=book-service-1`。
  - 重复借阅返回 `HTTP 409`（`{"detail":"副本状态冲突，无法完成操作","status":409,...}`）；不存在读者或副本返回 `HTTP 404`（`读者不存在` / `馆藏副本不存在`），且均未新增 `loans` 记录。

## 3. 负载均衡验证

- **双实例编排与实例标识**：
  - 更新根目录 [compose.yaml](../../../compose.yaml)，在原有 `book-service`（端口 `18087:8080`，`INSTANCE_ID=book-service-1`）基础上新增 `book-service-2`（端口 `18089:8080`，`INSTANCE_ID=book-service-2`），避免宿主机端口冲突，两实例均注册到 Nacos `public / LIBRARY_GROUP` 下的 `book-service`。
  - 在 `book-service` 新增 [InstanceIdentityFilter.java](../../../services/book-service/src/main/java/com/zjgsu/wch/book/config/InstanceIdentityFilter.java)，为响应注入 `X-Service-Instance` 头并在处理 `/api/**` 请求时输出 `Book instance [<id>] handling <METHOD> <URI>` 日志；`loan-service` 将命中的实例回传到响应头 `X-Book-Service-Instance` 并打印 `Feign POST book-service ... -> instance=...`。
- **运行命令**：

```bash
docker compose up -d --build
docker compose ps
python3 scripts/nacos_admin.py list
bash scripts/e2e-test.sh
```

- **实测结果**：
  - `nacos_admin.py list` 显示 `book-service` 的 `ipCount: 2`、`healthyInstanceCount: 2`（容器 IP `172.22.0.7:8080` 与 `172.22.0.8:8080`）。
  - 在一次 `e2e-test.sh` 执行中连续发起 5 次跨服务图书写请求（借出副本 6 -> 重复借出 6 -> 归还副本 6 -> 借出副本 7 -> 归还副本 7），响应头与容器日志均验证了轮询分发到两个实例：
    - `loan-service` 响应头观察到 `['book-service-1', 'book-service-1', 'book-service-2', 'book-service-1']`（其中第 2 次 409 冲突请求由 `book-service-2` 处理）。
    - `book-service-1` 日志：`Book instance [book-service-1] handling POST /api/copies/6/borrow`、`POST /api/copies/6/return`、`POST /api/copies/7/return`。
    - `book-service-2-1` 日志：`Book instance [book-service-2] handling POST /api/copies/6/borrow`、`POST /api/copies/7/borrow`。

## 4. 测试

### 4.1 单元测试与 Feign / 负载均衡测试

运行命令：

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
(cd services/reader-service && ./mvnw test)
(cd services/book-service && ./mvnw test)
(cd services/loan-service && ./mvnw test)
```

[LoanServiceTest.java](../../../services/loan-service/src/test/java/com/zjgsu/wch/loan/LoanServiceTest.java) 启动 3 个本地随机端口 `HttpServer` 桩（1 个 `reader-service`、2 个带不同 `X-Service-Instance` 标识的 `book-service`）并模拟 `DiscoveryClient`，直接驱动真实 OpenFeign + `RoundRobinLoadBalancer` 链路：

| 服务 | 通过用例数 | 主要覆盖场景 |
| --- | --- | --- |
| `reader-service` | 2（0 失败/错误/跳过） | 读者持久化、资源不存在异常 |
| `book-service` | 2（0 失败/错误/跳过） | 副本借出/归还状态流转、重复 ISBN 拒绝 |
| `loan-service` | 11（0 失败/错误/跳过） | OpenFeign 双实例轮询借还（`book1Calls=1`、`book2Calls=1`）、404/409 错误映射与阻断、503 依赖错误、空实例、连接拒绝、写操作读超时（`503` 且不重试 `book1Calls=1`）、依赖下线恢复 |

### 4.2 端到端脚本与依赖不可用验证

从仓库根目录运行：

```bash
bash scripts/e2e-test.sh
```

[scripts/e2e-test.sh](../../../scripts/e2e-test.sh) 依次完成：
1. 检查 Nacos 3 控制台（`HTTP 200`）、各服务在 Nacos 的健康实例数量（`book-service` 需 >= 2 个不同 `ip:port` 健康实例）及 4 个容器的 `/actuator/health`（均返回 `status=UP` 且 `X-Service-Instance` 分别为 `book-service-1` 与 `book-service-2`）。
2. 执行完整借阅与归还流程（正常 `201`/`200`、重复借阅 `409`、缺失读者与副本 `404`），校验 `X-Book-Service-Instance` 响应头及 `book-service`、`book-service-2`、`loan-service` 日志均真实命中双实例。
3. **依赖不可用与恢复验证**：停止 `book-service` 与 `book-service-2`，等待 Nacos 中 `book-service` 实例清空为 `[]` 后，使用有效参数发起 `POST /api/loans`（`{"readerId": 7, "copyId": 8}`），实测返回 `HTTP 503`（`{"detail":"依赖服务无可用实例：book-service","instance":"/api/loans","status":503,"title":"Service Unavailable"}`），`GET /api/loans` 记录条数保持 `7` 条不变，**确认未将调用失败当成业务成功**；随后在 `finally` 中重新启动两实例，恢复健康后再次借阅同一参数返回 `HTTP 201`（记录数 `7 -> 8`，副本 `borrowed=true`），最后归还收尾，脚本输出 `ALL E2E CHECKS PASSED`（退出码 `0`）。

### 4.3 写操作超时说明

借出（`POST /api/copies/{id}/borrow`）与归还（`POST /api/copies/{id}/return`）均为非幂等写操作。如果调用方在发出请求后发生读取超时（`read-timeout`），请求可能已经到达 `book-service` 并完成数据库提交，只是响应尚未传回调用方。因此：
- 写操作超时后的远端状态**结果可能未知**（`LibraryClient` 返回 `HTTP 503`，提示“调用 book-service 超时，远端写操作结果可能未知”），不能将其视为必然失败，也不会继续保存本地 `loans` 记录。
- 工程上已禁用 LoadBalancer 与 Feign 的自动重试，避免超时后重复执行写操作。
