package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class PlaygroundTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void playgroundOnlyIssuesSampleTokensAndUsesTheRealInbox() throws Exception {
        try (var app = (ReactiveWebServerApplicationContext) new SpringApplicationBuilder(PushWeaveApplication.class)
                .profiles("playground").run("--server.port=0")) {
            URI base = URI.create("http://127.0.0.1:" + app.getWebServer().getPort());
            assertThat(call(base, "/playground/config", null, null, 200).get("demo").asBoolean()).isTrue();
            call(base, "/playground/token", Map.of("userId", "unknown"), null, 400);
            String token = call(base, "/playground/token", Map.of("userId", "alice"), null, 200)
                    .path("data").path("token").textValue();

            var notification = Map.of("type", "NOTICE", "title", "Hello");
            var sample = Map.of("userId", "alice", "message", notification);
            call(base, "/playground/send", sample, null, 401);
            call(base, "/playground/send", Map.of("userId", "unknown", "message", notification), token, 400);
            call(base, "/message/token", Map.of("userId", "bob"), token, 401);
            String id = call(base, "/playground/send", sample, token, 200).path("data").path("id").textValue();
            assertThat(call(base, "/message/msg/getUnreadMessages", null, token, 200)
                    .path("data").path(0).path("id").asText()).isEqualTo(id);

            verifyGroups(base, token, notification);

            var external = MockServerHttpRequest.get("http://localhost/playground/config")
                    .remoteAddress(new InetSocketAddress("192.0.2.1", 1234)).build();
            assertThat(app.getBean(PlaygroundApi.class).config(external, new MockServerHttpResponse()))
                    .containsEntry("demo", false);
        }
    }

    private void verifyGroups(URI base, String token, Map<String, String> message) throws Exception {
        String path = "/playground/send/";
        call(base, path + "options", null, null, 401);
        call(base, path + "preview/users", Map.of("users", List.of("alice")), null, 401);
        var options = call(base, path + "options", null, token, 200).path("data");
        assertThat(options.path("companyId").toString()).isEqualTo("[\"north\",\"south\"]");
        assertThat(options.path("deptIds").toString()).contains("studio", "ops");
        assertThat(options.path("postIds").toString()).contains("editor", "designer");
        var filter = Map.of("companyId", "north", "deptIds", List.of("studio"),
                "postIds", List.of("editor", "designer"), "message", message);
        call(base, path + "matched", filter, null, 401);
        call(base, path + "company", Map.of("message", message), token, 400);
        call(base, path + "matched", Map.of("companyId", "north", "message", message), token, 400);
        call(base, path + "users", Map.of("users", List.of("nobody"), "message", message), token, 400);
        var preview = call(base, path + "preview/matched", filter, token, 200).path("data");
        assertThat(preview.path("users").toString()).isEqualTo("[\"alice\",\"bob\"]");
        assertThat(call(base, "/message/msg/getAllMessages", null, token, 200).path("data").size()).isOne();
        var sent = call(base, path + "matched", filter, token, 200).path("data");
        assertThat(sent.path("recipients").asInt()).isEqualTo(2);
        var direct = Map.of("users", List.of("bob", "chen", "bob"), "message", message);
        var users = call(base, path + "users", direct, token, 200).path("data");
        assertThat(users.path("recipients").asInt()).isEqualTo(2);
        var company = call(base, path + "company", Map.of("companyId", "south", "message", message), token, 200)
                .path("data");
        assertThat(company.path("recipients").asInt()).isOne();
        for (String user : List.of("alice", "bob", "chen")) {
            var jwt = call(base, "/playground/token", Map.of("userId", user), null, 200)
                    .path("data").path("token").textValue();
            var inbox = call(base, "/message/msg/getUnreadMessages", null, jwt, 200)
                    .path("data").findValuesAsText("id");
            assertThat(inbox.contains(sent.path("id").asText())).isEqualTo(!user.equals("chen"));
            assertThat(inbox.contains(users.path("id").asText())).isEqualTo(!user.equals("alice"));
            assertThat(inbox.contains(company.path("id").asText())).isEqualTo(user.equals("chen"));
        }
    }

    private JsonNode call(URI base, String path, Object body, String token, int status) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10));
        if (body != null) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path).isEqualTo(status);
        return JSON.readTree(response.body());
    }
}
