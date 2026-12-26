# PushWeave

**简体中文** · [English](README.en.md)

[![Verify](https://github.com/shenaba/pushweave/actions/workflows/verify.yml/badge.svg)](https://github.com/shenaba/pushweave/actions/workflows/verify.yml)
[![Java 17](https://img.shields.io/badge/Java-17-2671B8)](pom.xml)
[![License](https://img.shields.io/badge/license-MIT-16856B)](LICENSE)

PushWeave 是一个独立的 Java 17 消息推送服务。后端通过 HTTP 发送 JSON，用户的在线设备通过 WebSocket 接收通知。用户离线时，服务会保留待送达的消息，在重连后补发。单机可直接使用内存收件箱，多实例部署可用 Redis 共享消息。

[可视化测试台](#可视化测试台) · [快速开始](#快速开始) · [架构图](#架构图) · [消息推送流程图](#消息推送流程图) · [使用示例](#使用示例) · [配置与部署](#配置与部署) · [API 参考](API.md)

## 可视化测试台

在仓库根目录使用 JDK 17 和 Maven 3.9 启动本地演示。页面随 JAR 打包，无需安装前端依赖、配置密钥或启动 Redis。

```sh
mvn clean package
java -jar target/pushweave-0.1.0.jar --spring.profiles.active=playground
```

打开 [本机 WebSocket 测试台](http://127.0.0.1:8080/)，右上角可切换中文和英文。

1. 选择 `alice` 并点击 **连接**。保留默认收件人和“请求 ACK 回执”，点击 **发送消息**。
2. 在 **实时消息** 中查看 HTTP 受理结果和收到的 WebSocket 消息。点击 **发送 ACK**，然后在 **ACK 回执** 中检查服务端确认结果。开启“自动 ACK”可自动确认后续收到的消息。
3. 切换到 **未读消息**，点击 **标为已读**。ACK 和已读独立记录。点击 **PING** 可查看往返延迟。
4. 测试离线补发时，先给 `bob` 发送一条消息，再在另一个标签页以 `bob` 连接。回执显示在提交 ACK 的接收端。断开连接会清空当前页面记录，服务端未读消息仍可查询。

### 群发测试

连接后，在 **发送消息** 面板选择发送范围。页面会从用户目录加载候选值。发送前可预览匹配人数和前 20 个用户 ID，人数包含离线用户。没有匹配对象时，发送按钮会禁用。

| 发送范围 | 示例 | 实际收件人 |
| --- | --- | --- |
| 指定用户 | 同时选择 `bob` 和 `chen`，取消默认选中的 `alice` | `bob`、`chen` |
| 条件群发 | 单位 / 部门选 `studio` | `alice`、`bob` |
| 条件群发 | 在 `studio` 基础上加岗位 `editor` | `alice` |
| 条件群发 | 岗位同时选 `editor`、`designer`，再选角色 `reviewer` | `bob` |
| 全公司广播 | 选择 `north`，核对公司、人数和标题后确认广播 | `alice`、`bob` |

每次可选一家公司，单位、岗位、角色、权限和用户均支持多选。同一栏内满足任一项即可，不同栏的条件必须同时满足。勾选公司后若没有其他筛选条件，请使用 **全公司广播**。切换发送范围时会清空之前的筛选条件。

![PushWeave 测试台中的推送、接收和服务端回执](docs/playground-zh.png)

**使用范围**　`playground` 只供本机临时体验。它绑定 `127.0.0.1`，使用临时签名密钥和内存收件箱，仅提供 `alice`、`bob`、`chen` 三个示例用户。能访问该演示的本机用户可以切换这些身份。请勿用于真实数据或通过代理对外开放。按 Ctrl+C 停止，重启后清空演示消息。

常规模式也提供同一页面。用户 JWT 可以接收通知、查询未读、标为已读以及发送 ACK 和 PING。在本机测试服务上，可输入专用的开发管理密钥签发令牌和发送通知。不要输入生产密钥。页面仅保存语言偏好。

## 快速开始

准备 JDK 17、Maven 3.9、OpenSSL 和 curl。以下命令适用于 Bash 或 Zsh，使用默认的[示例用户](src/main/resources/users.json)。请确保本机 8080 端口空闲。已在仓库根目录时，跳过前两行。

```sh
git clone https://github.com/shenaba/pushweave.git
cd pushweave
mvn clean verify

export PUSHWEAVE_ADMIN_KEY="$(openssl rand -hex 32)"
BASE="http://127.0.0.1:8080"
java -jar target/pushweave-0.1.0.jar >target/pushweave.log 2>&1 &
PW_PID=$!
curl -fs --retry 15 --retry-delay 1 --retry-connrefused -w '\n' \
  -H "Authorization: Bearer $PUSHWEAVE_ADMIN_KEY" "$BASE/message/activity/alice/demo"
```

看到 `{"code":0,"data":false}` 就说明服务就绪。`false` 表示 Alice 还没有为示例任务发送心跳。启动日志在 `target/pushweave.log`，后续命令在同一个终端执行。

### 运行端到端演示

安装 Node.js 22.4 或更高版本后，运行[示例客户端](examples/demo.mjs)。脚本会为 Alice 申请令牌，建立 WebSocket 连接，发送一条通知，回传 ACK，再验证未读状态的变化。输出中的消息 ID 每次都会变化。

```sh
node examples/demo.mjs
```

```text
Connected as alice
Received <message-id>
Acknowledged and marked as read
```

> 演示脚本同时扮演后端和客户端。实际接入时，只有可信后端持有 `PUSHWEAVE_ADMIN_KEY`。后端验证用户身份后，只把该用户的 JWT 交给客户端。

## 架构图

HTTP 和 WebSocket 共用一个端口。服务启动时读取用户目录，依据用户 ID、公司、部门、岗位、角色和权限筛选收件人。服务根据部署模式选择图中的一种收件箱。

```mermaid
flowchart TB
    App["业务后端"] -->|管理密钥| API["HTTP API · MessageApi"]
    Dir["用户目录 · users.json"] -->|筛选收件人| API
    API -->|单机| Local[("内存收件箱")]
    API -->|多节点| Redis[("Redis 共享收件箱")]
    Local -->|本地事件| WS["各节点的 WebSocket 连接"]
    Redis -->|Redis Pub/Sub| WS
    WS <-->|/ws · 通知与 ACK| Client["用户设备"]
    Client -.->|JWT · 查询与标记已读| API
    classDef service fill:#e5efff,stroke:#3765a2,color:#132f59
    classDef storage fill:#dff6ee,stroke:#238266,color:#134838
    class API,WS service
    class Local,Redis storage
```

| 模式 | 消息如何到达设备 | 重启后的行为 |
| --- | --- | --- |
| 单机，默认 | `LocalInbox` 写入内存后发布本地事件，当前进程推送给在线设备 | 消息清空。未配置固定 JWT 密钥时，旧令牌也会失效 |
| Redis | `RedisInbox` 先写入各用户的收件箱，再通过 Pub/Sub 通知各节点。每个节点向本机连接推送 | 应用重启后可继续读取 Redis 中保留的消息。Redis 重启后的数据取决于持久化配置 |

## 消息推送流程图

下图展示默认离线规则下每位收件人的推送流程。没有匹配用户时，接口直接返回 `recipients: 0`。一次请求可以匹配多位用户，同一用户的多个在线设备都能收到推送。

```mermaid
flowchart TD
    Start["验证请求并筛选收件人"] --> Save["写入每位收件人的收件箱"]
    Save --> Send["向在线设备推送"]
    Send -->|写入成功，无需 ACK| Done["清除待送达标记"]
    Send -->|写入成功，需要 ACK| Ack{"收到 ACK？"}
    Send -->|离线或全部写入失败| Wait["保留待送达状态"]
    Ack -->|是| Done
    Ack -->|否| Wait
    Wait -->|保留期内重连| Send
    classDef done fill:#dff6ee,stroke:#238266,color:#134838
    classDef pending fill:#fff1d6,stroke:#bb7927,color:#683f0e
    class Done done
    class Wait pending
```

| 观察到的结果 | 含义 |
| --- | --- |
| 发送接口返回 `recipients: 1` | 匹配到一位用户，可能仍处于离线状态 |
| 设备发回 `ACK` | 对于 `requireAck: true` 的消息，任一设备确认后，该用户重连时就不再补发这条消息 |
| 调用 `markAsRead` | 从该用户的未读列表中移除消息，历史记录仍保留。已读操作不会替代 ACK |

未确认的消息会在重连时按时间从早到晚补发。服务没有定时重试，过期或超出容量的消息不再补发。重连可能遇到重复帧，客户端应按 `id` 去重。

## 使用示例

以下步骤演示 Alice 离线时收到一条评论通知。请先完成[快速开始](#快速开始)，并安装 `jq` 和 Node.js 22.4+。依次在同一终端执行，确保 Alice 的其他客户端已断开。

### 1. 为 Alice 签发令牌

令牌有效期为一小时。此步骤和下一步由可信后端执行。

```sh
ALICE_TOKEN=$(curl -fsS "$BASE/message/token" \
  -H "Authorization: Bearer $PUSHWEAVE_ADMIN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"userId":"alice"}' | jq -er '.data.token')
```

### 2. 向离线用户推送

```sh
PUSH=$(curl -fsS "$BASE/message/send/users" \
  -H "Authorization: Bearer $PUSHWEAVE_ADMIN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{
    "users": ["alice"],
    "message": {
      "type": "NOTICE",
      "title": "New comment",
      "data": {"articleId": 42},
      "requireAck": true
    }
  }')
printf '%s\n' "$PUSH" | jq .
MESSAGE_ID=$(printf '%s' "$PUSH" | jq -er '.data.id')
```

预期返回 `code: 0` 和 `data.recipients: 1`。保存服务端生成的 `data.id`，后面只处理这一条消息。

### 3. 连接 WebSocket 并确认送达

下面的客户端建立连接后会收到补发的消息，打印 `New comment 42`，发送 ACK 后关闭连接。长连接建议每 30 秒发送文本 `PING`，服务端返回 `PONG`。空闲超过 90 秒或令牌过期后，连接会关闭。

```sh
ALICE_TOKEN="$ALICE_TOKEN" MESSAGE_ID="$MESSAGE_ID" node --input-type=module <<'JS'
const url = new URL("ws://127.0.0.1:8080/ws")
url.searchParams.set("token", process.env.ALICE_TOKEN)
const socket = new WebSocket(url)
const timeout = setTimeout(() => {
  console.error("Timed out waiting for the notification")
  process.exitCode = 1
  socket.close()
}, 8000)

socket.onmessage = ({ data }) => {
  if (data === "PONG" || data === "INVALID_COMMAND") return
  const message = JSON.parse(data)
  if (message.id !== process.env.MESSAGE_ID) return
  console.log(message.title, message.data.articleId)
  socket.send(JSON.stringify({ type: "ACK", id: message.id }))
  clearTimeout(timeout)
  socket.close()
}
JS
```

示例通过握手 URL 传入用户令牌。支持自定义请求头的客户端优先使用 `Authorization: Bearer <用户 JWT>`。浏览器请使用同源连接，并让代理和访问日志忽略查询参数。

### 4. 验证未读状态

确认送达后，这条消息仍然未读。下面的两次查询应先输出 `1`，再输出 `0`。历史记录可通过 `GET /message/msg/getAllMessages` 查询。

```sh
count_unread_match() {
  curl -fsS "$BASE/message/msg/getUnreadMessages" \
    -H "Authorization: Bearer $ALICE_TOKEN" |
    jq --arg id "$MESSAGE_ID" '[.data[] | select(.id == $id)] | length'
}

count_unread_match
curl -fsS "$BASE/message/msg/markAsRead" \
  -H "Authorization: Bearer $ALICE_TOKEN" \
  -H 'Content-Type: application/json' \
  -d "$(jq -nc --arg id "$MESSAGE_ID" '{msgIds: [$id]}')" | jq .
count_unread_match
```

### 5. 按角色和权限筛选

`alice` 和 `bob` 都在 `north` 公司的 `studio` 部门，角色分别是 `writer` 和 `reviewer`。两人都符合角色条件。只有 `alice` 拥有 `publish` 权限，因此 `recipients` 为 `1`。去掉 `permissions` 条件后，两人都能收到通知。

```sh
curl -fsS "$BASE/message/send/matched" \
  -H "Authorization: Bearer $PUSHWEAVE_ADMIN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{
    "companyId": "north",
    "deptIds": ["studio"],
    "roleIds": ["writer", "reviewer"],
    "permissions": ["publish"],
    "message": {"type": "REVIEW", "title": "Ready to publish"}
  }' | jq .
```

同一数组内命中任一项即可，不同字段必须同时满足。只按公司广播时，使用 `POST /message/send/matched/allow-all` 并指定 `companyId`。更多请求和响应见 [API 参考](API.md)。

完成示例后，停止快速开始中启动的进程。下方部署示例会继续使用已导出的管理密钥。

```sh
kill "$PW_PID"
unset ALICE_TOKEN MESSAGE_ID PUSH PW_PID
```

## 配置与部署

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `PUSHWEAVE_ADMIN_KEY` | 必填 | 至少 32 个字符的随机管理密钥，用于签发令牌、推送和查询任务活跃度 |
| `PUSHWEAVE_JWT_SECRET` | 单机启动时随机生成 | 至少 32 个字符，与管理密钥不同。Redis 模式必填 |
| `PUSHWEAVE_DIRECTORY` | `classpath:users.json` | 用户目录文件 |
| `SERVER_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `8080` | HTTP 和 WebSocket 监听地址 |
| `PUSHWEAVE_REDIS` | `false` | 设为 `true` 启用共享收件箱和跨节点推送 |
| `PUSHWEAVE_NAMESPACE` | `pushweave` | Redis 键和频道的前缀。不同部署应使用不同前缀 |
| `SPRING_DATA_REDIS_HOST` / `SPRING_DATA_REDIS_PORT` | `localhost` / `6379` | Redis 连接地址 |

### 用户目录与保留规则

对外提供服务前，先复制并编辑[示例用户目录](src/main/resources/users.json)。根目录的 `users.json` 已由 Git 忽略。目录在启动时加载，修改后重启生效。

```sh
cp -n src/main/resources/users.json ./users.json
export PUSHWEAVE_DIRECTORY="file:$PWD/users.json"
```

顶层键是部署内唯一的用户 ID，允许 1 至 128 个英文字母、数字、点、下划线、连字符或 `@`。每个用户默认保留最近 500 条消息，最长 15 天。可在工作目录的 `config/application.yml` 中调整[默认配置](src/main/resources/application.yml)。

```yaml
pushweave:
  inbox-size: 1000
  retention: 7d
  offline:
    exclude-types: [TYPING]
  unread:
    include-types: [NOTICE, ALERT]
```

以上配置将每个收件箱限制为 1,000 条、最长 7 天。`TYPING` 不参与离线补发，只有 `NOTICE` 和 `ALERT` 计入未读。规则精确匹配类型名，排除列表优先，包含列表为空时默认全部包含。历史记录独立于这两项规则。

### Redis 多实例部署

准备可访问的 Redis，保留快速开始中的管理密钥。下面的 JWT 密钥只生成一次，所有节点使用相同的密钥、用户目录、Redis 命名空间和保留规则。

```sh
export PUSHWEAVE_REDIS=true
export PUSHWEAVE_JWT_SECRET="$(openssl rand -hex 32)"
export SPRING_DATA_REDIS_HOST=127.0.0.1
export SPRING_DATA_REDIS_PORT=6379
java -jar target/pushweave-0.1.0.jar
```

按需配置 Redis 的持久化、访问控制、认证和 TLS。Pub/Sub 断连时可能错过实时推送，可查询历史记录，或通过重连补收仍在保留期内的待送达消息。

### Docker

以下命令以默认单机模式启动容器，仅将端口发布到本机。容器内监听 `0.0.0.0`。公开部署时使用 HTTPS 和 WSS，并限制请求大小与频率。

```sh
docker build -t pushweave .
docker run --rm -p 127.0.0.1:8080:8080 -e PUSHWEAVE_ADMIN_KEY pushweave
```

## 开发与测试

第一条命令使用内存收件箱。第二条需要本机独立的测试 Redis，测试会启动两个应用节点，并使用随机端口、临时密钥和随机命名空间。

```sh
mvn clean verify
PUSHWEAVE_TEST_REDIS_PORT=6379 mvn clean verify
```

[GitHub Actions](.github/workflows/verify.yml) 验证两种运行模式，并在 Docker 容器上运行示例客户端。

## 许可证

[MIT](LICENSE)
