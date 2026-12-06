# 借阅成功后的异步提醒

借阅服务负责校验读者、借出图书副本和保存借阅记录。提醒展示不影响借阅结果，因此由读者服务异步处理，避免借阅接口同步调用提醒逻辑。

| 项目 | 配置 |
| --- | --- |
| 事件 | `LoanCreated` |
| 生产者 | `loan-service` |
| 消费者 | `reader-service` |
| Exchange | `library.loan.events`，Direct、持久化 |
| Queue | `library.reader.loan-reminders`，持久化 |
| Routing Key | `loan.created` |
| 死信 Exchange | `library.loan.dead` |
| 死信 Queue | `library.reader.loan-reminders.failed` |
| 死信 Routing Key | `loan.failed` |

消息 JSON 示例（ID 和日期为示例值）：

```json
{
  "eventId": "6ad577bf-9796-4f0f-859a-d88020fd5b43",
  "eventType": "LoanCreated",
  "loanId": 101,
  "readerId": 1,
  "copyId": 42,
  "dueAt": "2027-01-05"
}
```

## 生产与消费

`LoanService.borrow` 保存借阅后发布应用事件。`LoanEventPublisher` 使用 `@TransactionalEventListener`，仅在数据库事务成功提交后向 RabbitMQ 发送 JSON。消息使用持久化投递模式和 publisher confirm。

`LoanReminderConsumer` 使用 `@RabbitListener` 接收事件，写入读者数据库的 `loan_reminder` 表。提醒包含借阅编号、读者编号和应还日期。通过 `GET /api/readers/{readerId}/reminders` 查询结果；管理员可以查询，普通读者只能查询自己的提醒，仍沿用网关认证和内部信任校验。

## 失败处理

- 消费正常返回后由容器确认消息。数据库异常会抛回监听容器，最多处理 3 次，之后拒绝且不重新入队，由 RabbitMQ 路由到失败队列。
- 消费者以 `eventId` 为主键，已处理事件再次到达时直接返回，避免同一事件重复创建提醒。
- 生产者记录 `LOAN_EVENT_SENT`，消费者记录 `LOAN_EVENT_CONSUMED`，失败记录 `LOAN_EVENT_SEND_FAILED` 或 `LOAN_EVENT_CONSUME_FAILED`。
- 本实践没有实现 Outbox：数据库提交后到消息发送之间仍存在故障窗口。发送失败会保留错误日志，但不会自动补发，也不声称数据库与 Broker 原子提交或端到端 exactly-once。

## 运行与验证

沿用项目已有 `.env` 和 Nacos 配置。RabbitMQ 本地演示默认账号为 `library`，密码为 `library-local`，可通过 `RABBITMQ_USER` 和 `RABBITMQ_PASSWORD` 覆盖。AMQP 与管理端口仅绑定本机回环地址。

```bash
docker compose up -d --build
bash scripts/message-test.sh
docker compose logs --since 5m loan-service reader-service | grep LOAN_EVENT
```

测试脚本登录管理员，记录提醒数量，创建带唯一 ISBN 的图书并借阅，轮询等待对应提醒，核对借阅编号、读者、应还日期和数量增加 1，最后归还测试借阅。测试保留图书和提醒便于核对，不清空历史数据。

管理界面：`http://127.0.0.1:15672`。在 Queues and Streams 中可以观察业务队列、失败队列、消费者数和消息确认情况。
