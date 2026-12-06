# 第11周：异步消息

项目：图书借阅系统。学号：2403080546，姓名：王超浩。

## 设计领域事件

选择借阅成功后生成读者提醒。借阅服务提交借阅事务后发送 `LoanCreated`，读者服务接收后保存提醒，借阅服务不直接调用提醒接口。事件与 JSON 示例见 [messaging.md](../../messaging.md)。

| 项目 | 值 |
| --- | --- |
| 生产者 | loan-service |
| 消费者 | reader-service |
| Exchange | library.loan.events |
| Queue | library.reader.loan-reminders |
| Routing Key | loan.created |

实现文件：

- `services/loan-service/src/main/java/com/zjgsu/wch/loan/messaging/LoanCreated.java`
- `services/loan-service/src/main/java/com/zjgsu/wch/loan/messaging/LoanEventPublisher.java`
- `services/reader-service/src/main/java/com/zjgsu/wch/reader/messaging/LoanReminderConsumer.java`

运行 `bash scripts/message-test.sh`，实际创建借阅编号 16，并得到该借阅对应的提醒；消息包含应还日期 `2027-01-05`。

## 集成 RabbitMQ

在根目录 `compose.yaml` 中添加 `rabbitmq:4.3.6-management`、持久化卷及健康检查，两个业务服务通过容器网络连接 RabbitMQ。

```bash
docker compose up -d --build
docker compose ps
```

本地验证 RabbitMQ 健康，两个服务正常运行。消息采用 JSON 和持久化投递，发送端等待 Broker 确认并记录错误。消费端使用 `eventId` 去重；首次消费失败后最多重试 2 次，合计 3 次，仍失败则进入 `library.reader.loan-reminders.failed`。

Spring Boot 4 使用 `spring.rabbitmq.listener.simple.retry.max-retries: 2`。消费者方法在数据库写入失败时抛出异常，不将失败处理误报为成功。

![生产者核心代码（VSCode）](screenshots/12-2-生产者-VSCode.png)

![消费者核心代码（VSCode）](screenshots/12-2-消费者-VSCode.png)

## 可观察证据

2026-12-06 的实际运行结果：

- RabbitMQ 管理界面显示版本 4.3.6，业务队列和失败队列均已创建。
- 生产日志 `LOAN_EVENT_SENT` 与消费日志 `LOAN_EVENT_CONSUMED` 的事件 ID 均为 `2a51cac9-aea7-421a-861f-694d58814bd2`，借阅编号均为 16。
- `GET /api/readers/8/reminders` 的结果从 2 条增加至 3 条，生成“借阅成功，请于 2027-01-05 前归还图书”的提醒。

```bash
docker compose logs --since 5m loan-service reader-service | grep LOAN_EVENT
bash scripts/message-test.sh
```

![RabbitMQ 队列](screenshots/12-3-RabbitMQ队列.jpg)

截图时正常消息已消费，Ready 和 Unacked 均为 0；这与发送、消费日志和提醒查询结果一起证明链路完成。

![终端中的发送、消费日志及 API 结果](screenshots/12-4-异步测试-终端.png)

## 测试

```bash
bash scripts/message-test.sh
cd services/loan-service && ./mvnw test
cd ../reader-service && ./mvnw test
```

使用 Java 25。端到端脚本会登录管理员、创建唯一 ISBN 图书、借阅、轮询提醒并校验字段与数量，最后归还测试借阅。实际输出：

```text
BEFORE readerId=8 reminders=2
BORROW loanId=16 copyId=17 dueAt=2027-01-05
REMINDER eventId=2a51cac9-aea7-421a-861f-694d58814bd2 loanId=16
AFTER readerId=8 reminders=3
ALL MESSAGE CHECKS PASSED
RETURNED demo loanId=16
```

loan-service 13 个测试通过，reader-service 8 个测试通过。其中 `LoanReminderConsumerTest` 的 3 个专项测试覆盖重复消息只保存一次、拒绝错误事件类型、数据库异常向监听容器传播。测试配置关闭外部 RabbitMQ 健康检查和消费者自动启动，真实 Broker 链路由端到端脚本验证。

队列管理界面截图完成后，另向真实 Broker 投递一条错误事件，验证消费者总共处理 3 次（首次 + 2 次重试），失败队列消息从 0 增至 1，输出 `FAILURE HANDLING CHECKS PASSED`。该错误消息保留在失败队列中供查看；因此此后管理界面的失败队列数量会比上方截图多 1。终端截图来自后续重新运行的正常链路。

![异步流程测试（真实终端）](screenshots/12-4-异步测试-终端.png)

源码截图直接截取 VSCode 中的核心代码；运行截图直接截取终端中的实际命令和输出；队列截图直接来自 RabbitMQ 管理界面。
