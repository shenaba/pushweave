package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

class PushWeaveTest {
    private static final String ADMIN = UUID.randomUUID().toString();
    private static final String SECRET = UUID.randomUUID().toString();
    private static final String NAMESPACE = "test-" + UUID.randomUUID();
    private static final String REDIS_PORT = System.getenv("PUSHWEAVE_TEST_REDIS_PORT");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ServletWebServerApplicationContext publisher;
    private static ServletWebServerApplicationContext reader;
    private static int publishPort;
    private static int readPort;

    private static ServletWebServerApplicationContext start() {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(PushWeaveApplication.class)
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

    private static final class Socket implements WebSocket.Listener, AutoCloseable {
        private final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder buffer = new StringBuilder();
        private final WebSocket socket;

        Socket(String token, boolean query) {
            var builder = HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
            if (!query) {
                builder.header("Authorization", "Bearer " + token);
            }
            URI uri = URI.create("ws://127.0.0.1:" + readPort + "/ws" + (query ? "?token=" + token : ""));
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
