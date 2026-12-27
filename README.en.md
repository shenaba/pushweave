# PushWeave

[简体中文](README.md) · **English**

[![Verify](https://github.com/shenaba/pushweave/actions/workflows/verify.yml/badge.svg)](https://github.com/shenaba/pushweave/actions/workflows/verify.yml)
[![Netty](https://img.shields.io/badge/Netty-4.1-20476B)](src/main/java/io/github/shenaba/pushweave/netty)
[![Java 17](https://img.shields.io/badge/Java-17-2671B8)](pom.xml)
[![License](https://img.shields.io/badge/license-MIT-16856B)](LICENSE)

PushWeave is a **Netty-based WebSocket notification service** built with Java 17 and Spring Boot. Send JSON over HTTP and deliver it to every connected device over WebSocket. Offline users receive pending messages when they reconnect. Start with an in-memory inbox on one node, or share inboxes across nodes with Redis.

[WebSocket playground](#websocket-playground) · [Quick start](#quick-start) · [Architecture](#architecture) · [Delivery flow](#delivery-flow) · [Examples](#examples) · [Configuration and deployment](#configuration-and-deployment) · [API reference](API.en.md)

## WebSocket playground

Run the local demo from the repository root with JDK 17 and Maven 3.9. The JAR includes the browser client. No frontend build, credentials or Redis instance are required.

```sh
mvn clean package
java -jar target/pushweave-0.1.0.jar --spring.profiles.active=playground
```

Open the [local WebSocket playground](http://127.0.0.1:8080/). Use the language switch in the upper right to choose English or Chinese. **Use the same host and port for every demo tab.** Each playground process has independent in-memory inboxes.

1. Select `alice` and click **Connect**. Keep the default recipient and **Require ACK** enabled, then click **Send message**.
2. In **Live**, inspect the HTTP acceptance and the incoming WebSocket message. Click **Send ACK** and open **ACKs** to check the server receipt. Enable **Auto ACK** to acknowledge subsequent incoming messages automatically.
3. Open **Unread** and click **Mark read**. Delivery and read state are independent. Click **PING** to measure the round trip.
4. To try offline replay, send to `bob`, then connect as `bob` in a second tab. Receipts appear on the receiving connection that sent the ACK. Disconnecting clears local activity while server-side unread messages remain available.

### Test group delivery

After connecting, choose an audience in **Compose**. The page loads options from the user directory and previews the match count and first 20 user IDs, including offline users. Sending is disabled when nobody matches.

| Audience | Example | Recipients |
| --- | --- | --- |
| Users | Select `bob` and `chen`, then deselect the default `alice` | `bob`, `chen` |
| Group | Department `studio` | `alice`, `bob` |
| Group | Add position `editor` to department `studio` | `alice` |
| Group | Positions `editor` and `designer`, plus role `reviewer` | `bob` |
| Company | Select `north`, review the company, count and title, then confirm | `alice`, `bob` |

Choose at most one company. Departments, positions, roles, permissions and users support multiple selections. A recipient must match at least one value in each selected row. Use **Company** for company-wide broadcasts. Switching audience modes clears the previous selection.

![PushWeave showing a push, its delivery and the server acknowledgement](docs/playground-en.png)

**Local testing only.** The `playground` profile binds to `127.0.0.1`, uses an ephemeral signing key and in-memory inboxes, and offers three sample identities, `alice`, `bob` and `chen`. Anyone who can access this demo can choose any sample identity. Keep it off public proxies and use test data only. Press Ctrl+C to stop. Restarting clears demo messages.

The same page works in normal mode. User JWTs allow receiving notifications, checking unread messages, marking them read and sending ACKs and PINGs. On a local test server, a dedicated development admin key also enables token issuance and publishing. Never enter a production key. The page persists only the language preference.

## Quick start

Install JDK 17, Maven 3.9, OpenSSL and curl. These Bash and Zsh commands use the [sample users](src/main/resources/users.json) and require port 8080 to be free. Skip the first two lines if you are already in the repository root.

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

The response `{"code":0,"data":false}` means the service is ready. The `false` value means Alice has not sent a heartbeat for the demo task. Check `target/pushweave.log` for startup logs. Keep using the same terminal for the remaining commands.

### Run the end-to-end demo

With Node.js 22.4 or later, run the [sample client](examples/demo.mjs). It gets a token for Alice, opens a WebSocket, sends a notification, acknowledges it and verifies the change in unread state. Each run generates a new message ID.

```sh
node examples/demo.mjs
```

```text
Connected as alice
Received <message-id>
Acknowledged and marked as read
```

> The demo acts as both server and client. In an application, keep `PUSHWEAVE_ADMIN_KEY` on your trusted backend. Authenticate the user there and give the client only that user’s JWT.

## Architecture

Spring Boot shares one Reactor Netty listener between HTTP and WebSocket. After the upgrade, native Netty handlers aggregate frames, detect idle clients and process commands. Each channel carries a `UserSession`, so one user can have multiple devices. Worker threads handle authentication and Redis operations outside the network event loops.

```mermaid
flowchart TB
    App["Application server"] -->|Admin key| API["HTTP API · MessageApi"]
    Dir["UserDirectory · snapshot"] -->|Match recipients| API
    Dir -->|Bind profile| Auth["WebSocketAuthHandler"]
    Client["User devices"] -->|/ws handshake| Auth
    Auth --> Manager["SessionManager · ChannelGroup and user/company indexes"]
    API -->|Single node| Local[("In-memory inbox")]
    API -->|Multiple nodes| Redis[("Redis · shared bodies and personal indexes")]
    Local --> Event["Spring · SendMessageEvent"]
    Redis -->|Pub/Sub| Listener["RedisMessageListener"]
    Listener --> Event
    Event --> Match["WebSocketSendEventHandler · match local channels"]
    Manager --> Match
    Match -->|Netty text frame| Client
    Client -->|PING and ACK| Handler["WebSocketHandler"]
    Handler --> Manager
    Handler -->|Acknowledge| Inbox["Local or Redis inbox"]
    Client -.->|JWT · List and mark read| API
    classDef service fill:#e5efff,stroke:#3765a2,color:#132f59
    classDef storage fill:#dff6ee,stroke:#238266,color:#134838
    class API,Auth,Manager,Match,Handler service
    class Local,Redis storage
```

| Mode | How delivery works | What survives a restart |
| --- | --- | --- |
| Single node, default | `LocalInbox` shares message bodies in memory and publishes Spring events to local connections. | A restart clears all inboxes. It also invalidates tokens unless you set a fixed JWT secret. |
| Redis | `RedisInbox` stores one body, updates each user’s indexes with Lua, then broadcasts the original filters and message. Each node checks its own connections. | App restarts preserve messages held in Redis. Redis restarts depend on its persistence settings. |

**Group delivery and sessions** use the same matching rules as previews and inboxes. Explicit users and companies have channel indexes. Other filters scan the local channel pool. Group broadcasts carry the filters without expanding the roster on the wire. Redis tracks each connection for 90 seconds independently, so closing one device leaves the others online. Pending delivery never depends on presence counts.

**Integration points** are Spring beans. Implement [UserDirectory](src/main/java/io/github/shenaba/pushweave/UserDirectory.java) to supply a startup snapshot mapping user IDs to profiles from your identity service. The default reads `users.json`. Implement [Authentication](src/main/java/io/github/shenaba/pushweave/Authentication.java) to replace default JWT handling, including admin checks, credential issuance and authentication. Use consistent IDs, directory snapshots and authentication settings across nodes.

## Delivery flow

The diagram follows one recipient under the default replay policy. If nobody matches, the API returns `recipients: 0`. A push can reach multiple users, and each user can have several connected devices.

```mermaid
flowchart TD
    Start["Validate request and match users"] --> Body["Store one message body"]
    Body --> Save["Update history, unread and pending indexes per user"]
    Save --> Notify["Broadcast filters and message, match local channels"]
    Notify --> Send["Deduplicate by channel and ID, send to online devices"]
    Send -->|Write OK, no ACK required| Done["Clear pending flag"]
    Send -->|Write OK, ACK required| Ack{"Got ACK?"}
    Send -->|Offline or all writes failed| Wait["Keep pending"]
    Ack -->|Yes| Done
    Ack -->|No| Wait
    Wait -->|Reconnect while retained| Send
    classDef done fill:#dff6ee,stroke:#238266,color:#134838
    classDef pending fill:#fff1d6,stroke:#bb7927,color:#683f0e
    class Done done
    class Wait pending
```

| Signal | What it tells you |
| --- | --- |
| The API returns `recipients: 1` | One user matched. They may still be offline. |
| A device sends `ACK` | For `requireAck: true`, an acknowledgement from any device stops replay for that user. |
| A client calls `markAsRead` | The message leaves that user’s unread list and stays in history. Marking it read does not acknowledge delivery. |

On reconnect, the server replays pending messages in chronological order. It does not retry on a timer. Expired or evicted messages leave the replay queue. Clients should deduplicate by `id` because reconnecting can produce duplicate frames.

## Examples

Send Alice a comment notification while she is offline, then reconnect as Alice and mark it read. Complete the [quick start](#quick-start) and install `jq` and Node.js 22.4+. Run these steps in order in the same terminal with Alice’s other clients disconnected.

### 1. Issue a token for Alice

The token is valid for one hour. Run this step and the next one on the trusted backend.

```sh
ALICE_TOKEN=$(curl -fsS "$BASE/message/token" \
  -H "Authorization: Bearer $PUSHWEAVE_ADMIN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"userId":"alice"}' | jq -er '.data.token')
```

### 2. Send a notification while Alice is offline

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

Expect `code: 0` and `data.recipients: 1`. The example saves the server-generated `data.id` so the client can pick out this particular message.

### 3. Connect and acknowledge delivery

This client receives the replayed message, prints `New comment 42`, sends an ACK and closes the socket. For longer sessions, send the text frame `PING` every 30 seconds and expect `PONG`. The server closes idle connections after 90 seconds and closes sessions when their tokens expire.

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

The example passes the user token in the handshake URL. Prefer `Authorization: Bearer <user JWT>` when the client supports custom handshake headers. For browsers, use a same-origin connection and exclude query strings from proxy and access logs.

### 4. Check unread state

The message is still unread after the ACK. The two queries below should print `1` before marking it read and `0` afterwards. Use `GET /message/msg/getAllMessages` to look up the message in history.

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

### 5. Target a role and permission

Both `alice` and `bob` work in the `studio` department at `north` and match one of the listed roles. Only `alice` has the `publish` permission, so `recipients` is `1`. Remove the `permissions` filter to reach both users.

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

A user must match every supplied field and at least one value in each nonempty array. To broadcast to one company, use `POST /message/send/matched/allow-all` with `companyId`. See the [API reference](API.en.md) for request and response details.

Stop the background process from the quick start when you finish. The deployment examples below reuse the exported admin key.

```sh
kill "$PW_PID"
unset ALICE_TOKEN MESSAGE_ID PUSH PW_PID
```

## Configuration and deployment

| Environment variable | Default | Purpose |
| --- | --- | --- |
| `PUSHWEAVE_ADMIN_KEY` | Required | Random key of at least 32 characters for token issuance, pushes and activity checks |
| `PUSHWEAVE_JWT_SECRET` | Generated at startup in single-node mode | At least 32 characters, different from the admin key. Required in Redis mode. |
| `PUSHWEAVE_DIRECTORY` | `classpath:users.json` | User directory file |
| `SERVER_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `8080` | HTTP and WebSocket bind address |
| `PUSHWEAVE_REDIS` | `false` | Set to `true` for shared inboxes and cross-node delivery |
| `PUSHWEAVE_NAMESPACE` | `pushweave` | Redis key and channel prefix. Use a distinct value per deployment. |
| `SPRING_DATA_REDIS_HOST` / `SPRING_DATA_REDIS_PORT` | `localhost` / `6379` | Redis connection address |

### User directory and retention

Copy and edit the [sample directory](src/main/resources/users.json) before exposing the service. Git ignores `users.json` at the repository root. Restart the application to reload the file.

```sh
cp -n src/main/resources/users.json ./users.json
export PUSHWEAVE_DIRECTORY="file:$PWD/users.json"
```

Top-level keys are unique user IDs within a deployment. Use 1–128 ASCII letters, digits, dots, underscores, hyphens or `@`. Each inbox keeps the most recent 500 messages for up to 15 days by default. Override the [defaults](src/main/resources/application.yml) in `config/application.yml` under the working directory.

```yaml
pushweave:
  inbox-size: 1000
  retention: 7d
  offline:
    exclude-types: [TYPING]
  unread:
    include-types: [NOTICE, ALERT]
```

This example retains up to 1,000 messages per inbox for up to seven days. It excludes `TYPING` from replay and counts only `NOTICE` and `ALERT` as unread. Rules match type names exactly. Exclusions take precedence and an empty inclusion list allows all types. History is independent of both rules.

### Multiple nodes with Redis

Start Redis and keep the admin key from the quick start. Generate the following JWT secret once. Share the keys, user directory, Redis namespace and retention rules across nodes.

```sh
export PUSHWEAVE_REDIS=true
export PUSHWEAVE_JWT_SECRET="$(openssl rand -hex 32)"
export SPRING_DATA_REDIS_HOST=127.0.0.1
export SPRING_DATA_REDIS_PORT=6379
java -jar target/pushweave-0.1.0.jar
```

Configure Redis persistence, access control, authentication and TLS for your deployment. A Pub/Sub interruption can cause missed live pushes. Use history or reconnect to replay pending messages still within retention limits.

**Upgrading an existing PushWeave installation** preserves reads of per-user message bodies until expiry or eviction. New messages share one body per ID until its TTL expires. The channel has changed to `<namespace>:broadcast:v2`. Pause publishers, upgrade every node in a namespace together, then resume publishing. Avoid mixing versions. Nodes with a different directory revision log a warning and skip the live broadcast. Align the directories and reconnect to replay pending messages still within retention.

### Docker

This runs a single node and publishes the port only on the host’s loopback interface. The process inside the container binds to `0.0.0.0`. Use HTTPS and WSS for public deployments and set request size and rate limits.

```sh
docker build -t pushweave .
docker run --rm -p 127.0.0.1:8080:8080 -e PUSHWEAVE_ADMIN_KEY pushweave
```

## Development and testing

The first command uses an in-memory inbox. The second starts two application nodes against a dedicated local test Redis. Tests use random application ports, temporary credentials and a random Redis namespace.

```sh
mvn clean verify
PUSHWEAVE_TEST_REDIS_PORT=6379 mvn clean verify
```

[GitHub Actions](.github/workflows/verify.yml) checks both modes and runs the demo client against the Docker container.

## License

[MIT](LICENSE)
