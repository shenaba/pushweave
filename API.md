# PushWeave API

**简体中文** · [English](API.en.md) · [返回 README](README.md)

本机默认 HTTP 地址为 `http://127.0.0.1:8080`。请求体和响应体均为 JSON，成功响应为 `{"code":0,"data":...}`。请按 HTTP 状态码处理错误，例如参数无效返回 400，身份验证失败返回 401。

## 认证和权限

所有 HTTP 请求使用 `Authorization: Bearer <凭据>`。管理密钥供受信任的服务端使用。客户端只接收自己的用户 JWT。用户 ID、角色和权限由服务端目录决定。

| 方法 | 路径 | 凭据 | 用途 |
| --- | --- | --- | --- |
| POST | `/message/token` | 管理密钥 | 用 `{"userId":"alice"}` 换取 `data.token` 和 `data.expiresIn`（秒） |
| GET | `/message/send/options` | 管理密钥 | 获取用户、公司、单位、岗位、角色和权限的可选 ID |
| POST | `/message/send/preview/{scope}` | 管理密钥 | 预览收件范围，仅查询，不推送或写入收件箱 |
| POST | `/message/send/users` | 管理密钥 | 按用户发送，要求 `users` 非空 |
| POST | `/message/send/matched` | 管理密钥 | 按条件筛选用户，至少提供一项用户或分组条件 |
| POST | `/message/send/matched/allow-all` | 管理密钥 | 在指定的 `companyId` 范围内广播，可叠加筛选条件 |
| GET | `/message/online/{user}` | 管理密钥 | 查询活跃的 WebSocket 连接数，Redis 模式下合计所有节点 |
| GET | `/message/activity/{user}/{task}` | 管理密钥 | 查询用户最近 60 秒内是否发送过指定任务的心跳 |
| GET | `/message/msg/getUnreadMessages` | 用户 JWT | 查询当前用户的未读消息 |
| GET | `/message/msg/getAllMessages` | 用户 JWT | 查询历史，可用 `dateFrom` 和 `dateTo` 过滤时间 |
| POST | `/message/msg/markAsRead` | 用户 JWT | 用 `{"msgIds":["消息ID"]}` 批量标记已读 |

## 预览群发范围

`GET /message/send/options` 返回按字段去重、排序的候选值。发送时 `companyId` 取单个字符串，其余字段 `users`、`deptIds`（单位 / 部门）、`postIds`（岗位）、`roleIds` 和 `permissions` 取数组。

预览路径中的 `scope` 可选 `users`、`matched`、`company`，分别对应按用户发送、条件群发和公司广播。请求体只需传入筛选条件。预览与发送使用相同的匹配规则，发送时会重新计算收件人。

例如向 `POST /message/send/preview/matched` 提交 `{"deptIds":["studio"],"postIds":["editor","designer"]}`，示例目录返回 `{"code":0,"data":{"recipients":2,"users":["alice","bob"]}}`。人数包含所有匹配用户，列表只展示按 ID 排序的前 20 人。

## 按条件推送

向 `POST /message/send/matched` 发送以下内容。在默认示例目录中，只有 Alice 同时满足这些条件。

```json
{
  "companyId": "north",
  "deptIds": ["studio"],
  "postIds": ["editor", "designer"],
  "roleIds": ["writer"],
  "permissions": ["publish"],
  "message": {
    "type": "NOTICE",
    "from": "editorial",
    "title": "文章已发布",
    "body": "第一期周刊已上线",
    "data": {"articleId": 42},
    "requireAck": true
  }
}
```

- `users`、`deptIds`、`postIds`、`roleIds` 和 `permissions` 都是字符串数组。一个数组中只需命中一项，不同条件必须同时满足。空数组表示忽略该条件。
- `companyId` 是单个字符串。只指定公司时使用 `/matched/allow-all`。没有跨公司无条件广播接口。
- 显式指定未知用户会返回 400。有效筛选没有匹配对象时返回 `recipients: 0`。
- `message.type` 必须是非空字符串，`requireAck` 是可选的布尔值。服务端统一生成 `id` 和毫秒时间戳 `time`，覆盖传入的同名字段。编码后的单条消息上限为 64 KiB。
- 返回值示例为 `{"code":0,"data":{"id":"27b4...","recipients":1}}`。人数按匹配用户统计，包含离线用户。发送成功仅说明服务已接受消息。

## WebSocket

连接 `ws://127.0.0.1:8080/ws`。支持自定义握手头的客户端请使用 `Authorization: Bearer <用户 JWT>`。同源浏览器可用 `/ws?token=<用户 JWT>`，请确保代理和访问日志忽略查询参数。令牌到期后需获取新令牌并重连。

每个通知帧都是一个 JSON 对象，包含发送时的 `message` 字段内容以及服务端生成的 `id` 和 `time`。同一用户的在线设备都会接收实时推送。

| 客户端文本帧 | 服务行为 |
| --- | --- |
| `PING` | 返回 `PONG`。建议每 30 秒发送一次，空闲超过 90 秒会断开 |
| `{"type":"ACK","id":"消息ID"}` | 确认当前用户已收到这条消息，停止后续重连补发 |
| `{"type":"TASK_PAGE_HEARTBEAT","data":{"taskId":"draft"}}` | 将当前用户在指定任务上的活跃时间延长至 60 秒 |
| 不支持的命令 | 返回 `INVALID_COMMAND` |

任务 ID 支持 1 至 128 个英文字母、数字、点、下划线或连字符。

### 可选的 ACK 回执

普通 ACK 保持静默。若需要确认服务端是否处理了这条 ACK，可以从接收端发送以下文本帧。

```json
{"type":"ACK","id":"消息ID","receipt":true}
```

服务端处理后只向提交 ACK 的连接返回回执。

```json
{"type":"ACK_RECEIPT","messageId":"消息ID","acknowledged":true,"time":1798000000000}
```

`acknowledged: true` 表示本次操作清除了当前用户的待送达标记。`false` 表示没有匹配的待送达记录，例如重复确认、记录过期或消息不参与离线补发。`time` 是服务端的 Unix 毫秒时间戳。回执不改变未读状态。

### 补发与已读

1. 连接建立后，服务端按时间从早到晚补发当前用户待送达的消息。离线规则排除的类型只实时推送。
2. 默认情况下，至少一台设备成功写出消息后即结束补发。对于 `requireAck: true` 的消息，须有一台设备明确发送 ACK。未收到 ACK 时将在下次重连时补发，不做定时重试。
3. 送达和阅读分别记录。ACK 不会清除未读标记，标记已读也不会代替 ACK。所有设备共享同一用户的状态。
4. 历史和未读接口返回 JSON 对象数组，按时间倒序排列。`dateFrom`、`dateTo` 使用 Unix 毫秒时间戳，包含两端。过期或超过容量的消息会从可查询和可补发范围中移除。

连接切换期间可能重复投递，客户端应按 `id` 去重。跨用户写入不会作为单个事务提交。Redis Pub/Sub 短暂断连时可能错过实时推送，可通过历史查询或重连补收仍在保留期的待送达消息。

### 多端连接和群发

每个连接有独立的 90 秒在线记录。建议在每个标签页单独发送 `PING`。同一连接对最近的消息 ID 去重，换设备或重连仍可能再次收到未确认的消息。Redis 模式下，发送端按用户写入索引后发布原始条件，接收节点再用同一套规则匹配本机连接。请保持节点间的目录一致。详见 [架构图](README.md#架构图)。
