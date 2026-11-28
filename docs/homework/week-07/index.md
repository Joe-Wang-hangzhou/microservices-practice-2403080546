# 第七周：服务注册与发现

本周只完成个人图书借阅项目的大作业实践，不包含课堂选课系统。继续修改原仓库的三个服务，没有另建工程。以下结果于 2026-11-28 在本机 Docker Compose 实测。

## 1. Nacos 部署与注册

- 服务端：`nacos/nacos-server:v3.2.4`，standalone 模式；开启服务端、管理 API 与控制台鉴权。
- 使用本地 `.env` 提供 Token 密钥、server identity 和登录凭据；Git 只保存 `.env.example`。本次保留原数据库密码并生成本地 Nacos 凭据。
- `nacos_data` 持久化 `/home/nacos/data`，`nacos_logs` 保存日志。原三个数据库及数据卷保留。
- 先启动 Nacos，健康后初始化管理员，随后构建和启动三个业务服务与必要数据库。具体命令见根目录 README。
- 控制台 `http://localhost:18080/`；API `127.0.0.1:18848 → 8848`；SDK gRPC `127.0.0.1:19848 → 9848`。业务容器连接 `nacos:8848`。Nacos 只发布到回环地址。
- 三个服务均使用默认 public 命名空间、`LIBRARY_GROUP`，不使用课内实践的 `COURSE_GROUP`。
- 三个 POM 一致导入 Spring Cloud 2025.1.0 和 Spring Cloud Alibaba 2025.1.0.0 BOM，保留 Spring Boot 4.0.8。Nacos Client 3.1.1 由 BOM 管理，不覆盖版本，不引入 Config Starter。

本次实际注册结果如下；容器重建后 IP 可能变化，应以控制台和发现结果为准。

| 服务名 | 实例 IP:端口 | 宿主机业务端口 | 状态 |
| --- | --- | --- | --- |
| reader-service | 172.22.0.7:8080 | 18086 | healthy=true，enabled=true |
| book-service | 172.22.0.8:8080 | 18087 | healthy=true，enabled=true |
| loan-service | 172.22.0.6:8080 | 18088 | healthy=true，enabled=true |

重启 Nacos 后，原管理员凭据仍能登录，三个业务服务重新注册；未带认证的管理服务列表请求返回 403。

## 2. 服务发现和真实借阅流程

调用方向：`POST loan-service /api/loans → reader-service 校验读者 → book-service 借出副本 → 保存 loans`；归还时调用 book-service 归还副本，再更新本地借阅。

`LibraryClient` 每次 HTTP 操作都调用 `DiscoveryClient.getInstances(serviceName)`，选第一个实例的 URI 拼接原业务路径。发现的实例地址会记录为 `Discovery HTTP` 日志。已删除两个固定依赖 URL 配置；仍保留连接超时 2000ms 和读取超时 3000ms。

空实例返回 503；连接失败、超时及依赖服务 5xx 返回 503；资源不存在保留 404；业务冲突保留 409。错误向上传播，不会跳过远程校验继续新增本地借阅。

本次正常请求（ID 来自脚本创建响应，复现时不能照抄旧 ID）：

```http
POST http://127.0.0.1:18088/api/loans
Content-Type: application/json

{"readerId":3,"copyId":3}
```

预期与实测一致：HTTP 201，返回借阅 `id=3`；借阅总数从 2 增加到 3，副本 3 的 `borrowed=true`。调用日志显示通过 `http://172.22.0.7:8080/api/readers/3` 和 `http://172.22.0.8:8080/api/copies/3/borrow` 完成 HTTP 请求。随后归还返回 200，副本恢复可借。重复借出返回 409，不存在的读者或副本返回 404，借阅记录数不变。

## 3. 下线、恢复与健康

复现命令：

```bash
bash scripts/smoke-test.sh --unavailable
```

脚本内部用 `docker compose stop book-service` 下线，在 finally 中用 `docker compose start book-service` 恢复。它等待 Nacos 中实例消失，再请求业务；恢复后等待 Actuator UP 和 Nacos 重新出现可用实例，再验证业务成功。

| 阶段 | 参数或观察 | 预期与实测 |
| --- | --- | --- |
| 准备有效数据 | 新建 readerId=4、copyId=4；副本可借 | 当前借阅总数 3 |
| 下线图书服务 | `docker compose stop book-service`；Nacos 实例变为 `[]` | 已从实例列表移除 |
| 依赖不可用时借阅 | `POST /api/loans`，`{"readerId":4,"copyId":4}` | HTTP 503，提示“依赖服务无可用实例：book-service” |
| 数据检查 | `GET /api/loans` | 总数仍为 3，没有新增借阅 |
| 恢复 | `docker compose start book-service`；健康 UP，实例重新出现 | 副本 4 仍为 `borrowed=false` |
| 再次借阅 | 同一组有效参数 `readerId=4, copyId=4` | HTTP 201，借阅 id=4，总数 3→4，副本 `borrowed=true` |
| 演示收尾 | 归还借阅 id=4 | HTTP 200，副本恢复可借 |

客户端可能暂存旧地址，所以刚下线时也可能遇到连接失败；本次等待注册中心实例变化后测得的是无实例 503。调用代码同时保留旧地址连接失败的 503 处理。

三个服务的 `/actuator/health` 均返回 HTTP 200、`status=UP`。以本系统为例：

- SDK 连接存活：loan-service 与 Nacos 的连接是否存在，不能证明 book-service 的业务或数据库正常。
- 注册实例状态：Nacos 是否仍有 book-service 实例、是否健康启用，是本次发现和选择实例的依据。
- 应用健康：book-service 的 Actuator 检查应用及数据库等组件；不能假设 Actuator DOWN 会自动使 Nacos 删除实例。

服务发现不会解决“图书副本更新成功，但借阅本地提交失败”的跨服务事务窗口；本周保留原边界，没有加入分布式事务或自动补偿。

## 4. 脚本、测试与结论

`bash scripts/smoke-test.sh` 检查 Compose 实际映射的 Nacos 3 控制台、三个服务注册实例、三个 Actuator 接口，并验证借阅、归还和原有业务错误。`--unavailable` 增加上述下线/恢复流程。任何检查失败均返回非零。

实际结果：完整下线恢复验证退出码 0，输出 `ALL SMOKE CHECKS PASSED`。Nacos 重启后再次执行普通脚本也退出 0。将控制台地址临时覆盖为不可达地址后，脚本退出码 1，未报告成功。

```bash
# 故意失败的脚本检查，不修改服务和配置文件
NACOS_CONSOLE_URL=http://127.0.0.1:1 bash scripts/smoke-test.sh
echo $?

# 各服务测试；macOS 先选择 JDK 25
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
(cd services/reader-service && ./mvnw test)
(cd services/book-service && ./mvnw test)
(cd services/loan-service && ./mvnw test)
```

| 测试对象 | 通过数量 | 主要覆盖 |
| --- | --- | --- |
| reader-service | 2 | 读者持久化、资源不存在 |
| book-service | 2 | 借还状态、重复 ISBN |
| loan-service | 8 | 真实本地 HTTP、404/503、连接失败、读者/图书空实例、恢复后重新发现 |

共 12 项通过，0 失败、0 错误、0 跳过。测试使用 H2，关闭 Nacos Discovery 和自动注册；模拟 DiscoveryClient，将实例指向随机端口本地 HTTP stub，不依赖真实 Nacos 或 MySQL。Docker 镜像构建也执行了测试。
