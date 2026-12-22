# 图书借阅系统

本项目是“微服务开发与实践”课程持续演进的图书借阅项目，沿用原仓库。当前已完成第十二周 **服务扩容与数据一致性**：围绕 `reader-service` 验证多实例水平扩容、单实例停机故障切换与缩容后的共享数据库一致性，保留第十一周基于 RabbitMQ 的 **异步消息** 借阅提醒，以及第十周的 Nacos 配置管理与第九周的统一网关、JWT/RBAC 鉴权和下游防绕过保护。

## 第十二周：服务扩容与数据一致性

本周选择 `reader-service`（读者管理服务）作为无状态应用层水平扩容对象，所有读写请求统一经 `gateway-service`（`lb://reader-service`）基于 Nacos 动态服务发现分发，多实例共享同一个 `reader-db`（MySQL 8.4.11，`reader_db`，持久化卷 `reader_data`）。详细方案、实测数据与复盘见 [第十二周记录](docs/homework/week-12/index.md)。

- **多实例配置与实例识别**：[compose.yaml](compose.yaml) 中 `reader-service` 不固定 `container_name`、不绑定宿主机端口（仅 `expose: ["8080"]`），也不写死 `INSTANCE_ID`；配合 [application.yml](services/reader-service/src/main/resources/application.yml) 中的 `app.instance-id`（默认取容器 `HOSTNAME`）与新增的 [InstanceIdentityFilter.java](services/reader-service/src/main/java/com/zjgsu/wch/reader/config/InstanceIdentityFilter.java)，自动在响应头返回 `X-Service-Instance` 并在 `/api/**` 请求时记录实例日志。
- **四阶段自动化验证**：新增 [scripts/scaling-test.sh](scripts/scaling-test.sh)，依次验证单实例基线创建、扩容至 2 实例后的跨实例一致读取、停止原实例后的故障切换读写，以及恢复并缩容回 1 实例后的数据完整性。脚本不清空已有业务数据，使用 `W12-<8位随机标识>` 区分实验记录，不输出密码或 Token。

```bash
# 构建并水平扩容 reader-service 至 2 个实例，检查容器与 Nacos 注册实例
docker compose up -d --build reader-service
docker compose up -d --scale reader-service=2 --no-recreate
docker compose ps reader-service reader-db gateway-service nacos
python3 scripts/nacos_admin.py list

# 运行第十二周四阶段扩容、停机故障切换与缩容端到端验证
bash scripts/scaling-test.sh
```

## 第十一周：异步消息

本周引入 RabbitMQ 实现借阅成功后的异步读者提醒，将借阅核心链路与提醒持久化解耦。事件结构与失败处理设计见 [异步消息设计说明](docs/messaging.md)，实测记录与截图见 [第十一周记录](docs/homework/week-11/index.md)。

- **事件与消息拓扑**：`loan-service` 在借阅事务提交后通过 [LoanEventPublisher.java](services/loan-service/src/main/java/com/zjgsu/wch/loan/messaging/LoanEventPublisher.java)（`@TransactionalEventListener`）向持久化 Direct Exchange `library.loan.events` 发送 [LoanCreated.java](services/loan-service/src/main/java/com/zjgsu/wch/loan/messaging/LoanCreated.java)（Routing Key `loan.created`）；`reader-service` 通过 [LoanReminderConsumer.java](services/reader-service/src/main/java/com/zjgsu/wch/reader/messaging/LoanReminderConsumer.java) 消费持久化队列 `library.reader.loan-reminders` 并将提醒写入 `loan_reminder` 表，由 [LoanReminderController.java](services/reader-service/src/main/java/com/zjgsu/wch/reader/messaging/LoanReminderController.java) 提供 `GET /api/readers/{readerId}/reminders` 查询接口（沿用网关鉴权与角色权限校验）。
- **Broker 与可靠性机制**：[compose.yaml](compose.yaml) 新增 `rabbitmq:4.3.6-management`（持久化卷 `rabbitmq_data`，AMQP `5672` 与管理端口 `15672` 仅绑定 `127.0.0.1`，管理界面 `http://127.0.0.1:15672`，凭据可通过 `RABBITMQ_USER` / `RABBITMQ_PASSWORD` 配置）。消息采用 JSON 与持久化投递并启用 publisher confirm；消费端以 `eventId` 去重，异常时最多重试 2 次（共处理 3 次），仍失败则经死信交换机 `library.loan.dead`（Routing Key `loan.failed`）进入失败队列 `library.reader.loan-reminders.failed`。

```bash
# 构建并启动全部服务（含 RabbitMQ）
docker compose up -d --build
docker compose ps

# 运行第十一周异步消息端到端验证（登录、建书借阅、轮询校验提醒并归还演示借阅）
bash scripts/message-test.sh

# 查看生产与消费日志（LOAN_EVENT_SENT / LOAN_EVENT_CONSUMED）
docker compose logs --since 5m loan-service reader-service | grep LOAN_EVENT

# 运行相关服务单元测试（JDK 25）
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
(cd services/loan-service && ./mvnw test)
(cd services/reader-service && ./mvnw test)
```

## 第十周：配置管理与部署

四个服务现已接入 Nacos Config。集中管理共享连接池参数、日志级别、JWT 有效期、Feign 超时、网关 HTTP 超时和借阅期限。配置详情见 [配置管理说明](docs/configuration.md)，本周结果和截图见 [第十周记录](docs/homework/week-10/index.md)。

```bash
# 已有 .env 时保留；首次运行才复制，并填写本地密码和随机密钥
cp -n .env.example .env
# .env 中 APP_ENV=dev；NACOS_NAMESPACE 留空时自动得到 library-dev
# 先启动 Nacos（已初始化过管理员时不要再次 init）
docker compose up -d nacos
# 首次安装 Nacos 时，等待 healthy 后执行：python3 scripts/nacos_admin.py init
python3 scripts/nacos_config.py init
# init 创建 dev/test/prod 配置；已有远端配置保留，不覆盖
docker compose up -d --build
python3 scripts/nacos_config.py list
bash scripts/config-test.sh
bash scripts/auth-test.sh
```

`DB_PASSWORD`、`MYSQL_ROOT_PASSWORD`、`NACOS_PASSWORD`、`NACOS_AUTH_TOKEN`、`NACOS_AUTH_IDENTITY_VALUE`、`JWT_SECRET`、`INTERNAL_SERVICE_TOKEN` 只在本地 `.env` 设置，Compose 将它们作为环境变量注入。JWT/Nacos 签名密钥可用 `openssl rand -base64 48` 生成，内部调用令牌可用 `openssl rand -hex 24` 生成。不要把真实值复制到截图、Git 或 Nacos 示例配置中。已有数据库和 Nacos 的密码应保持一致。

默认开发环境的配置与注册信息都在 `library-dev / LIBRARY_GROUP`；同一 Data ID 在 `library-test` 和 `library-prod` 有独立内容。切换方法、配置优先级和刷新边界见 `docs/configuration.md`。验证脚本会创建演示书目和借阅，检查 30→14 天刷新、旧记录不变、命名空间隔离和容器未重启，最后恢复原配置并归还演示图书。

## 第九周：API 网关与认证授权

安全架构、认证流程与网关路由表见 [安全架构与网关鉴权设计](docs/security.md)，微服务设计见 [微服务设计](docs/microservices-design.md)，本周实现与实测结果见 [第九周记录](docs/homework/week-09/index.md)。

### 测试账号与角色

以下测试账号在 `reader-service` 启动时由 [AuthAccountInitializer.java](services/reader-service/src/main/java/com/zjgsu/wch/reader/config/AuthAccountInitializer.java) 使用预计算的 BCrypt 哈希自动初始化（代码与数据库均不保存明文密码）：

| 用户名 | 演示密码 | 角色 | 姓名 | 主要权限说明 |
| --- | --- | --- | --- | --- |
| `admin` | `Admin@123456` | `ADMIN` | 系统管理员 | 可访问全部查询、新增书目、管理/查看全部读者、查看全馆借阅记录 |
| `reader` | `Reader@123456` | `READER` | 普通读者 | 可查询书目与副本、查看个人信息、查询本人借阅（`/api/loans/my`）及为本人办理借还；访问管理接口返回 `403` |

也可通过公开接口 `POST /api/auth/register` 注册新读者账号，新账号默认分配 `READER` 角色。

### 启动与验证

环境准备见 `.env.example`（除原有 DB 与 Nacos 配置外，新增 `GATEWAY_PORT`、`JWT_SECRET`、`JWT_ISSUER`、`JWT_EXPIRATION_SECONDS`、`INTERNAL_SERVICE_TOKEN`；密钥仅保存于被 Git 忽略的 `.env`）。

```bash
# 构建并启动全部服务（含 gateway-service）
docker compose up -d --build
docker compose ps

# 查看 Nacos 注册实例（4 个服务、book-service 为 2 个健康实例）
python3 scripts/nacos_admin.py list

# 运行第九周自动化鉴权测试脚本（覆盖未登录、登录/注册、携 Token 跨服务调用、越权/伪造头/绕过拦截）
bash scripts/auth-test.sh
```

| 服务 | 宿主机暴露端口 | 容器端口 / 网络访问策略 |
| --- | --- | --- |
| gateway-service | `8080` | `8080`（统一对外入口，支持 `/api/health` 与 `/actuator/health`） |
| reader-service | 无（仅内网） | `8080`（`expose`，需携带有效 `X-Internal-Token`） |
| book-service (x2) | 无（仅内网） | `8080`（`expose`，双实例 `book-service-1` / `book-service-2`，需携带有效 `X-Internal-Token`） |
| loan-service | 无（仅内网） | `8080`（`expose`，需携带有效 `X-Internal-Token`） |
| Nacos 3 控制台 / API | `127.0.0.1:18080` / `18848` / `19848` | `8080` / `8848` / `9848` |

停止环境请用 `docker compose down`，不要加 `-v`。

### 第九周各服务单元测试

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
(cd services/reader-service && ./mvnw test)
(cd services/book-service && ./mvnw test)
(cd services/loan-service && ./mvnw test)
(cd services/gateway-service && ./mvnw test)
```

## 第八周：服务通信与负载均衡

跨服务调用链路图与边界说明见 [服务间通信设计](docs/service-communication.md)，微服务设计见 [微服务设计](docs/microservices-design.md)，本周实现与实测结果见 [第八周记录](docs/homework/week-08/index.md)。

### 启动与验证

环境准备同第七周（`.env` 保留本地密码与 Nacos 凭据；首次部署前已初始化 Nacos 管理员）。根目录 [compose.yaml](compose.yaml) 已增加 `book-service-2`（宿主机端口 `18089`，`INSTANCE_ID=book-service-2`），与 `book-service`（宿主机端口 `18087`，`INSTANCE_ID=book-service-1`）共同以 `book-service` 注册到 Nacos：

```bash
# 构建并启动全部服务（含两个 book-service 实例）
docker compose up -d --build
docker compose ps

# 查看 Nacos 注册实例（book-service 应显示 2 个 healthy 实例）
python3 scripts/nacos_admin.py list

# 从仓库根目录运行第八周端到端验证（含借还、双实例负载均衡验证、404、依赖不可用 503 与恢复）
bash scripts/e2e-test.sh
```

| 用途 | 宿主机端口 | 容器端口 / 实例标识 |
| --- | --- | --- |
| Nacos 3 控制台 | 18080 | 8080 |
| Nacos HTTP API | 18848 | 8848；业务容器使用 `nacos:8848` |
| Nacos SDK gRPC | 19848 | 9848 |
| reader-service | 18086 | 8080 |
| book-service (实例 1) | 18087 | 8080 / `book-service-1` |
| book-service-2 (实例 2) | 18089 | 8080 / `book-service-2` |
| loan-service | 18088 | 8080 |

端到端验证同时检查响应头 `X-Book-Service-Instance` 与两个图书实例容器的 `InstanceIdentityFilter` 日志，确保跨服务调用真实命中 `book-service-1` 与 `book-service-2`。停止环境请用 `docker compose down`，不要加 `-v`。

### 各服务单元测试

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
(cd services/reader-service && ./mvnw test)
(cd services/book-service && ./mvnw test)
(cd services/loan-service && ./mvnw test)
```

## 第七周：服务注册与发现

服务设计见 [微服务设计](docs/microservices-design.md)，本周实现与实测结果见 [第七周记录](docs/homework/week-07/index.md)。

### 首次初始化与启动

需要 Docker Compose 与 Python 3。本机运行 Maven 测试另需 JDK 25。

```bash
# 从仓库根目录执行；已有 .env 时保留，不要覆盖
cp -n .env.example .env
```

编辑本地 `.env`：将 DB_PASSWORD、MYSQL_ROOT_PASSWORD、NACOS_PASSWORD、NACOS_AUTH_TOKEN、NACOS_AUTH_IDENTITY_VALUE 的占位值换成自己的值。已使用过数据库时保留原密码。NACOS_USERNAME 使用 `nacos`；Token 密钥可用 `openssl rand -base64 48` 生成，identity value 可用 `openssl rand -hex 24` 生成。密钥只保存在被 Git 忽略的 `.env`，不要在截图中展示。

```bash
# 第一次只启动 Nacos；等待 STATUS 显示 healthy
# 若 Docker Desktop 未启动，可先执行 docker desktop start
 docker compose up -d nacos
 docker compose ps nacos
# 仅首次初始化执行；从 Compose 配置读取密码，输出不含密码或 Token
 python3 scripts/nacos_admin.py init
# 管理员初始化完成后再启动业务服务与数据库；构建时会执行各服务测试
 docker compose up -d --build
 docker compose ps
 python3 scripts/nacos_admin.py list
 bash scripts/smoke-test.sh
```

已经初始化的环境只需 `docker compose up -d --build`，无需重新初始化管理员。`init` 失败时检查 Nacos 是否 healthy、是否已经初始化，以及 `.env` 是否与持久化的密码一致，不要删除数据卷来重置密码。

控制台：`http://localhost:18080/`。使用 `.env` 中的 Nacos 账号密码登录，选择默认 public 命名空间和 `LIBRARY_GROUP`。运行 `python3 scripts/nacos_admin.py list` 可在终端查看服务列表、实例 IP/端口和健康标志，无需输出凭据。

| 用途 | 宿主机端口 | 容器端口 / 地址 |
| --- | --- | --- |
| Nacos 3 控制台 | 18080 | 8080 |
| Nacos HTTP API | 18848 | 8848；业务容器使用 `nacos:8848` |
| Nacos SDK gRPC | 19848 | 9848 |
| reader-service | 18086 | 8080 |
| book-service | 18087 | 8080 |
| loan-service | 18088 | 8080 |

Nacos 三个发布端口仅绑定 `127.0.0.1`，不暴露到公网。采用 18848/19848 避免本机既有 8848/9848 冲突；本机 SDK 的 gRPC 端口须为 HTTP 端口 + 1000。控制台独立使用 8080，不能使用旧的 `8848/nacos` 控制台地址。`.env` 可调整发布端口，脚本读取 Compose 实际映射。

Nacos 使用独立的 `nacos_data` 和 `nacos_logs` 命名卷；三个 MySQL 保留原有独立卷、数据库、账号与数据归属。Compose 项目名继续使用 `library-week05`，目的是沿用既有数据库卷，名称不表示当前作业周次。停止环境用 `docker compose down`，不要加 `-v`。

### 服务发现与异常验证

三个服务分别以 `reader-service`、`book-service`、`loan-service` 注册；默认命名空间为 public，分组为 `LIBRARY_GROUP`，与课堂选课系统的 COURSE_GROUP 分开。服务端地址、账号、密码、namespace 和 group 都通过环境变量注入。如改用自定义命名空间，先在 Nacos 创建，再把实际 Namespace ID 填入 `NACOS_NAMESPACE`。

`POST /api/loans` 先发现 reader-service 校验读者，再发现 book-service 借出副本，最后保存借阅记录；归还同样发现 book-service。每个 HTTP 操作重新查询 DiscoveryClient 的当前实例，选第一个实例的 URI 发送请求，日志中的 `Discovery HTTP` 会显示实际地址。已移除 READER_SERVICE_URL / BOOK_SERVICE_URL 等固定依赖地址。连接超时 2000ms、读取超时 3000ms；无实例、连接失败、超时或依赖服务错误返回 503，资源不存在保留 404，业务冲突保留 409，失败不绕过校验保存本地记录。

```bash
# 检查实际控制台地址、三个服务的实例和健康接口，以及正常借阅/归还/404/409
bash scripts/smoke-test.sh
# 额外停止 book-service，验证实例消失、503、记录数不变，再恢复并验证借阅 201
# 该命令会创建演示数据，成功后归还演示副本；停止依赖后会在 finally 中重新启动
bash scripts/smoke-test.sh --unavailable
# 查看真实的发现地址和 HTTP 路径
 docker compose logs --no-color loan-service | grep 'Discovery HTTP'
```

脚本任一检查失败返回非零，正常全部通过返回 0。它不会把“控制台可打开”当成业务调用成功。完整请求体、状态码和数据变化会输出到终端。Nacos API 查询只用于验证；业务服务直接通过 DiscoveryClient 寻址，不依赖该 Python 工具。

### 各服务测试

测试使用 H2，关闭 Nacos Discovery 和自动注册；借阅测试模拟 DiscoveryClient 返回的实例，并使用本地随机端口 HTTP stub，不连接真实 Nacos、MySQL 或其他业务服务。

```bash
# macOS 如默认 JDK 不是 25，先执行
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
# 从根目录进入每个服务运行；括号使当前终端目录保持不变
(cd services/reader-service && ./mvnw test)
(cd services/book-service && ./mvnw test)
(cd services/loan-service && ./mvnw test)
```

依赖采用 Spring Boot 4.0.8、Spring Cloud BOM 2025.1.0、Spring Cloud Alibaba BOM 2025.1.0.0；Nacos Client 由 Alibaba BOM 管理（解析版本 3.1.1），不单独覆盖。只引入 Discovery Starter，没有引入 Config Starter。该组合已通过构建与运行验证。

SDK 连接存活表示客户端与注册中心可通信；Nacos 实例状态反映注册和可用实例；Actuator `/actuator/health` 反映应用及数据库等健康指标。三者不能互相替代，也不能假设 Actuator DOWN 会自动摘除 Nacos 实例。服务发现不消除跨服务写操作部分成功的事务窗口，本周不引入自动补偿或分布式事务。

API、业务规则和原数据归属保留；预约、罚款、认证仍为后续规划。第六周历史记录见 [第六周记录](docs/homework/week-06/index.md)，第五周单体编排保留在 `compose.week05.yaml`。

## 第五周：Docker 容器化

在仓库根目录执行，镜像内使用 Maven 和 Java 25 完成构建，本机只需 Docker Compose。

```bash
cp .env.example .env
# 编辑 .env，将两个 replace-with 开头的密码占位符换成本地密码
# 已配置过 .env 时不要再次覆盖
 docker build -t library-monolith:week05 ./monolith
 docker compose -f compose.week05.yaml up -d --build
 docker compose -f compose.week05.yaml ps
 docker compose -f compose.week05.yaml logs --tail=30 app
```

应用通过共享 backend 网络中的 `mysql:3306` 连接 MySQL 8.4.11。数据库健康后才启动应用。
连接地址、用户和密码由环境变量注入；`.env` 不进入 Git。命名卷 `mysql_data` 挂载 `/var/lib/mysql`。
默认映射 `18085:8080`，可在 `.env` 修改 APP_PORT。

等到启动日志出现 Started 后执行：

```bash
curl -i http://localhost:18085/actuator/health
curl -i -X POST http://localhost:18085/api/books \
  -H 'Content-Type: application/json' \
  -d '{"title":"Docker容器化实践","author":"王超浩","isbn":"W05-20261022"}'
curl -i http://localhost:18085/api/books
```

创建返回 201；相同 ISBN 重复创建返回 409，重新演示时更换 ISBN。记录创建响应的 id，查询 `/api/books/实际ID`。

```bash
docker compose -f compose.week05.yaml down
docker compose -f compose.week05.yaml up -d
# 等待应用启动后，使用原来的 ID 查询同一记录
curl -i http://localhost:18085/api/books/1
# 停止应用和数据库（保留数据卷）
docker compose -f compose.week05.yaml down
```

最后的 `/1` 仅适用于创建响应 ID 为 1 的情况。不要使用 `down -v`，它会删除命名数据卷。
第五周过程与证据见 [第五周记录](docs/homework/week-05/index.md)。

## 运行说明

### 环境与 MySQL

- Java 25、Spring Boot 4.0.8、Maven Wrapper；基础包名 `com.zjgsu.wch`。
- macOS 可安装课程示例推荐版本：`brew install mysql@8.4`，再执行 `brew services start mysql@8.4`。
- 用本地管理员账号进入 MySQL 后执行以下 SQL，将示例密码换成自己的本地密码，不提交密码到 GitHub：

```sql
CREATE DATABASE IF NOT EXISTS library_db CHARACTER SET utf8mb4;
CREATE USER IF NOT EXISTS 'library'@'localhost' IDENTIFIED BY 'choose-local-password';
GRANT ALL PRIVILEGES ON library_db.* TO 'library'@'localhost';
```

### 启动与测试

```bash
# 在仓库根目录执行；本机默认 Java 21 时需要选用已安装的 Java 25
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
cd monolith
./mvnw test
export DB_PASSWORD='choose-local-password'
./mvnw spring-boot:run
```

默认 JDBC URL 为 `jdbc:mysql://localhost:3306/library_db`，用户名 `library`。
可用 `DB_URL`、`DB_USER`、`DB_PASSWORD`、`SERVER_PORT` 环境变量覆盖。
Windows 使用 `mvnw.cmd`，并在 PowerShell 中设置 `$env:DB_PASSWORD`。
测试使用 H2，无需启动 MySQL；新增 Repository、Service 和 API 测试，测试数据由代码自动准备。

应用首次启动建表后，可在仓库根目录导入可重复执行的示例数据：

```bash
mysql -u library -p library_db < monolith/scripts/init.sql
```

### 可直接执行的请求示例

```bash
# 两个查询可直接运行；先导入 init.sql 后可以借阅固定示例副本 1001
curl -i http://localhost:8080/api/books
curl -i http://localhost:8080/api/copies
curl -i -X POST http://localhost:8080/api/borrows \
  -H 'Content-Type: application/json' \
  -d '{"copyId":1001,"readerName":"王超浩"}'
curl -i http://localhost:8080/api/borrows
```

借出成功返回 201；同一副本未归还时再次借出返回 409。归还时将下方 `BORROW_ID` 换成借出响应中的 id：

```bash
curl -i -X POST http://localhost:8080/api/borrows/BORROW_ID/return
```

| 方法与路径 | 用途 | 成功状态 |
| --- | --- | --- |
| POST /api/books | 创建书目并自动创建一个副本 | 201，Location 指向书目详情 |
| GET /api/books | 书目列表 | 200 |
| GET /api/books/{id} | 书目详情 | 200 |
| GET /api/copies | 副本列表及借出状态 | 200 |
| POST /api/borrows | 办理借出 | 201，Location 指向借阅详情 |
| GET /api/borrows | 借阅记录列表 | 200 |
| GET /api/borrows/{id} | 借阅详情 | 200 |
| POST /api/borrows/{id}/return | 办理归还 | 200 |

非法请求返回 400；资源不存在返回 404；重复 ISBN、重复借出、重复归还返回 409。
保留 `/api/hello` 与 `/actuator/health`。数据库表和约束见 [数据库设计](docs/database.md)，实际验证见 [第四周记录](docs/homework/week-04/index.md)。

### 当前边界

本周读者通过姓名记录，借期 30 天。未实现读者账户、预约、罚款、登录权限或多请求并发抢借保障。
以下业务背景与功能模块保留为项目整体规划，不能视为全部已实现。

## 目录结构

```text
.
├── README.md
├── docs/
│   ├── project-proposal.md   # 选题与本周范围
│   └── homework/week-0X/     # 每周作业记录与截图
└── monolith/                 # Spring Boot 单体工程（Maven）
```

## 业务背景

面向小型图书馆的日常借阅管理，解决人工记录图书借还时容易出现的库存不清、借阅记录难以追踪、预约顺序不明确和逾期费用统计不便等问题。系统统一记录馆藏、读者、借还、预约和罚款信息，帮助读者了解图书是否可借，帮助管理员处理借还和异常情况。

## 目标用户与项目目标

| 用户角色 | 主要需求 | 计划提供的能力 |
| --- | --- | --- |
| 读者 | 查找图书、了解可借情况、查看借阅期限 | 图书查询、个人借阅记录、预约及取消预约、罚款记录查询 |
| 图书管理员 | 管理馆藏、办理借还、处理预约和逾期 | 图书及馆藏副本管理、读者管理、借出与归还登记、预约分配、罚款登记与缴纳确认 |
| 系统管理员 | 管理工作人员账号和访问权限 | 工作人员账号管理、角色分配、系统基础配置 |

项目目标是形成一条可追踪的“查询—借阅—归还”业务链，并在无可借副本时支持预约，在逾期归还时支持罚款处理。适用场景为单个小型图书馆，不包含跨馆调拨。

## 功能模块

| 模块 | 具体功能 |
| --- | --- |
| 图书管理 | 维护书名、作者、ISBN、分类等书目信息；维护馆藏副本及可借、已借出、待取书等状态；按书名、作者、分类查询；查看可借数量 |
| 读者管理 | 管理读者资料和账号状态；查看个人借阅、预约和罚款记录；停用账号时限制新增借阅与预约 |
| 借阅管理 | 管理员选择读者和可借副本办理借出；记录借出日期和应还日期；归还时更新借阅记录和副本状态；查询当前及历史借阅记录 |
| 预约管理 | 没有可借副本时按书目预约；按预约时间排队；读者可取消预约；副本归还后分配给队首读者并记录取书期限；逾期未取则释放副本并继续处理下一位预约 |
| 罚款管理 | 归还时依据逾期天数生成罚款；查看未缴和已缴记录；管理员确认线下缴纳后更新状态，防止同一次归还重复生成罚款 |
| 账号与权限管理 | 区分读者、图书管理员和系统管理员的操作权限；后续加入登录认证和工作人员账号管理 |

书目表示一种图书，馆藏副本表示可实际借出的每一本书。预约针对书目，借阅针对具体副本，以支持同一种书有多本馆藏的情况。

## 核心业务流程

### 图书借阅与归还

1. 读者查询图书，查看是否有可借副本。
2. 有可借副本时，由图书管理员核对读者账号状态并办理借出，生成借阅记录和应还日期，将副本标记为已借出。
3. 没有可借副本时，读者提交预约，按提交时间进入队列。
4. 读者归还图书，管理员登记归还，结束对应借阅记录。
5. 若逾期，系统根据应还日期与归还日期计算罚款，生成未缴记录；管理员收到线下缴款后确认已缴。
6. 若存在有效预约，归还副本分配给队首读者并进入待取书状态；该读者在期限内取书时，管理员办理新的借阅。若无人预约，副本恢复可借。
7. 预约读者取消或逾期未取时，释放其分配；有后续预约则继续分配，否则恢复可借。

### 初步业务规则

- 初期每位读者最多同时借阅 5 本书，借期 30 天。
- 初期逾期罚款为每天每本 0.5 元，不足一天的计算口径以自然日日期差为准；未逾期不产生罚款。
- 每位读者对同一书目最多保留一个有效预约，预约分配后的取书期限为 3 天。
- 已分配给预约读者的副本，在预约释放前不能借给其他读者。
- 罚款采用线下缴纳、管理员确认的方式，初期不接入支付平台。

上述数值是项目初步设定，后续实现时可作为配置项调整。

## 当前范围与暂不实现的内容

第二周完成选题和功能规划，第三周搭建 Spring Boot 工程骨架，第四周完成单体借出/归还和 MySQL 持久化。后续再增加读者管理、预约和罚款。

暂不实现跨馆调拨、图书采购、电子书阅读、个性化推荐、在线支付、复杂罚款减免及多渠道通知。第六周已按读者、图书和借阅拆分，原单体继续保留。

## 后续演进方向

| 方向 | 对应业务与计划 |
| --- | --- |
| 数据库持久化 | 保存书目、馆藏副本、读者、借阅、预约和罚款记录，建立关联关系 |
| 认证与权限 | 加入登录认证，限制读者访问自己的记录，区分馆藏操作与系统管理权限 |
| 服务拆分 | 在单体业务稳定后，按图书、读者、借阅等业务职责评估拆分；预约与罚款是否独立拆分依据实际复杂度决定 |
| 消息 | 在图书归还及预约分配后产生事件，用于异步通知预约读者；逐步增加到期提醒 |
| 事务与并发 | 保证借出时借阅记录与副本状态一致，避免同一副本被同时借出；归还、罚款生成及预约分配保持一致；拆分后再学习跨服务事务处理 |
| 监控 | 记录接口耗时、错误和关键业务日志，观察借还及预约处理情况 |
| 部署 | 先实现本地可重复运行与验证，再学习 Docker、Compose 和课程要求的部署方式 |

