package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class PlaygroundTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void playgroundOnlyIssuesSampleTokensAndUsesTheRealInbox() throws Exception {
        try (var app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(PushWeaveApplication.class)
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

            var external = new MockHttpServletRequest();
            external.setRemoteAddr("192.0.2.1");
            assertThat(app.getBean(PlaygroundApi.class).config(external, new MockHttpServletResponse()))
                    .containsEntry("demo", false);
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
