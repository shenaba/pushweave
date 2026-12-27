package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.shenaba.pushweave.netty.event.SendMessageEvent;
import io.github.shenaba.pushweave.netty.manager.SessionManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class PushWeaveTest {
    private static final String ADMIN = UUID.randomUUID().toString();
    private static final String SECRET = UUID.randomUUID().toString();
    private static final String NAMESPACE = "test-" + UUID.randomUUID();
    private static final String REDIS_PORT = System.getenv("PUSHWEAVE_TEST_REDIS_PORT");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ReactiveWebServerApplicationContext publisher;
    private static ReactiveWebServerApplicationContext reader;
    private static int publishPort;
    private static int readPort;

    private static ReactiveWebServerApplicationContext start() {
        return (ReactiveWebServerApplicationContext) new SpringApplicationBuilder(PushWeaveApplication.class)
                .run("--server.port=0", "--server.address=127.0.0.1", "--pushweave.admin-key=" + ADMIN,
                        "--pushweave.jwt-secret=" + SECRET, "--pushweave.namespace=" + NAMESPACE,
                        "--pushweave.directory=classpath:users.json", "--pushweave.inbox-size=5",
                        "--pushweave.redis=" + (REDIS_PORT != null), "--spring.data.redis.host=127.0.0.1",
                        "--spring.data.redis.port=" + (REDIS_PORT == null ? "6379" : REDIS_PORT),
                        "--pushweave.offline.exclude-types=EPHEMERAL", "--pushweave.unread.exclude-types=EPHEMERAL");
    }

    @BeforeAll
    static void init() {
        publisher = start();
        reader = REDIS_PORT == null ? publisher : start();
        publishPort = publisher.getWebServer().getPort();
        readPort = reader.getWebServer().getPort();
    }

    @AfterAll
    static void stop() {
        if (reader != null && reader != publisher) {
            reader.close();
        }
        if (publisher != null) {
            publisher.close();
        }
    }

    private static JsonNode call(int port, String path, String key, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/message/" + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + key);
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s response: %s", path, response.body()).isEqualTo(expected);
        return JSON.readTree(response.body()).path("data");
    }

    private static String token(String user) throws Exception {
        return call(publishPort, "token", ADMIN, "{\"userId\":\"" + user + "\"}", 200).get("token").asText();
    }

    private static JsonNode push(String filter, String type, boolean ack) throws Exception {
        String body = "{%s,\"message\":{\"type\":\"%s\",\"requireAck\":%s}}".formatted(filter, type, ack);
        return call(publishPort, "send/matched", ADMIN, body, 200);
    }

    private static JsonNode unread(String token) throws Exception {
        return call(readPort, "msg/getUnreadMessages", token, null, 200);
    }

    @Test
    void playgroundIsDisabledInNormalDeployments() throws Exception {
        var url = "http://127.0.0.1:" + readPort;
        var response = HTTP.send(HttpRequest.newBuilder(URI.create(url + "/playground/token"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"userId\":\"alice\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(404);
        var page = HTTP.send(HttpRequest.newBuilder(URI.create(url + "/")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("PushWeave").doesNotContain(ADMIN, SECRET);
    }

    @Test
    void separatesAdminAndUserCredentials() throws Exception {
        String alice = token("alice");
        call(publishPort, "token", alice, "{\"userId\":\"bob\"}", 401);
        call(publishPort, "token", ADMIN, "{\"userId\":\"absent\"}", 400);
        call(publishPort, "send/users", alice, "{}", 401);
        call(readPort, "msg/getUnreadMessages", ADMIN, null, 401);
        call(readPort, "msg/getUnreadMessages", alice + "bad", null, 401);
        assertThatThrownBy(() -> new Socket("invalid", false)).cause()
                .isInstanceOfSatisfying(WebSocketHandshakeException.class,
                        denied -> assertThat(denied.getResponse().statusCode()).isEqualTo(401));
    }

    @Test
    void refusesUnscopedOrMalformedPushes() throws Exception {
        String north = "{\"companyId\":\"north\",\"message\":{\"type\":\"BULLETIN\"}}";
        call(publishPort, "send/matched", ADMIN, north, 400);
        call(publishPort, "send/matched/allow-all", ADMIN, "{\"message\":{\"type\":\"BULLETIN\"}}", 400);
        call(publishPort, "send/users", ADMIN, north, 400);
        call(publishPort, "send/users", ADMIN, "{\"users\":[\"alice\"]}", 400);
        call(publishPort, "send/matched", ADMIN, "{\"rolIds\":[\"admin\"],\"users\":[\"alice\"]}", 400);
        call(publishPort, "send/users", ADMIN, "{\"users\":[\"unknown\"],\"message\":{\"type\":\"X\"}}", 400);
        call(readPort, "msg/getAllMessages?dateFrom=100&dateTo=90", token("bob"), null, 400);
    }

    @Test
    void previewRequiresAdminAndMatchesTheRealDirectory() throws Exception {
        String alice = token("alice");
        String filter = """
                {"deptIds":["studio"],"roleIds":["writer","reviewer"],"permissions":["publish"]}
                """;
        call(publishPort, "send/options", alice, null, 401);
        call(publishPort, "send/preview/matched", alice, filter, 401);
        assertThat(call(publishPort, "send/options", ADMIN, null, 200).path("users").size()).isEqualTo(3);
        JsonNode result = call(publishPort, "send/preview/matched", ADMIN, filter, 200);
        assertThat(result.path("recipients").asInt()).isOne();
        assertThat(result.path("users").get(0).asText()).isEqualTo("alice");
        call(publishPort, "send/preview/company", ADMIN, "{}", 400);
        call(publishPort, "send/preview/matched", ADMIN, "{}", 400);
        call(publishPort, "send/preview/users", ADMIN, "{}", 400);
        call(publishPort, "send/preview/all", ADMIN, "{}", 400);
    }

    @Test
    void routesToIntersectionIncludingOfflineUsers() throws Exception {
        String alice = token("alice");
        String bob = token("bob");
        String filter = """
                "users":["alice","bob"],"companyId":"north","deptIds":["studio"],
                "roleIds":["writer","reviewer"],"postIds":["editor"],"permissions":["publish"]
                """;
        var result = push(filter, "ARTICLE", false);
        assertThat(result.get("recipients").asInt()).isOne();
        String id = result.get("id").asText();
        assertThat(unread(alice).findValuesAsText("id")).contains(id);
        assertThat(unread(bob).findValuesAsText("id")).doesNotContain(id);
        assertThat(push("\"users\":[\"alice\"],\"companyId\":\"south\"", "X", false)
                .get("recipients").asInt()).isZero();
        assertThat(push("\"roleIds\":[\"writer\"],\"permissions\":[\"preview\"]", "X", false)
                .get("recipients").asInt()).isZero();
    }

    @Test
    void companyBroadcastHasPerUserReadState() throws Exception {
        String alice = token("alice");
        String bob = token("bob");
        var result = call(publishPort, "send/matched/allow-all", ADMIN,
                "{\"companyId\":\"north\",\"message\":{\"type\":\"NEWS\"}}", 200);
        assertThat(result.get("recipients").asInt()).isEqualTo(2);
        String id = result.get("id").asText();
        call(readPort, "msg/markAsRead", bob, "{\"msgIds\":[\"" + id + "\"]}", 200);
        assertThat(unread(bob).findValuesAsText("id")).doesNotContain(id);
        assertThat(unread(alice).findValuesAsText("id")).contains(id);
        assertThat(unread(token("chen")).findValuesAsText("id")).doesNotContain(id);
        var history = call(readPort, "msg/getAllMessages", bob, null, 200);
        assertThat(history.findValuesAsText("id")).contains(id);
        assertThat(call(readPort, "msg/getAllMessages?dateTo=1", bob, null, 200).size()).isZero();
    }

    @Test
    void replaysUntilAcknowledgedAndDeliversToEveryDevice() throws Exception {
        String chen = token("chen");
        var offline = push("\"users\":[\"chen\"]", "ALERT", true);
        String id = offline.get("id").asText();
        try (var first = new Socket(chen, true)) {
            assertThat(first.nextId()).isEqualTo(id);
        }
        try (var tablet = new Socket(chen, false); var phone = new Socket(chen, true)) {
            assertThat(tablet.nextId()).isEqualTo(id);
            assertThat(phone.nextId()).isEqualTo(id);
            tablet.send("{\"type\":\"ACK\",\"id\":\"" + id + "\"}");
            tablet.send("{\"type\":\"TASK_PAGE_HEARTBEAT\",\"data\":{\"taskId\":\"draft\"}}");
            tablet.ping();
            assertThat(call(publishPort, "activity/chen/draft", ADMIN, null, 200).asBoolean()).isTrue();
            assertThat(unread(chen).findValuesAsText("id")).contains(id);
            var live = call(publishPort, "send/users", ADMIN,
                    "{\"users\":[\"chen\"],\"message\":{\"type\":\"NOTICE\",\"body\":\"hello\"}}", 200);
            String liveId = live.get("id").asText();
            assertThat(tablet.nextId()).isEqualTo(liveId);
            assertThat(phone.nextId()).isEqualTo(liveId);

            String ackId = push("\"users\":[\"chen\"]", "RECEIPT", true).get("id").asText();
            assertThat(tablet.nextId()).isEqualTo(ackId);
            assertThat(phone.nextId()).isEqualTo(ackId);
            assertThat(phone.ack(ackId).get("acknowledged").asBoolean()).isTrue();
            assertThat(tablet.ack(ackId).get("acknowledged").asBoolean()).isFalse();
            assertThat(unread(chen).findValuesAsText("id")).contains(ackId);
        }
        push("\"users\":[\"chen\"]", "EPHEMERAL", false);
        try (var reopened = new Socket(chen, false)) {
            reopened.ping();
        }
        assertThat(unread(chen).findValuesAsText("type")).doesNotContain("EPHEMERAL");
    }

    @Test
    void boundsHistoryAndUnreadTogether() throws Exception {
        String bob = token("bob");
        String first = push("\"users\":[\"bob\"]", "FIRST", false).get("id").asText();
        for (int i = 0; i < 5; i++) {
            push("\"users\":[\"bob\"]", "MORE", false);
        }
        assertThat(unread(bob).findValuesAsText("id")).hasSize(5).doesNotContain(first);
        assertThat(call(readPort, "msg/getAllMessages", bob, null, 200).size()).isEqualTo(5);
    }

    @BeforeEach
    void clearPreviousPendingIds() {
        Inbox inbox = reader.getBean(Inbox.class);
        for (String user : reader.getBean(Directory.class).users()) {
            inbox.list(user, Inbox.View.PENDING, 0, Long.MAX_VALUE)
                    .forEach(message -> inbox.acknowledge(user, message.path("id").asText()));
        }
    }

    @Test
    void threeDepartmentBroadcastsReachBothUsersAndPartialAckOnlyRemovesOneId() throws Exception {
        String bobToken = token("bob");
        String filter = "\"companyId\":\"north\",\"deptIds\":[\"studio\"]";
        var ids = new ArrayList<String>();
        try (var alice = new Socket(token("alice"), true, publishPort);
             var bob = new Socket(bobToken, false);
             var chen = new Socket(token("chen"), true)) {
            alice.ping();
            bob.ping();
            chen.ping();
            for (int i = 0; i < 3; i++) {
                var result = push(filter, "NOTICE", true);
                assertThat(result.path("recipients").asInt()).isEqualTo(2);
                String id = result.path("id").asText();
                ids.add(id);
                assertThat(alice.nextId()).isEqualTo(id);
                assertThat(alice.ack(id).path("acknowledged").asBoolean()).isTrue();
                assertThat(bob.nextId()).isEqualTo(id);
                if (REDIS_PORT != null) {
                    var redis = publisher.getBean(StringRedisTemplate.class);
                    assertThat(redis.opsForValue().get(NAMESPACE + ":message:" + id)).contains(id);
                    for (String user : List.of("alice", "bob")) {
                        String prefix = NAMESPACE + ":{" + user + "}:";
                        assertThat(redis.opsForHash().hasKey(prefix + "body", id)).isFalse();
                        assertThat(redis.opsForZSet().score(prefix + "index", id)).isNotNull();
                    }
                }
            }
            assertThat(ids).doesNotHaveDuplicates();
            assertThat(bob.ack(ids.get(1)).path("acknowledged").asBoolean()).isTrue();
            assertThat(unread(bobToken).findValuesAsText("id")).containsAll(ids);
            chen.ping();
            assertThat(unread(token("chen")).findValuesAsText("id")).doesNotContainAnyElementsOf(ids);
        }
        try (var reopened = new Socket(bobToken, true, publishPort)) {
            assertThat(reopened.nextId()).isEqualTo(ids.get(0));
            assertThat(reopened.nextId()).isEqualTo(ids.get(2));
            reopened.ping();
        }
    }

    @Test
    void liveDeliveryHonorsAllFiltersAndIgnoresDuplicateAndMismatchedEvents() throws Exception {
        String filter = "\"users\":[\"alice\",\"bob\"],\"companyId\":\"north\",\"postIds\":[\"editor\"]";
        try (var alice = new Socket(token("alice"), true); var bob = new Socket(token("bob"), false)) {
            alice.ping();
            bob.ping();
            var result = push(filter, "POST", true);
            String id = result.path("id").asText();
            assertThat(alice.nextId()).isEqualTo(id);
            var request = JSON.readValue("{" + filter + ",\"message\":{\"id\":\"" + id + "\"}}", PushRequest.class);
            var broadcast = new Broadcast(reader.getBean(Directory.class).revision(), request);
            reader.publishEvent(new SendMessageEvent(this, broadcast));
            request = JSON.readValue("{" + filter + ",\"message\":{\"id\":\"different\"}}", PushRequest.class);
            reader.publishEvent(new SendMessageEvent(this, new Broadcast("other-directory", request)));
            alice.ping();
            bob.ping();
            assertThat(unread(token("bob")).findValuesAsText("id")).doesNotContain(id);
        }
    }

    @Test
    void heartbeatsRenewOnlyTheCorrectUserAndDevicesDisconnectIndependently() throws Exception {
        String token = token("bob");
        SessionManager sessions = publisher.getBean(SessionManager.class);
        await().atMost(Duration.ofSeconds(5)).until(() ->
                sessions.onlineCount("bob") == 0 && sessions.onlineCount("alice") == 0);
        try (var first = new Socket(token, true, publishPort)) {
            first.ping();
            try (var second = new Socket(token, false)) {
                second.ping();
                assertThat(sessions.onlineCount("bob")).isEqualTo(2);
                assertThat(call(readPort, "online/bob", ADMIN, null, 200).asLong()).isEqualTo(2);
                call(readPort, "online/bob", token, null, 401);
                assertThat(sessions.onlineCount("alice")).isZero();
                if (REDIS_PORT != null) {
                    var redis = publisher.getBean(StringRedisTemplate.class);
                    String key = NAMESPACE + ":{bob}:online";
                    redis.opsForZSet().add(key, "stale-connection", 0);
                    redis.expire(key, Duration.ofSeconds(10));
                    first.ping();
                    assertThat(redis.getExpire(key)).isGreaterThan(60L);
                    assertThat(redis.opsForZSet().size(key)).isEqualTo(2);
                }
            }
            await().atMost(Duration.ofSeconds(5)).until(() -> sessions.onlineCount("bob") == 1);
            first.ping();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> sessions.onlineCount("bob") == 0);
    }

    @Test
    void successfulWriteClearsOnlyTheMessageThatDoesNotNeedAnAck() throws Exception {
        String user = "bob";
        String filter = "\"users\":[\"bob\"]";
        String jwt = token(user);
        String first = push(filter, "NO_ACK", false).path("id").asText();
        String second = push(filter, "REQUIRES_ACK", true).path("id").asText();
        try (var socket = new Socket(jwt, false)) {
            assertThat(socket.nextId()).isEqualTo(first);
            assertThat(socket.nextId()).isEqualTo(second);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(publisher.getBean(Inbox.class).list(user, Inbox.View.PENDING, 0, Long.MAX_VALUE))
                            .extracting(m -> m.path("id").asText()).containsExactly(second));
            assertThat(unread(jwt).findValuesAsText("id")).contains(first, second);
        }
        try (var socket = new Socket(jwt, true)) {
            assertThat(socket.nextId()).isEqualTo(second);
            socket.ping();
        }
    }

    @Test
    void largeOfflineFramesResumeAfterTheWriteBufferDrains() throws Exception {
        var ids = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            String body = """
                    {"users":["alice"],"message":{"type":"LARGE","requireAck":true,"body":"%s"}}
                    """.formatted("a".repeat(48000));
            ids.add(call(publishPort, "send/users", ADMIN, body, 200).path("id").asText());
        }
        try (var socket = new Socket(token("alice"), true)) {
            for (String id : ids) {
                assertThat(socket.nextId()).isEqualTo(id);
            }
            socket.ping();
        }
    }

    @Test
    void concurrentUpgradesDoNotLoseTheFirstTextFrame() throws Exception {
        String jwt = token("alice");
        var clients = Executors.newFixedThreadPool(24);
        var start = new CountDownLatch(1);
        try {
            List<Future<Void>> results = new ArrayList<>();
            for (int i = 0; i < 72; i++) {
                results.add(clients.submit(() -> {
                    start.await();
                    try (var socket = new Socket(jwt, false)) {
                        socket.ping();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var result : results) {
                result.get(20, TimeUnit.SECONDS);
            }
        } finally {
            clients.shutdownNow();
        }
    }

    @Test
    void crossOriginHandshakeIsRejected() throws Exception {
        URI url = URI.create("ws://127.0.0.1:" + readPort + "/ws");
        var builder = HTTP.newWebSocketBuilder().header("Origin", "https://unrelated.example")
                .header("Authorization", "Bearer " + token("alice"));
        assertThatThrownBy(() -> builder.buildAsync(url, new WebSocket.Listener() {}).join()).cause()
                .isInstanceOfSatisfying(WebSocketHandshakeException.class,
                        denied -> assertThat(denied.getResponse().statusCode()).isEqualTo(403));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "PUSHWEAVE_TEST_REDIS_PORT", matches = ".+")
    void stillReadsExistingPerUserRedisBodies() throws Exception {
        var redis = publisher.getBean(StringRedisTemplate.class);
        String key = NAMESPACE + ":{alice}:";
        String id = UUID.randomUUID().toString();
        long time = System.currentTimeMillis();
        var old = JSON.createObjectNode().put("id", id).put("time", time).put("type", "LEGACY").put("requireAck", true);
        redis.opsForHash().put(key + "body", id, old.toString());
        redis.opsForZSet().add(key + "index", id, time);
        redis.opsForSet().add(key + "unread", id);
        redis.opsForSet().add(key + "pending", id);
        for (String suffix : List.of("index", "body", "unread", "pending")) {
            redis.expire(key + suffix, Duration.ofMinutes(5));
        }
        String jwt = token("alice");
        String next = push("\"users\":[\"alice\"]", "NEW", true).get("id").asText();
        assertThat(unread(jwt).findValuesAsText("id")).contains(id, next);
        try (var client = new Socket(jwt, true)) {
            assertThat(client.nextId()).isEqualTo(id);
            assertThat(client.nextId()).isEqualTo(next);
            assertThat(client.ack(id).get("acknowledged").asBoolean()).isTrue();
        }
    }

    private static final class Socket implements WebSocket.Listener, AutoCloseable {
        private final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder buffer = new StringBuilder();
        private final WebSocket socket;

        Socket(String token, boolean query) {
            this(token, query, readPort);
        }

        Socket(String token, boolean query, int port) {
            var builder = HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
            if (!query) {
                builder.header("Authorization", "Bearer " + token);
            }
            URI uri = URI.create("ws://127.0.0.1:" + port + "/ws" + (query ? "?token=" + token : ""));
            socket = builder.buildAsync(uri, this).join();
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence text, boolean last) {
            buffer.append(text);
            if (last) {
                frames.add(buffer.toString());
                buffer.setLength(0);
            }
            socket.request(1);
            return null;
        }

        void send(String text) {
            socket.sendText(text, true).join();
        }

        void ping() throws InterruptedException {
            send("PING");
            assertThat(frames.poll(5, TimeUnit.SECONDS)).isEqualTo("PONG");
        }

        JsonNode ack(String id) throws Exception {
            send("{\"type\":\"ACK\",\"receipt\":true,\"id\":\"" + id + "\"}");
            var receipt = JSON.readTree(frames.poll(5, TimeUnit.SECONDS));
            assertThat(receipt.path("type").asText()).isEqualTo("ACK_RECEIPT");
            assertThat(receipt.path("messageId").asText()).isEqualTo(id);
            return receipt;
        }

        String nextId() throws Exception {
            String frame = frames.poll(5, TimeUnit.SECONDS);
            assertThat(frame).isNotNull();
            return JSON.readTree(frame).get("id").asText();
        }

        @Override
        public void close() {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }
}
