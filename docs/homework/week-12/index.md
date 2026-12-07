# 第12周：服务扩容与数据一致性

项目：图书借阅系统。学号：2403080546，姓名：王超浩。

## 一、扩容方案

本次选择个人项目中的 **`reader-service`（读者管理服务）** 作为应用层水平扩容对象。

### 1. 服务职责、数据位置与验证接口

| 项目 | 说明 |
| --- | --- |
| 扩容服务 | `reader-service`（`com.zjgsu.wch.reader`） |
| 服务职责 | 负责读者信息持久化管理、身份认证（JWT 签发）以及借阅提醒消费 |
| 统一请求入口 | `gateway-service`（`http://127.0.0.1:8080`），路由 `Path=/api/readers/**` 与 `/api/auth/**` 转发至 `lb://reader-service` |
| 数据位置 | `reader-db`（MySQL 8.4.11，数据库 `reader_db`，持久化卷 `reader_data`） |
| 验证写入接口 | `POST /api/readers`（管理员 JWT 鉴权，创建带本次实验标识的读者记录，返回 `id` 与 `name`） |
| 验证读取接口 | `GET /api/readers/{id}`（按 ID 精确查询读者记录，核对 `id`、`name` 与响应头 `X-Service-Instance`） |

### 2. 三阶段部署方式

| 阶段 | `reader-service` 实例数 | `reader-db` 实例数 | 部署命令 / 行为 |
| --- | --- | --- | --- |
| 单实例基线 | 1 | 1 | `docker compose up -d --scale reader-service=1 --no-recreate`，创建基线记录并记录原容器 ID |
| 双实例运行与故障切换 | 2（随后停掉原实例剩 1） | 1 | `docker compose up -d --scale reader-service=2 --no-recreate`，验证双实例分发；再 `docker stop <orig_cid>` 验证剩余实例读写 |
| 恢复并缩容 | 2 → 1 | 1 | `docker start <orig_cid>` 后执行 `docker compose up -d --scale reader-service=1 --no-recreate`，核对两条实验记录均完整保留 |

### 3. 组件对应关系

```mermaid
flowchart LR
    Client["客户端 / scaling-test.sh"] --> GW["gateway-service (:8080)"]
    GW -. "服务发现 lb://reader-service" .-> Nacos["Nacos 3.2.4 (library-dev / LIBRARY_GROUP)"]
    GW --> R1["reader-service 实例 1 (内网 :8080)"]
    GW --> R2["reader-service 实例 2 (内网 :8080)"]
    R1 -. "注册健康心跳" .-> Nacos
    R2 -. "注册健康心跳" .-> Nacos
    R1 --> DB[("reader-db (MySQL 8.4.11 / reader_db)")]
    R2 --> DB
```

### 4. 共享数据原因与数据库连接数变化

- **为什么两个实例必须访问同一份业务数据**：网关通过负载均衡将同一读者的多次请求随机/轮询分发到不同应用实例。如果业务数据保存在单个容器内存或本地目录中，新建的记录只能被写入它的那个实例查到，发往另一实例的查询就会返回 404 或旧数据；且原实例停止或缩容后数据会不可达。只有两个无状态应用实例共同读写同一个 `reader-db`，才能保证任意实例对读写结果可见。
- **增加应用实例后数据库连接数的变化**：每个 `reader-service` 实例内部独立维护一个 HikariCP 连接池（Spring Boot 默认 `maximum-pool-size=10`）。实例数从 1 扩容到 $N$ 时，应用层对 `reader-db` 的潜在最大并发连接数会线性增长为 $N \times \text{poolSize}$（2 实例最高可达 20 个连接）。若继续横向扩容而不限制单实例连接池大小或引入连接代理，可能触及 MySQL `max_connections` 上限并造成新请求阻塞或连接拒绝。

---

## 二、多实例配置

### 1. 关键文件位置与改动说明

- `compose.yaml`（`reader-service` 服务段）：
  - 未设置固定 `container_name`，允许 Docker Compose 自动生成 `library-week05-reader-service-1`、`library-week05-reader-service-2`。
  - 未绑定宿主机端口，仅声明 `expose: ["8080"]`，避免多实例宿主机端口冲突。
  - 未写死 `INSTANCE_ID`，所有扩容实例共享同一数据库配置 `DB_URL: jdbc:mysql://reader-db:3306/reader_db?...` 与注册中心 `NACOS_SERVER_ADDR: nacos:8848`。
- `services/reader-service/src/main/resources/application.yml`：
  - 新增 `app.instance-id: ${INSTANCE_ID:${HOSTNAME:reader-service-local}}`，容器启动时自动使用唯一容器 ID（`HOSTNAME`）作为实例标识。
- `services/reader-service/src/main/java/com/zjgsu/wch/reader/config/InstanceIdentityFilter.java`：
  - 为每个 HTTP 响应写入 `X-Service-Instance` 响应头，并在 `/api/**` 请求时记录 `Reader instance [<container-id>] handling <METHOD> <URI>` 日志，便于无侵入识别实际处理请求的实例。
- `services/gateway-service/src/main/resources/application.yml`：
  - 沿用 `uri: lb://reader-service`（结合 `spring.cloud.loadbalancer.cache.enabled: false`），完全基于 Nacos 动态发现转发，不写死任何后端实例 IP 或容器名。

### 2. 扩容与检查命令

```bash
docker compose up -d --build reader-service
docker compose up -d --scale reader-service=2 --no-recreate
docker compose ps reader-service reader-db gateway-service nacos
python3 scripts/nacos_admin.py list
```

### 3. 配置与双实例状态截图

![Compose 中 reader-service 多实例与共享数据库配置（VSCode）](screenshots/12-2-1-多实例配置-VSCode.png)

![reader-service 实例标识与请求日志过滤器源码（VSCode）](screenshots/12-2-2-实例标识源码-VSCode.png)

![Docker Compose 双实例运行状态与 Nacos 健康实例列表（真实终端）](screenshots/12-2-3-Compose与Nacos双实例-终端.png)

---

## 三、扩容验证

### 1. 验证脚本与执行方式

已创建可重复执行的自动化验证脚本 `scripts/scaling-test.sh`：
- 不清空已有业务数据，每次运行生成唯一 `W12-<8位随机标识>` 区分实验记录；
- 所有业务读写均通过网关 `http://127.0.0.1:8080` 完成，关键断言失败时返回非零退出码；
- 等待容器启动、Nacos 注册及网关发现刷新均设有 90 秒上限，不输出任何密码或 JWT Token。

运行命令：

```bash
bash scripts/scaling-test.sh
```

### 2. 实际运行记录（2026-12-07）

- **实验标识**：`W12-7db41a6a`
- **阶段 1（单实例基线）**：
  - 原容器 ID：`0437e891273c`
  - 通过网关 `POST /api/readers` 创建基线记录：`id=15`，`name=扩容基线读者-W12-7db41a6a`，`X-Service-Instance=0437e891273c`。
- **阶段 2（双实例运行）**：
  - 扩容后两个运行容器：`0437e891273c`（原实例）与 `18017a7e5199`（新增实例）。
  - 重复通过网关 `GET /api/readers/15` 查询原记录，两个实例均成功命中并输出一致数据（`seenInstances={'0437e891273c': 8, '18017a7e5199': 1}`）。
  - 真实容器日志摘录：
    ```text
    LOG[0437e891273c] 2026-12-07T14:45:37.710Z  INFO 1 --- [reader-service] [nio-8080-exec-3] c.z.w.r.config.InstanceIdentityFilter    : Reader instance [0437e891273c] handling GET /api/readers/15
    LOG[18017a7e5199] 2026-12-07T14:45:38.283Z  INFO 1 --- [reader-service] [nio-8080-exec-1] c.z.w.r.config.InstanceIdentityFilter    : Reader instance [18017a7e5199] handling GET /api/readers/15
    ```
- **阶段 3（停止原实例并验证故障切换）**：
  - 执行 `docker stop 0437e891273c`，等待网关刷新发现列表后：
  - `GET /api/readers/15` 返回 `id=15, name=扩容基线读者-W12-7db41a6a`，`X-Service-Instance=18017a7e5199`；
  - `POST /api/readers` 新建记录并立即 `GET /api/readers/16` 读回：`id=16, name=停机扩容读者-W12-7db41a6a`，读写均由 `18017a7e5199` 完成。
- **阶段 4（恢复并缩容至单实例）**：
  - `docker start 0437e891273c` 后缩容 `docker compose up -d --scale reader-service=1 --no-recreate`，剩余容器 `0437e891273c`；
  - 通过网关核对 `id=15`（`扩容基线读者-W12-7db41a6a`）和 `id=16`（`停机扩容读者-W12-7db41a6a`）均完整存在，最终输出 `ALL SCALING CHECKS PASSED`。

![四阶段扩容、停机与缩容端到端验证结果（真实终端）](screenshots/12-3-1-扩容停机缩容验证-终端.png)

---

## 四、复盘说明

1. **什么证据证明新增实例能够读取扩容前的数据？**
   - 单实例基线阶段由原容器 `0437e891273c` 创建了 `id=15`（`扩容基线读者-W12-7db41a6a`）。扩容后，新增容器 `18017a7e5199` 的响应头 `X-Service-Instance: 18017a7e5199` 和容器日志 `Reader instance [18017a7e5199] handling GET /api/readers/15` 直接证明它处理了查询请求，且返回了完全一致的 `id=15` 和 `name`；更进一步，在原容器 `0437e891273c` 被 `docker stop` 停止后，仅有 `18017a7e5199` 存活时依然读到了 `id=15`，且其写入的 `id=16` 在缩容回原容器 `0437e891273c` 后也能被读回。
2. **为什么停止一个应用实例后仍可继续服务？需要满足哪些就绪和依赖条件？**
   - `reader-service` 本身是无状态应用，业务数据持久化在共享的 `reader-db`，认证采用无状态 JWT（共享 `JWT_SECRET`），客户端统一经过 `gateway-service` 基于 Nacos 动态发现路由。
   - 能够继续服务必须满足以下条件：至少还有一个健康实例已完成启动并注册到 Nacos；Nacos 能够及时下线已停止实例且网关刷新了实例列表；共享的 `reader-db`、Nacos 和网关本身保持健康可用；调用方或客户端在发现刷新窗口期内能够重试。
3. **如果数据库成为瓶颈或不可用，仅增加应用实例能否解决？为什么？**
   - **不能**。所有应用实例最终仍读写同一个单点 `reader-db`：如果数据库不可用，新增再多应用实例都会因无法连库而报错；如果数据库 CPU/IO/锁竞争成为瓶颈，增加应用实例反而会带来更多连接池连接与并发查询，进一步加重数据库压力。要缓解数据库瓶颈需要从数据库层着手（索引与 SQL 优化、缓存、读写分离/主从复制或分库分表）。
4. **本次遇到的问题与服务发现刷新现象**
   - **配置与实例识别改进**：`reader-service` 原本没有输出实例标识，为了在不引入固定 `INSTANCE_ID` 阻碍 `--scale` 的前提下精确追踪每个请求落到哪个容器，新增了 `InstanceIdentityFilter`，默认读取容器 `HOSTNAME`（即 Docker 容器短 ID）写入 `X-Service-Instance` 响应头并打印日志；同时核对了 `compose.yaml` 中 `reader-service` 无固定 `container_name`、仅 `expose: ["8080"]`、未绑定宿主机端口。
   - **服务发现刷新现象**：执行 `--scale reader-service=2` 后，新容器需要数秒完成 Spring Boot 启动和 Nacos 注册，因此脚本前 8 次查询落在原实例 `0437e891273c`，第 9 次新实例注册生效后立即命中 `18017a7e5199`；执行 `docker stop 0437e891273c` 后，由于 Nacos 需等待注销/心跳超时且网关需要拉取新列表，脚本通过短暂重试等待即平滑切换到 `18017a7e5199` 继续完成读写。
