package io.github.shenaba.pushweave.netty.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.shenaba.pushweave.Authentication.Identity;
import io.github.shenaba.pushweave.Inbox;
import io.github.shenaba.pushweave.UserDirectory.Profile;
import io.github.shenaba.pushweave.model.UserSession;
import io.github.shenaba.pushweave.netty.manager.SessionManager;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

final class WebSocketHandler extends SimpleChannelInboundHandler<TextWebSocketFrame> {
    private static final Logger log = LoggerFactory.getLogger(WebSocketHandler.class);
    private final SessionManager sessionManager;
    private final Inbox inbox;
    private final ObjectMapper mapper;
    private final Identity identity;
    private final Profile profile;
    private ScheduledFuture<?> expiry;
    private long lastRenewal;
    private final Deque<ObjectNode> replay = new ArrayDeque<>();

    WebSocketHandler(SessionManager sessionManager, Inbox inbox, ObjectMapper mapper, Identity identity, Profile profile) {
        this.sessionManager = sessionManager;
        this.inbox = inbox;
        this.mapper = mapper;
        this.identity = identity;
        this.profile = profile;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        if (!ctx.channel().isActive()) return;
        long ttl = Duration.between(Instant.now(), identity.expiresAt()).toMillis();
        if (ttl <= 0) {
            ctx.close();
            return;
        }
        expiry = ctx.executor().schedule(() -> { ctx.close(); }, ttl, TimeUnit.MILLISECONDS);
        // Register first. Concurrent broadcasts queue behind replay on the same worker.
        sessionManager.bindUser(ctx.channel(), new UserSession(identity, profile, ctx.executor()));
        lastRenewal = System.nanoTime();
        replay.addAll(inbox.list(identity.userId(), Inbox.View.PENDING, 0, Long.MAX_VALUE));
        sendOfflineMessages(ctx);
    }

    private void sendOfflineMessages(ChannelHandlerContext ctx) {
        // Resume at the next ID when Netty drains the write buffer. Never clear the user's queue here.
        while (!replay.isEmpty() && ctx.channel().isActive() && ctx.channel().isWritable()) {
            sessionManager.sendMessage(ctx.channel(), replay.removeLast());
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        sendOfflineMessages(ctx);
        ctx.fireChannelWritabilityChanged();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        if (expiry != null) expiry.cancel(false);
        sessionManager.removeChannel(ctx.channel());
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent event && event.state() == IdleState.READER_IDLE) {
            ctx.close();
        } else {
            super.userEventTriggered(ctx, evt);
        }
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, TextWebSocketFrame frame) {
        if (!identity.expiresAt().isAfter(Instant.now())) {
            ctx.close();
            return;
        }
        String msg = frame.text();
        if ("PING".equals(msg) || System.nanoTime() - lastRenewal >= TimeUnit.SECONDS.toNanos(30)) {
            sessionManager.checkOnline(ctx.channel());
            lastRenewal = System.nanoTime();
        }
        if ("PING".equals(msg)) {
            ctx.writeAndFlush(new TextWebSocketFrame("PONG"));
            return;
        }
        try {
            var command = mapper.readTree(msg);
            String id = command.path("id").asText("");
            String task = command.path("data").path("taskId").asText("");
            if ("ACK".equals(command.path("type").asText()) && !id.isBlank()) {
                boolean acknowledged = inbox.acknowledge(identity.userId(), id);
                if (command.path("receipt").asBoolean(false)) {
                    var reply = mapper.createObjectNode()
                            .put("type", "ACK_RECEIPT").put("messageId", id)
                            .put("acknowledged", acknowledged).put("time", System.currentTimeMillis());
                    ctx.writeAndFlush(new TextWebSocketFrame(reply.toString()));
                }
                return;
            }
            if ("TASK_PAGE_HEARTBEAT".equals(command.path("type").asText()) && task.matches("[a-zA-Z0-9._-]{1,128}")) {
                inbox.heartbeat(identity.userId(), task);
                return;
            }
        } catch (JsonProcessingException ignored) {
            // Never log payloads or credentials.
        }
        ctx.writeAndFlush(new TextWebSocketFrame("INVALID_COMMAND"));
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Closing WebSocket after {}", cause.getClass().getSimpleName());
        ctx.close();
    }
}
