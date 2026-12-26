# PushWeave

[![Verify](https://github.com/shenaba/pushweave/actions/workflows/verify.yml/badge.svg)](https://github.com/shenaba/pushweave/actions/workflows/verify.yml)
[![License](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

PushWeave is a standalone Java 17 notification service. Send JSON over HTTP, receive it over WebSocket, and use a per-user inbox for offline delivery and read receipts. Run one process in memory or connect multiple instances through Redis.

PushWeave 是一个独立的 WebSocket 消息推送服务。后端按用户、公司、部门、岗位、角色或权限发送通知，多个设备可同时接收。客户端可以查询历史和未读消息，断线后补收待送达的消息。单机只需要 Java 17，集群模式使用 Redis。

## 本地运行

准备 JDK 17、Maven 3.9 和 OpenSSL。以下命令在仓库根目录执行。

```sh
mvn clean verify
export PUSHWEAVE_ADMIN_KEY="$(openssl rand -hex 32)"
java -jar target/pushweave-0.1.0.jar
```

默认监听 `127.0.0.1:8080`，HTTP 和 WebSocket 共用一个端口。示例用户为 `alice`、`bob` 和 `chen`。默认模式重启后会清空消息并重新生成 JWT 签名密钥。

### 验证一次完整推送

如果安装了 Node.js 22.4 或更高版本，可以在同一个终端里用以下命令启动服务并运行[示例客户端](examples/demo.mjs)。先停止上一步的服务，保留已导出的环境变量。

```sh
java -jar target/pushweave-0.1.0.jar &
server_pid=$!
curl -sS --retry 15 --retry-delay 2 --retry-connrefused -o /dev/null http://127.0.0.1:8080/
node examples/demo.mjs
kill "$server_pid"
```

脚本会为 Alice 签发令牌、建立 WebSocket 连接、发送一条通知、确认送达，再验证标记已读的结果。示例同时扮演可信后端和客户端。**实际应用中只有可信后端持有管理密钥。**

### 从后端发送消息

服务运行后，使用同一个管理密钥调用 HTTP 接口。以下示例发给 Alice，支持离线补发。

```sh
curl -fsS http://127.0.0.1:8080/message/send/users \
  -H "Authorization: Bearer $PUSHWEAVE_ADMIN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"users":["alice"],"message":{"type":"NOTICE","title":"新评论","body":"有人回复了你的文章","data":{"articleId":42},"requireAck":true}}'
```

签发用户令牌需要先在自己的业务后端确认登录身份。令牌有效期为 1 小时。

```sh
curl -fsS http://127.0.0.1:8080/message/token \
  -H "Authorization: Bearer $PUSHWEAVE_ADMIN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"userId":"alice"}'
```

用返回的 `data.token` 访问收件箱或建立 WebSocket 连接。完整的请求、消息格式与投递行为见 [API 文档](API.md)。

## 用户目录

复制[示例目录](src/main/resources/users.json)并修改。顶层键是用户 ID，值是该用户的分组属性。目录在启动时加载，修改后重启生效。

```sh
cp src/main/resources/users.json ./users.json
export PUSHWEAVE_DIRECTORY="file:$PWD/users.json"
```

每个用户 ID 可以包含 1 至 128 个英文字母、数字、点、下划线、连字符或 `@`。每个 ID 在同一部署内必须唯一。用真实目录替换示例后再对外提供服务。本地根目录的 `users.json` 已被 Git 忽略。

## 配置

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `PUSHWEAVE_ADMIN_KEY` | 必填 | 至少 32 个字符的随机管理密钥，用于签发令牌和推送 |
| `PUSHWEAVE_JWT_SECRET` | 启动时随机生成 | 至少 32 个字符，必须和管理密钥不同。Redis 模式必填 |
| `PUSHWEAVE_DIRECTORY` | `classpath:users.json` | 支持本地文件路径，例如 `file:/app/config/users.json` |
| `SERVER_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `8080` | HTTP 和 WebSocket 监听地址 |
| `PUSHWEAVE_REDIS` | `false` | 设为 `true` 启用共享收件箱和跨节点推送 |
| `PUSHWEAVE_NAMESPACE` | `pushweave` | Redis 键和发布频道的前缀。独立部署请使用不同的前缀 |
| `SPRING_DATA_REDIS_HOST` / `SPRING_DATA_REDIS_PORT` | `localhost` / `6379` | Redis 连接信息 |

每人默认保留最近 500 条消息，最长 15 天。可在工作目录的 `config/application.yml` 中调整保留期、容量和消息类型规则。

```yaml
pushweave:
  inbox-size: 1000
  retention: 7d
  offline:
    exclude-types: [TYPING]
  unread:
    include-types: [NOTICE, ALERT]
```

规则按类型名精确匹配。排除列表优先，包含列表为空时默认包含全部类型。历史消息独立于未读和离线补发规则。

### Redis 与多实例

```sh
export PUSHWEAVE_REDIS=true
export PUSHWEAVE_JWT_SECRET="$(openssl rand -hex 32)"
export SPRING_DATA_REDIS_HOST=127.0.0.1
export SPRING_DATA_REDIS_PORT=6379
java -jar target/pushweave-0.1.0.jar
```

在所有节点上使用相同的用户目录、命名空间、保留规则与密钥。节点先写入每位收件人的收件箱，再通过 Redis Pub/Sub 通知在线设备。历史查询和重连补发依赖 Redis 中的记录。请按需要配置 Redis 持久化，限制访问 Redis 的客户端，并根据环境配置认证与 TLS。

### Docker

```sh
docker build -t pushweave .
docker run --rm -p 127.0.0.1:8080:8080 -e PUSHWEAVE_ADMIN_KEY pushweave
```

容器内部监听 `0.0.0.0`。以上命令仅将端口发布到本机。公开部署时配置 HTTPS/WSS、请求大小和速率限制，并避免在代理日志中记录令牌。

## 开发与测试

```sh
# 单节点，内存收件箱
mvn clean verify

# 在回环地址使用独立的测试 Redis，启动两个应用节点
PUSHWEAVE_TEST_REDIS_PORT=6379 mvn clean verify
```

测试使用随机端口、临时密钥和随机 Redis 命名空间。GitHub Actions 同时验证两种模式，并在容器中运行示例客户端。

## License

[MIT](LICENSE)
