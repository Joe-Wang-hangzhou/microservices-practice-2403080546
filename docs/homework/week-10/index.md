# 第十周：配置管理与部署

## 1. 配置中心

在 book-service、reader-service、loan-service、gateway-service 中引入 Nacos Config Starter，沿用已有 Spring Boot 4.0.8 / Spring Cloud 2025.1.0 / Alibaba 2025.1.0.0 依赖组合。每个服务先导入 `library-common.yaml`，再导入自己的 `<服务名>.yaml`。Nacos 负责共享连接池参数、日志级别、JWT 有效期、Feign 超时和借阅期限，敏感项继续使用本机环境变量。

```bash
python3 scripts/nacos_config.py init
docker compose up -d --build
python3 scripts/nacos_config.py list
bash scripts/config-test.sh
```

实测：三个业务服务的 `/api/books/config`、`/api/readers/config`、`/api/loans/config` 经网关认证访问成功，均读取到 `sharedConfig=library-dev`，实际 Hikari 最大连接数为 10；reader-service 的 JWT 有效期为 3600 秒，book-service 的预警阈值示例为 3，loan-service 初始借阅期限为 30 天。网关同样导入共享及专属配置。

![配置中心接入](screenshots/12-1-1-配置中心接入.jpg)
![多环境配置列表](screenshots/12-1-2-多环境配置列表.jpg)

## 2. 多环境配置

创建 `library-dev`、`library-test`、`library-prod` 三个 namespace，统一使用 `LIBRARY_GROUP`；每个 namespace 包含共享配置和四个服务专属配置，总计 15 份。Data ID、Group、用途及完整命令见 [配置管理说明](../../configuration.md)。dev 默认借期为 30 天，test 为 7 天；连接池最大连接数分别为 10、5。prod 是已创建的配置模板，本次未部署生产业务。

```bash
python3 scripts/nacos_config.py list
python3 scripts/nacos_config.py read --namespace library-test --data-id loan-service.yaml
```

实测：修改 dev 借期时 test 内容保持不变；向 test 发布不同借期后，正在运行的 dev 服务仍返回 dev 借期。配置脚本最终恢复两边的原始值。单元测试使用 H2 并关闭外部注册与配置依赖；独立运行整套 test 环境的方法及数据库隔离边界写在配置说明中。

## 3. 动态配置验证

`LoanPolicy` 使用 `@RefreshScope` 读取 `library.loan-days`。LoanService 在创建借阅前获取当前期限并计算新记录的到期日期。新增 LoanServiceTest 用例验证刷新只影响新借阅，已有记录不变。

```bash
bash scripts/config-test.sh
```

2026-11-28 的真实执行结果：

| 检查项 | 结果 |
| --- | --- |
| 初始读取 | library-dev / LIBRARY_GROUP，loan-days=30 |
| 刷新前新借阅 | id=11，borrowedAt=2026-11-28，dueAt=2026-12-28 |
| Nacos 发布 | loan-days 从 30 改为 14 |
| 刷新后读取 | /api/loans/config 返回 loan-days=14 |
| 刷新后新借阅 | id=13，borrowedAt=2026-11-28，dueAt=2026-12-12 |
| 旧借阅记录 | dueAt 保持不变 |
| test 隔离 | 同名配置原值为 7；修改 test 未影响 dev |
| 无重启/重新打包 | 5 个应用容器的 ID、镜像 ID、StartedAt、RestartCount 均未改变 |
| 收尾 | 两个 namespace 配置恢复；演示借阅已归还 |
| 脚本结果 | ALL CONFIG CHECKS PASSED，退出码 0 |

![动态配置代码](screenshots/12-3-1-借阅配置刷新代码.jpg)
![动态配置运行验证](screenshots/12-3-2-动态配置验证.jpg)

## 4. 安全配置

`.env` 由 Git 忽略，`.env.example` 只包含占位值。数据库密码、Nacos 密码与签名密钥、JWT 密钥、服务内部调用令牌均在本机设置后由 Compose 注入。README 已写出初始化和环境变量设置步骤。配置读取接口只返回白名单中的非敏感项，需有效管理员身份；保留原有网关 JWT 和下游内部令牌校验，不公开 Actuator env 或 refresh 接口。

```bash
git check-ignore .env
bash scripts/auth-test.sh
```

实测：`.env` 被忽略；登录、注册、网关路由、角色越权、伪造身份头、篡改/过期 Token、下游端口隔离与直接绕过检查均通过，脚本输出 `ALL AUTH & GATEWAY CHECKS PASSED`。

## 验证记录与复现

Docker 多阶段构建会执行测试：book 3 项、reader 5 项、loan 13 项、gateway 3 项，共 24 项全部通过，失败、错误和跳过均为 0。课内选课服务另有 3 项测试通过。

- [构建与测试日志](evidence/build.log)
- [配置初始化日志](evidence/config-init.log)
- [Nacos 配置列表](evidence/config-list.log)
- [动态配置实测日志](evidence/config-test.log)
- [认证与网关回归日志](evidence/auth-test.log)

截图为 Chrome 中显示的实际源码与真实执行日志的内容区域截图。源日志保留，截图未修改代码、响应或测试数值。每个截图文件均按作业框编号命名。
