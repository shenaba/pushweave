package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.shenaba.pushweave.netty.manager.SessionManager;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;

@RestController
@RequestMapping("/message")
final class MessageApi {
    record Result<T>(int code, T data) {
        static <T> Result<T> ok(T value) {
            return new Result<>(0, value);
        }
    }

    record TokenRequest(String userId) {}
    record ReadRequest(Set<String> msgIds) {}

    private final Authentication tokens;
    private final Directory directory;
    private final Inbox inbox;
    private final SessionManager sessions;

    MessageApi(Authentication tokens, Directory directory, Inbox inbox, SessionManager sessions) {
        this.tokens = tokens;
        this.directory = directory;
        this.inbox = inbox;
        this.sessions = sessions;
    }

    @ModelAttribute
    void disableCaching(ServerHttpResponse response) {
        response.getHeaders().set("Cache-Control", "no-store");
    }

    @PostMapping("/token")
    Result<?> issue(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                    @RequestBody TokenRequest request) {
        tokens.requireAdmin(auth);
        return Result.ok(tokens.issue(request.userId()));
    }

    @PostMapping("/send/users")
    Result<?> direct(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                     @RequestBody PushRequest request) {
        tokens.requireAdmin(auth);
        return send("users", request);
    }

    @PostMapping("/send/matched")
    Result<?> filtered(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                       @RequestBody PushRequest request) {
        tokens.requireAdmin(auth);
        return send("matched", request);
    }

    @PostMapping("/send/matched/allow-all")
    Result<?> broadcast(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                        @RequestBody PushRequest request) {
        tokens.requireAdmin(auth);
        return send("company", request);
    }

    @GetMapping("/send/options")
    Result<?> options(@RequestHeader(name = AUTHORIZATION, required = false) String auth) {
        tokens.requireAdmin(auth);
        return Result.ok(directory.options());
    }

    @PostMapping("/send/preview/{scope}")
    Result<?> preview(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                      @PathVariable String scope, @RequestBody PushRequest request) {
        tokens.requireAdmin(auth);
        return preview(scope, request);
    }

    Result<?> preview(String scope, PushRequest request) {
        var recipients = recipients(scope, request);
        return Result.ok(Map.of("recipients", recipients.size(),
                "users", recipients.stream().limit(20).toList()));
    }

    private List<String> recipients(String scope, PushRequest request) {
        switch (scope) {
            case "users" -> require(!request.users().isEmpty(), "users is required");
            case "matched" -> require(request.hasTarget(), "Add at least one user or group filter");
            case "company" -> require(request.companyId() != null, "companyId is required for a broadcast");
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown scope");
        }
        require(request.users().stream().allMatch(directory::contains), "Unknown recipient");
        return directory.select(request);
    }

    Result<?> send(String scope, PushRequest request) {
        ObjectNode message = request.message();
        require(message != null && message.path("type").isTextual() && !message.path("type").asText().isBlank(),
                "message.type is required");
        require(!message.has("requireAck") || message.path("requireAck").isBoolean(), "Expected boolean requireAck");
        var recipients = recipients(scope, request);
        String id = UUID.randomUUID().toString();
        message.put("id", id);
        message.put("time", System.currentTimeMillis());
        require(message.toString().getBytes(UTF_8).length <= 65536, "Message exceeds 64 KiB");
        if (!recipients.isEmpty()) {
            inbox.send(new Inbox.Delivery(recipients, new Broadcast(directory.revision(), request)));
        }
        return Result.ok(Map.of("id", id, "recipients", recipients.size()));
    }

    @GetMapping("/msg/getUnreadMessages")
    Result<?> unread(@RequestHeader(name = AUTHORIZATION, required = false) String auth) {
        String user = tokens.authenticate(auth).userId();
        return Result.ok(inbox.list(user, Inbox.View.UNREAD, 0, Long.MAX_VALUE));
    }

    @GetMapping("/msg/getAllMessages")
    Result<?> history(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                      @RequestParam(defaultValue = "0") long dateFrom,
                      @RequestParam(defaultValue = "9223372036854775807") long dateTo) {
        String user = tokens.authenticate(auth).userId();
        require(dateFrom >= 0 && dateTo >= dateFrom, "Invalid time range");
        return Result.ok(inbox.list(user, Inbox.View.HISTORY, dateFrom, dateTo));
    }

    @PostMapping("/msg/markAsRead")
    Result<?> markRead(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                       @RequestBody ReadRequest request) {
        String user = tokens.authenticate(auth).userId();
        Set<String> ids = request.msgIds();
        require(ids != null && !ids.isEmpty() && ids.size() <= 10000
                && ids.stream().allMatch(id -> id != null && !id.isBlank()), "Provide 1..10000 message IDs");
        inbox.markRead(user, ids);
        return Result.ok(true);
    }

    @GetMapping("/online/{user}")
    Result<?> online(@RequestHeader(name = AUTHORIZATION, required = false) String auth, @PathVariable String user) {
        tokens.requireAdmin(auth);
        require(directory.contains(user), "Unknown user");
        return Result.ok(sessions.onlineCount(user));
    }

    @GetMapping("/activity/{user}/{task}")
    Result<?> activity(@RequestHeader(name = AUTHORIZATION, required = false) String auth,
                       @PathVariable String user, @PathVariable String task) {
        tokens.requireAdmin(auth);
        require(directory.contains(user), "Unknown user");
        return Result.ok(inbox.isActive(user, task));
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    Map<String, Object> handle(ResponseStatusException e, ServerHttpResponse response) {
        int status = e.getStatusCode().value();
        response.setStatusCode(e.getStatusCode());
        return Map.of("code", status, "message", e.getReason());
    }
}
