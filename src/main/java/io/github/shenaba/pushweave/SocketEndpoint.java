package io.github.shenaba.pushweave;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
@EnableWebSocket
final class SocketEndpoint extends TextWebSocketHandler implements WebSocketConfigurer, HandshakeInterceptor {
    private static final Logger log = LoggerFactory.getLogger(SocketEndpoint.class);
    private final Map<String, Map<String, Client>> connections = new ConcurrentHashMap<>();
    private final Tokens tokens;
    private final Inbox inbox;
    private final ObjectMapper mapper;

    private static final class Client {
        final WebSocketSession socket;
        final Instant expires;
        volatile Instant lastSeen = Instant.now();

        Client(WebSocketSession socket) {
            this.socket = new ConcurrentWebSocketSessionDecorator(socket, 10000, 262144);
            this.expires = (Instant) socket.getAttributes().get("expires");
        }

        boolean expired() {
            Instant now = Instant.now();
            return !expires.isAfter(now) || lastSeen.plusSeconds(90).isBefore(now);
        }
    }

    SocketEndpoint(Tokens tokens, Inbox inbox, ObjectMapper mapper) {
        this.tokens = tokens;
        this.inbox = inbox;
        this.mapper = mapper;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/ws").addInterceptors(this);
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        String auth = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (auth == null) {
            var query = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
            auth = "Bearer " + query.getFirst("token");
        }
        try {
            var jwt = tokens.authenticate(auth);
            attributes.put("user", jwt.getSubject());
            attributes.put("expires", jwt.getExpiresAt());
            return true;
        } catch (ResponseStatusException denied) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) {}

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) {
        String user = user(socket);
        Client client = new Client(socket);
        connections.compute(user, (id, devices) -> {
            if (devices == null) {
                devices = new ConcurrentHashMap<>();
            }
            devices.put(socket.getId(), client);
            return devices;
        });

        // Register first to avoid a gap between replay and live delivery.
        var pending = inbox.list(user, Inbox.View.PENDING, 0, Long.MAX_VALUE);
        for (int i = pending.size() - 1; i >= 0; i--) {
            ObjectNode message = pending.get(i);
            if (!send(client, new TextMessage(message.toString()))) {
                break;
            }
            confirmWrite(user, message);
        }
    }

    @EventListener
    void deliver(Inbox.Delivery delivery) {
        TextMessage frame = new TextMessage(delivery.message().toString());
        for (String user : delivery.users()) {
            var devices = connections.get(user);
            if (devices != null) {
                boolean sent = false;
                for (Client device : devices.values()) {
                    sent |= send(device, frame);
                }
                if (sent) {
                    confirmWrite(user, delivery.message());
                }
            }
        }
    }

    private void confirmWrite(String user, ObjectNode message) {
        if (!message.path("requireAck").asBoolean()) {
            inbox.acknowledge(user, message.path("id").asText());
        }
    }

    private boolean send(Client client, TextMessage frame) {
        if (client.expired() || !client.socket.isOpen()) {
            close(client);
            return false;
        }
        try {
            client.socket.sendMessage(frame);
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("WebSocket send failed ({})", e.getClass().getSimpleName());
            close(client);
            return false;
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession socket, TextMessage frame) {
        String user = user(socket);
        Client client = connections.getOrDefault(user, Map.of()).get(socket.getId());
        if (client == null) {
            return;
        }
        if (client.expired()) {
            close(client);
            return;
        }
        client.lastSeen = Instant.now();
        if ("PING".equals(frame.getPayload())) {
            send(client, new TextMessage("PONG"));
            return;
        }
        try {
            var command = mapper.readTree(frame.getPayload());
            String id = command.path("id").asText("");
            String task = command.path("data").path("taskId").asText("");
            if ("ACK".equals(command.path("type").asText()) && !id.isBlank()) {
                boolean acknowledged = inbox.acknowledge(user, id);
                // Legacy ACK frames are deliberately silent.
                if (command.path("receipt").asBoolean(false)) {
                    var reply = mapper.createObjectNode()
                            .put("type", "ACK_RECEIPT")
                            .put("messageId", id)
                            .put("acknowledged", acknowledged)
                            .put("time", System.currentTimeMillis());
                    send(client, new TextMessage(reply.toString()));
                }
                return;
            }
            if ("TASK_PAGE_HEARTBEAT".equals(command.path("type").asText()) && task.matches("[a-zA-Z0-9._-]{1,128}")) {
                inbox.heartbeat(user, task);
                return;
            }
        } catch (JsonProcessingException ignored) {
            // Never echo payloads or authentication material to logs.
        }
        send(client, new TextMessage("INVALID_COMMAND"));
    }

    @Scheduled(fixedDelay = 5000)
    void evictIdleClients() {
        connections.values().forEach(devices -> devices.values().stream()
                .filter(Client::expired).forEach(this::close));
    }

    private void close(Client client) {
        try {
            client.socket.close(CloseStatus.GOING_AWAY);
        } catch (IOException ignored) {
            log.debug("Client disconnected during close");
        } finally {
            afterConnectionClosed(client.socket, CloseStatus.GOING_AWAY);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        connections.computeIfPresent(user(socket), (user, devices) -> {
            devices.remove(socket.getId());
            return devices.isEmpty() ? null : devices;
        });
    }

    private static String user(WebSocketSession socket) {
        return (String) socket.getAttributes().get("user");
    }
}
