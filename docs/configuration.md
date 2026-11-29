# 配置管理说明

## 环境与配置范围

四个服务均引入 `spring-cloud-starter-alibaba-nacos-config`，版本由现有 Spring Cloud Alibaba `2025.1.0.0` BOM 管理。通过 `spring.config.import` 先导入共享配置，再导入服务自己的配置，两者均设置 `refreshEnabled=true`。配置与服务发现使用同一个环境命名空间，避免开发服务发现测试服务。

| APP_ENV | Namespace ID | Group | 用途 | 借阅期限 | 连接池最大连接数 |
| --- | --- | --- | --- | --- | --- |
| dev | library-dev | LIBRARY_GROUP | 本地开发，当前运行环境 | 30 天 | 10 |
| test | library-test | LIBRARY_GROUP | 自动测试或演示 | 7 天 | 5 |
| prod | library-prod | LIBRARY_GROUP | 生产环境配置示例 | 30 天 | 20 |

本次实际运行 dev；test 配置已创建并验证命名空间隔离，单元测试使用 H2 且禁用 Nacos；prod 为配置模板，本次未部署生产业务。

每个命名空间都有以下 5 个 Data ID，总计 15 份配置，内容保存在 `config/nacos/dev/`、`test/`、`prod/`。

| Data ID | Group | 读取服务 | 用途 |
| --- | --- | --- | --- |
| library-common.yaml | LIBRARY_GROUP | 四个服务 | 环境标识、根日志级别、数据库连接池参数；网关无数据源，不使用连接池项 |
| book-service.yaml | LIBRARY_GROUP | book-service 的两个实例 | 库存预警阈值示例，通过受保护配置接口读取 |
| reader-service.yaml | LIBRARY_GROUP | reader-service | JWT 过期秒数，dev/prod=3600，test=900 |
| loan-service.yaml | LIBRARY_GROUP | loan-service | 借阅天数、Feign 连接/读取超时和客户端日志级别 |
| gateway-service.yaml | LIBRARY_GROUP | gateway-service | 网关下游 HTTP 连接超时和响应超时 |

连接地址、密码、JWT 签名密钥、内部调用令牌继续从本机环境变量注入。远端示例只包含非敏感值。

## 初始化与查看

在仓库根目录运行：

```bash
# .env 的填写方法见 README 和 .env.example
docker compose up -d nacos
# 仅新安装且尚未设置管理员时执行，已有环境跳过：
# python3 scripts/nacos_admin.py init
python3 scripts/nacos_config.py init
python3 scripts/nacos_config.py list
docker compose up -d --build
bash scripts/config-test.sh
```

`init` 只创建缺少的命名空间和 Data ID，保留已经存在的配置。需要有意更新时使用：

```bash
python3 scripts/nacos_config.py read --namespace library-dev --data-id loan-service.yaml
# 编辑配置文件后发布；发布会改变该环境的真实配置
python3 scripts/nacos_config.py publish --namespace library-dev \
  --data-id loan-service.yaml --file config/nacos/dev/loan-service.yaml
```

本机 Nacos 控制台为 `http://127.0.0.1:18080/`，HTTP API 为 `18848`，SDK gRPC 为 `19848`。凭据读取 `.env`，脚本不打印登录密码或 Token。

## 环境切换与隔离边界

默认 `APP_ENV=dev`。`NACOS_NAMESPACE` 留空时，Compose 推导为 `library-${APP_ENV}`。可直接在 `.env` 修改 APP_ENV，或在命令前临时指定：

```bash
APP_ENV=test python3 scripts/nacos_config.py list
```

上面只查询配置，不切换运行中的容器。需要独立运行整套 test 环境时，使用独立 Compose 项目和发布端口：

```bash
export COMPOSE_PROJECT_NAME=library-test
export APP_ENV=test
export NACOS_NAMESPACE=library-test
export GATEWAY_PORT=18092
export NACOS_CONSOLE_PORT=18093
export NACOS_HTTP_PORT=18849
export NACOS_GRPC_PORT=19849

docker compose up -d nacos
# 等待 nacos healthy；首次安装才初始化管理员
python3 scripts/nacos_admin.py init
python3 scripts/nacos_config.py init
docker compose up -d --no-build
bash scripts/config-test.sh
# 停止这一套测试环境并保留数据卷
docker compose down
unset COMPOSE_PROJECT_NAME APP_ENV NACOS_NAMESPACE GATEWAY_PORT
unset NACOS_CONSOLE_PORT NACOS_HTTP_PORT NACOS_GRPC_PORT
```

独立项目会创建独立网络、Nacos 和三个数据库的命名卷。仅切换 namespace 不会自动隔离数据库，所以不能把“namespace 不同”等同于“整套环境已经隔离”。上面的独立 test 启动流程是部署说明，本次未同时启动第二套完整环境。

## 优先级与刷新边界

应用参数优先级从高到低为：命令行参数、操作系统/Compose 环境变量、服务专属 Nacos 配置、共享 Nacos 配置、本地 application.yml 默认值。相同键在后导入的服务配置中覆盖共享配置。敏感项只定义在环境变量入口，不定义在远端示例中。Feign 超时和 JWT 有效期已移到远端，Compose 不再为它们注入固定值。

本次保证动态生效的是 `library.loan-days`。`LoanPolicy` 使用 `@RefreshScope`，借阅时先读取当前天数，再设置新记录的 `dueAt`；不会修改已有记录。测试期间不调用重启、不重新构建镜像。连接池、Feign/JWT/网关等依赖在启动时创建，修改这些值后应重启对应服务；不能根据配置读取接口的数值变化就断言其所有内部对象均已刷新。

管理员登录后可读取：

- `GET /api/books/config`
- `GET /api/readers/config`
- `GET /api/loans/config`

接口只输出指定的非敏感项和实际 Hikari 连接池大小，不开放任意配置查询。网关仍校验 JWT，下游继续校验内部调用令牌，普通读者调用配置接口返回 403。

## 验证脚本

```bash
bash scripts/config-test.sh
```

脚本先登录获取管理员 Token，仅在内存中使用；随后比较三个服务读取值与 Nacos 内容、验证真实连接池大小；创建一条旧期限借阅；发布新期限并等待刷新；创建新借阅并计算实际日期间隔；确认旧记录未改；修改另一 namespace 的同名配置，确认当前服务不受影响；比较全部 5 个业务容器的 ID、镜像 ID、启动时间和重启次数。最后恢复两份远端配置并归还演示借阅。任一断言失败返回非零；成功输出 `ALL CONFIG CHECKS PASSED`。演示书目和已归还借阅保留用于回查。

单元测试使用 H2，Nacos Config、Discovery 和自动注册均关闭。LoanServiceTest 还验证刷新前后的新借阅期限以及旧记录不变。

## 密钥管理

`.env` 被 `.gitignore` 忽略，仓库仅保留 `.env.example` 占位示例。Nacos 开启鉴权，仅监听本机管理端口；本地课程环境使用现有管理员账号，生产环境应为应用分配限定命名空间的读取权限，并用部署平台的 Secret 管理实际密钥。不要上传 `.env`、完整 Token、`docker inspect` 原始环境变量或 Nacos 登录响应。

参考：Nacos 3 官方运维 API（配置和命名空间接口）：https://nacos.io/docs/latest/manual/admin/admin-api/
