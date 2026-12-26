package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Set;

import static org.springframework.http.HttpHeaders.AUTHORIZATION;

/** A separate, opt-in process for trying the sample users without sharing an admin key. */
@RestController
@RequestMapping("/playground")
final class PlaygroundApi {
    private static final Set<String> USERS = Set.of("alice", "bob", "chen");
    private final boolean demo;
    private final Directory directory;
    private final Authentication tokens;
    private final MessageApi messages;

    PlaygroundApi(Environment env, Settings settings, Authentication tokens, MessageApi messages, Directory directory) {
        this.directory = directory;
        this.tokens = tokens;
        this.messages = messages;
        demo = env.matchesProfiles("playground");
        if (demo && (!"127.0.0.1".equals(env.getProperty("server.address"))
                || settings.redis() || !settings.jwtSecret().isEmpty()
                || !"classpath:users.json".equals(settings.directory()) || !directory.users().equals(USERS))) {
            throw new IllegalStateException("The playground requires loopback, sample users, memory and a temporary JWT secret");
        }
    }

    private boolean available(ServerHttpRequest request) {
        return demo && request.getRemoteAddress() != null
                && "127.0.0.1".equals(request.getRemoteAddress().getAddress().getHostAddress())
                && Set.of("127.0.0.1", "localhost").contains(request.getURI().getHost());
    }

    @GetMapping("/config")
    Map<String, Boolean> config(ServerHttpRequest request, ServerHttpResponse response) {
        response.getHeaders().set("Cache-Control", "no-store");
        return Map.of("demo", available(request));
    }

    @PostMapping(value = "/token", consumes = "application/json")
    MessageApi.Result<?> issue(@RequestBody MessageApi.TokenRequest user,
                               ServerHttpRequest request, ServerHttpResponse response) {
        requireDemo(request, user.userId());
        response.getHeaders().set("Cache-Control", "no-store");
        return MessageApi.Result.ok(tokens.issue(user.userId()));
    }

    record SamplePush(String userId, ObjectNode message) {}

    @PostMapping(value = "/send", consumes = "application/json")
    MessageApi.Result<?> push(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                              @RequestBody SamplePush push, ServerHttpRequest request) {
        requireDemo(request, push.userId());
        tokens.authenticate(auth);
        return messages.send("users", new PushRequest(Set.of(push.userId()), null, null, null, null, null, push.message()));
    }

    @GetMapping("/send/options")
    MessageApi.Result<?> options(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        requireSession(request, auth);
        response.getHeaders().set("Cache-Control", "no-store");
        return MessageApi.Result.ok(directory.options());
    }

    @PostMapping(value = "/send/preview/{scope}", consumes = "application/json")
    MessageApi.Result<?> preview(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                                 @PathVariable String scope, @RequestBody PushRequest push,
                                 ServerHttpRequest request) {
        requireSession(request, auth);
        return messages.preview(scope, push);
    }

    @PostMapping(value = "/send/{scope}", consumes = "application/json")
    MessageApi.Result<?> publish(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                                 @PathVariable String scope, @RequestBody PushRequest push,
                                 ServerHttpRequest request) {
        requireSession(request, auth);
        return messages.send(scope, push);
    }

    private void requireSession(ServerHttpRequest request, String auth) {
        if (!available(request)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        tokens.authenticate(auth);
    }

    private void requireDemo(ServerHttpRequest request, String user) {
        if (!available(request)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (user == null || !USERS.contains(user)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }
}
