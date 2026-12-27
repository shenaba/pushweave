# WebSocket 压测 · WebSocket benchmarks

[简体中文](#测试方法) · [English](#method)

## 测试方法

使用同一台机器上的独立进程。单机模式启动一个 Java 进程和内存收件箱。双节点模式启动两个 Java 进程，共用一个临时 Redis，按用户编号奇偶均分连接。所有群发都由第一个节点接收。测试使用真实的 JWT 签发、WebSocket 握手、公司广播、未读记录、离线索引和 ACK 回执。

1. 每个测试用例使用新进程、新目录和新密钥。每个用户对应一条连接。32 个工作协程并发申请令牌、握手并立即发送文本 `PING`。只有收到 `PONG` 才算就绪。全部就绪后开始群发。若建连失败，结果单独记录，跳过该档的群发。
2. 使用 `POST /message/send/matched/allow-all` 发送 256 字节 ASCII 正文，加上 JSON 元数据，每条都要求 ACK。每个客户端检查序号、消息 ID 和正文，并发回带 `receipt: true` 的 ACK。服务端返回 `acknowledged: true` 才计入确认。
3. 默认预热 2 轮，逐条发送 10 轮，再同时发出 3 个请求。逐条发送时每轮最多等 35 秒收齐回执，再间隔 150 毫秒。全体连接就绪后才开始每 25 秒一次的分批心跳。最后再对所有连接发送一次心跳，观察 3 秒。每个档位单独统计。
4. 投递耗时从客户端发起 HTTP 调用前开始，到读取完整 WebSocket 文本帧为止。ACK 耗时从同一起点算到收到回执。两者均使用压测进程的单调时钟，包含客户端排队和服务端工作。分位数在该阶段全部实际收到的样本上按最近秩计算。缺失的消息单列，每条连接和消息 ID 只计一次。没有在本轮重连或重试推送。

### 怎么看数据

- `summary.csv` 按连接总数、应用节点数、阶段汇总。`ready` 是通过首次心跳的连接数，`live_at_end` 是关闭测试连接前仍在线的数量。`hold_s` 是建连完成到最后一次心跳观察结束的时间。连接统计和各进程峰值在三个阶段重复显示，只算一次。
- `waves.csv` 每行对应一次广播。比较 `received_at_wait_end` 和 `received` 可以看出有多少消息在该轮等待结束后才收到。回执对应 `acks_at_wait_end` 和 `acks`。`wait_elapsed` 记录实际等待时间。收到完整消息且 ACK 成功，仍可能超出业务时限。
- `missing` 统计整个用例观察结束时未收到的用户与消息组合。`duplicates` 统计同一连接多收到的相同消息。`http_failures` 包含 HTTP 超时和响应校验失败，客户端超时时服务端可能仍在处理。未收到实时推送不代表消息已从收件箱消失。

### 本机运行

从仓库根目录运行。需要 JDK 17、Maven、Go 1.26+、Python 3.9+ 和 Unix `ps`。Redis 组还需要本机有 `redis-server`。先测试小规模，再逐步加压。脚本只连接本机，测试完成后停止自己启动的进程。每次使用新的输出目录。

```sh
mvn clean package
(cd benchmarks && go build -o ../target/pushweave-load .)
export GOMAXPROCS=4
python3 benchmarks/run.py --client target/pushweave-load --out target/run-1 memory:1000 redis:1000
python3 benchmarks/report.py --out target/tables target/run-1/*.json
```

生成的 JSON、日志和 CSV 默认保存在上述命令指定的本机 `target/` 目录下。每种模式的每个档位选一次测试。保留原始日志可导出每轮等待结束时的收件快照。脚本会在各进程采样峰值之和超过 4,500 MiB 时停止测试。

测试大量连接时，每次运行一组，等待本机端口释放后再运行下一组。

```sh
python3 benchmarks/run.py --client target/pushweave-load --out target/single \
  --source-start 15000 --hold 95 memory:30000
# Wait for local source ports to become available again.
python3 benchmarks/run.py --client target/pushweave-load --out target/dual \
  --source-start 15000 --hold 95 redis:30000
```

`--rounds` 设置逐条发送的轮数。`--hold 95` 会在逐条发送的中间暂停，维持心跳直到满载在线达到 95 秒，再完成剩余群发。请为每条连接预留客户端与服务端各一个文件描述符。若出现 `can't assign requested address`，请等待端口回收后再试。可在专用测试环境用 `--source-start 15000` 从回环地址的 15000 到 49151 端口中选择空闲源端口。请避开其他服务所需的端口，不需要修改操作系统参数。

## Method

Each run starts fresh Java processes, test identities and temporary keys. The single node uses in-memory inboxes. The two-node configuration splits clients evenly by user number across two JVMs and one temporary Redis. The first node accepts all company broadcasts. Both paths exercise JWT issuance, WebSocket upgrade, unread and pending indexes, and ACK receipts.

- 32 workers obtain a token per user, connect one socket per user and immediately send a text `PING`. The first `PONG` counts the connection as ready. A partial connection ramp skips the broadcast phase.
- Each `POST /message/send/matched/allow-all` contains a 256-byte ASCII body plus JSON metadata and requires an ACK. Receivers check the sequence, ID and body, then request a receipt. Only positive receipts count as confirmations.
- The default is two warmups, ten sequential broadcasts and three simultaneous requests. Sequential sends allow up to 35 seconds for receipts, followed by a 150 ms gap. Staggered heartbeats run every 25 seconds after ramp-up. A final heartbeat sweep is followed by three seconds of observation.
- Delivery and ACK latency both start immediately before the HTTP call. They end when the client reads a complete notification or receipt, respectively. A single monotonic clock includes client scheduling and server processing. Nearest-rank percentiles pool received samples within each phase. Missing pairs and duplicate deliveries are counted separately by connection and message ID. No reconnects or publish retries occur during a run.

### Reading the results

- `summary.csv` groups results by total connections, application nodes and phase. Compare `ready` after the initial heartbeat to `live_at_end` before teardown. The time from readiness to the end of heartbeat observation, `hold_s`, includes broadcasts. Connection and peak RSS statistics repeat across phases and count only once per run.
- Each row in `waves.csv` is a broadcast. Compare `received_at_wait_end` to `received`, or `acks_at_wait_end` to `acks`, to see how many deliveries or receipts arrived after that wave stopped waiting. The actual wait is in `wait_elapsed`. Even a confirmed delivery can miss an application deadline.
- `missing` counts user and message pairs still absent when observation ended. `duplicates` counts extra copies per connection. `http_failures` includes HTTP timeouts and invalid responses. A timed-out request can still complete on the server. A missing live frame does not establish permanent loss from the inbox.

### Run locally

Run the commands above from the repository root with JDK 17, Maven, Go 1.26+, Python 3.9+ and Unix `ps`. Redis cases require `redis-server` on your PATH. Start small and use a fresh output directory. The runner only uses loopback, writes JSON and logs, and shuts down the processes it starts.

The commands above keep JSON, logs and CSVs under the local `target/` directory. The report command reads JSON files and adjacent client logs. Select one run per topology and load level. Keep the logs for the per-wave snapshots. The runner stops if the sum of sampled peak RSS values exceeds 4,500 MiB. The second command block demonstrates the larger cases. Run one at a time and allow local ports to become available between them.

Use `--rounds` for the number of sequential sends. With `--hold 95`, the client pauses midway through that phase, keeps sending heartbeats until 95 seconds at full load, then resumes publishing. Allow one client and one server file descriptor per connection. If the client runs out of ephemeral ports, wait for sockets to expire between runs. On a dedicated test host, `--source-start 15000` selects available loopback source ports from 15000 through 49151. Avoid ports needed by other services. No system setting changes are required.
