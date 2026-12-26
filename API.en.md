# PushWeave API

[简体中文](API.md) · **English** · [Back to the README](README.en.md)

The default local HTTP address is `http://127.0.0.1:8080`. Use JSON for request bodies. Successful responses have the shape `{"code":0,"data":...}`. Check the HTTP status for errors. Invalid parameters return 400 and authentication failures return 401.

## Authentication and endpoints

Send `Authorization: Bearer <credential>` on each HTTP request. Trusted backends use the admin key. Clients receive a JWT for their own user ID. The server uses the directory to resolve identities, roles and permissions.

| Method | Path | Credential | Purpose |
| --- | --- | --- | --- |
| POST | `/message/token` | Admin key | Exchange `{"userId":"alice"}` for `data.token` and `data.expiresIn` in seconds |
| GET | `/message/send/options` | Admin key | List selectable user, company, department, position, role and permission IDs |
| POST | `/message/send/preview/{scope}` | Admin key | Preview recipients without sending or writing to inboxes |
| POST | `/message/send/users` | Admin key | Send to an explicit, nonempty `users` list |
| POST | `/message/send/matched` | Admin key | Target at least one user or group filter |
| POST | `/message/send/matched/allow-all` | Admin key | Broadcast within a required `companyId`, optionally narrowing the audience with more filters |
| GET | `/message/online/{user}` | Admin key | Count active WebSocket connections across nodes when using Redis, or locally in memory mode |
| GET | `/message/activity/{user}/{task}` | Admin key | Check whether the user sent a heartbeat for this task in the last 60 seconds |
| GET | `/message/msg/getUnreadMessages` | User JWT | List the current user’s unread messages |
| GET | `/message/msg/getAllMessages` | User JWT | List history, optionally bounded by `dateFrom` and `dateTo` |
| POST | `/message/msg/markAsRead` | User JWT | Mark a batch as read with `{"msgIds":["message-id"]}` |

## Preview recipients

`GET /message/send/options` returns distinct, sorted IDs for each field. When sending, use a single string for `companyId` and arrays for `users`, `deptIds`, `postIds`, `roleIds` and `permissions`.

Use `users`, `matched` or `company` as the preview scope for direct, filtered or company-wide delivery. Submit only the filters. The server uses the same matching rules for preview and delivery and resolves the audience again when sending.

For example, post `{"deptIds":["studio"],"postIds":["editor","designer"]}` to `/message/send/preview/matched`. With the sample directory the response is `{"code":0,"data":{"recipients":2,"users":["alice","bob"]}}`. The count includes every match and the list contains the first 20 IDs in sorted order.

## Targeting recipients

Send the following body to `POST /message/send/matched`. Only Alice matches every filter in the [sample directory](src/main/resources/users.json).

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
    "title": "Article published",
    "body": "The first issue is live",
    "data": {"articleId": 42},
    "requireAck": true
  }
}
```

- `users`, `deptIds`, `postIds`, `roleIds` and `permissions` are arrays of strings. Any value in a given array may match. All supplied filters must match. Empty arrays are ignored.
- `companyId` is a single string. Use `/message/send/matched/allow-all` for a company-wide broadcast. Unfiltered broadcasts across companies are disabled.
- An unknown explicit user ID returns 400. A valid filter that matches no users returns `recipients: 0`.
- `message.type` must be a nonempty string. `requireAck` is an optional boolean. The server assigns `id` and `time` (Unix milliseconds), overwriting any supplied values. Each encoded message is limited to 64 KiB.
- A response such as `{"code":0,"data":{"id":"27b4...","recipients":1}}` reports the number of matching users, including offline users. A successful request confirms acceptance only.

## WebSocket

Connect to `ws://127.0.0.1:8080/ws`. Prefer `Authorization: Bearer <user JWT>` when custom handshake headers are available. Same-origin browser clients can use `/ws?token=<user JWT>`. Exclude query strings from proxy and access logs. Obtain a fresh token and reconnect when the current token expires.

Each notification frame contains the contents of the original `message` object plus the server-generated `id` and `time`. The server sends live notifications to all connected devices for a user.

| Client text frame | Server behavior |
| --- | --- |
| `PING` | Replies `PONG`. Send every 30 seconds. Connections close after 90 seconds of inactivity. |
| `{"type":"ACK","id":"message-id"}` | Confirms delivery for the current user and stops replay on reconnect |
| `{"type":"TASK_PAGE_HEARTBEAT","data":{"taskId":"draft"}}` | Marks the user active on the task for another 60 seconds |
| Unsupported command | Replies `INVALID_COMMAND` |

Task IDs can contain 1–128 ASCII letters, digits, dots, underscores or hyphens.

### Optional ACK receipts

Standard ACKs remain silent. To request a server receipt, send the following text frame from the receiving client.

```json
{"type":"ACK","id":"message-id","receipt":true}
```

The server replies only to the connection that sent the ACK.

```json
{"type":"ACK_RECEIPT","messageId":"message-id","acknowledged":true,"time":1798000000000}
```

`acknowledged: true` means this operation removed the pending flag for the current user. A value of `false` means no matching pending record existed, for example after a duplicate ACK, expiry or exclusion from replay. The server supplies `time` in Unix milliseconds. Receipts do not change unread state.

### Replay and read state

1. On connection, pending messages replay oldest first. Types excluded by offline rules receive live delivery only.
2. By default, replay stops after a successful write to at least one device. For `requireAck: true`, any one device must send an ACK. Unacknowledged messages replay on reconnect without periodic retries.
3. Delivery and read state are independent and shared across the user’s devices. An ACK leaves a message unread. Marking it read does not substitute for an ACK.
4. History and unread endpoints return JSON object arrays, newest first. Both `dateFrom` and `dateTo` are inclusive Unix timestamps in milliseconds. Expired and evicted messages are unavailable for queries and replay.

Clients should deduplicate by `id` during reconnects. Writes across recipient inboxes do not form a single transaction. If Redis Pub/Sub briefly disconnects, clients can query history or reconnect for pending messages still within retention limits.

### Devices and group delivery

Each connection has an independent 90-second presence record. Send `PING` from each tab. A connection filters recent duplicate message IDs. Unconfirmed messages can still arrive again on another device or after a reconnect. In Redis mode, the publisher writes per-user indexes before broadcasting the original filters. Each node applies the same rules to local channels. Keep directory snapshots consistent across nodes. See [Architecture](README.en.md#architecture).
