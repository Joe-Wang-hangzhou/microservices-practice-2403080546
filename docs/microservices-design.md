# 图书借阅系统微服务设计（第八周）

## 单体到服务的映射

保留 `monolith/` 的原有实现。在根目录 `services/` 维护三个独立 Maven/Spring Boot 工程，基础包均为 `com.zjgsu.wch` 的子包，不共享 Repository。

| 单体模块 | 新服务/包 | 主机端口（容器端口） | 数据库/账号 | 拥有表与职责 |
| --- | --- | --- | --- | --- |
| Book、BookCopy、书目创建与副本状态变更 | book-service / com.zjgsu.wch.book | 18087、18089（8080，双实例） | book_db / book | books、book_copies；书目与实体馆藏副本管理 |
| BorrowRecord、借出与归还编排 | loan-service / com.zjgsu.wch.loan | 18088（8080） | loan_db / loan | loans；保存 readerId、copyId、借期和归还日期 |
| 原 readerName 字段及读者模块规划 | reader-service / com.zjgsu.wch.reader | 18086（8080） | reader_db / reader | readers；读者姓名和可用状态 |

读者服务是在单体按姓名借阅的基础上新增读者实体，不宣称原单体已有完整读者账户。旧库不做自动历史数据迁移，演示在三个新库中创建测试数据。预约、罚款、认证不在本周范围。

## 边界依据与数据所有权

图书服务将书目与馆藏副本放在同一边界内，因为创建书目同时新增副本，两者存在本地生命周期关系，可使用同库外键。`book-service`（`book-service-1`）与 `book-service-2` 两个无状态实例共同连接 `book_db`。借阅记录独立归借阅服务，跨服务仅保存 Long 类型的 readerId、copyId，不建立跨库外键，不直接读取其他库。每个服务使用单独 MySQL 容器、数据库及非 root 账号，只被授予本库权限。

三个工程均有自己的 pom.xml、src/、配置、Controller、Service 和测试，均提供 `/actuator/health`。根目录 compose.yaml 编排 Nacos 3.2.4、业务应用（含双实例 `book-service`）和三个数据库，每库独立命名卷，Nacos 数据也单独持久化。

## HTTP 调用与事务边界

1. 客户端在 reader-service 创建读者，在 book-service 创建书目及副本。
2. 请求 loan-service `POST /api/loans`，借阅服务通过 OpenFeign 客户端 `ReaderFeignClient` 发起 `GET /api/readers/{id}` 校验读者存在且 `active=true`。
3. 通过 OpenFeign 客户端 `BookFeignClient` 发起 `POST /api/copies/{id}/borrow`，经 Spring Cloud LoadBalancer 从 Nacos 发现的 `book-service` 两个实例中轮询选取一个处理。
4. 远端成功后，借阅服务保存本地 loans，返回 201（响应头附带 `X-Book-Service-Instance`）。
5. 归还时通过 `BookFeignClient` 调用 `POST /api/copies/{id}/return`，再更新 loans.returnedAt。

第八周由 OpenFeign + Spring Cloud LoadBalancer 取代了第七周的手工 `DiscoveryClient + RestTemplate` 逻辑；全程按服务名 `reader-service` / `book-service` 调用，不写死容器 IP。三个服务注册到 Nacos 默认 public 命名空间、LIBRARY_GROUP；注册中心地址和凭据通过环境变量注入。Feign 连接超时默认 2000ms、读取超时默认 3000ms（可通过 `CONNECT_TIMEOUT_MS`、`READ_TIMEOUT_MS` 覆盖）；无可用实例返回 503，缺失资源返回 404，状态冲突返回 409，连接失败、超时或依赖 5xx 返回 503；不会捕获错误后跳过校验继续写入本地记录。

同时关闭了 LoadBalancer 和 Feign 的自动重试，避免非幂等写操作（借出/归还）重复执行。若远端写操作发生读取超时，因为无法确认远端是否已提交事务，响应明确提示“远端写操作结果可能未知”。跨服务调用链路与详细异常边界见 [服务间通信设计](service-communication.md)。

## 架构图

```mermaid
flowchart LR
    Nacos[Nacos 3.2.4 / LIBRARY_GROUP]
    Reader -. 注册 .-> Nacos
    Book1 -. 注册 .-> Nacos
    Book2 -. 注册 .-> Nacos
    Loan -. 注册与发现 .-> Nacos
    Client[客户端 / e2e-test.sh] --> Reader[reader-service :18086]
    Client --> Book1[book-service :18087 / book-service-1]
    Client --> Book2[book-service-2 :18089 / book-service-2]
    Client --> Loan[loan-service :18088]
    Loan -->|OpenFeign GET 校验读者| Reader
    Loan -->|OpenFeign + LoadBalancer POST 借还副本| Book1
    Loan -->|OpenFeign + LoadBalancer POST 借还副本| Book2
    Reader --> ReaderDB[(reader_db / readers)]
    Book1 --> BookDB[(book_db / books, book_copies)]
    Book2 --> BookDB
    Loan --> LoanDB[(loan_db / loans)]
```
