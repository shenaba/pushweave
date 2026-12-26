package io.github.shenaba.pushweave.netty.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.shenaba.pushweave.Authentication.Identity;
import io.github.shenaba.pushweave.Inbox;
import io.github.shenaba.pushweave.UserDirectory.Profile;
import io.github.shenaba.pushweave.netty.manager.SessionManager;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.netty.NettyPipeline;
import reactor.netty.http.websocket.WebsocketInbound;

import java.util.concurrent.TimeUnit;

@Component
public final class WebSocketInitializer {
    private final SessionManager sessionManager;
    private final Inbox inbox;
    private final ObjectMapper mapper;
    private final DefaultEventExecutorGroup workers = new DefaultEventExecutorGroup(8,
            new DefaultThreadFactory("pushweave-ws"), 8192, RejectedExecutionHandlers.reject());

    public WebSocketInitializer(SessionManager sessionManager, Inbox inbox, ObjectMapper mapper) {
        this.sessionManager = sessionManager;
        this.inbox = inbox;
        this.mapper = mapper;
    }

    Mono<Void> initChannel(WebsocketInbound inbound, Identity identity, Profile profile) {
        inbound.withConnection(connection -> {
            var pipeline = connection.channel().pipeline();
            pipeline.addBefore(NettyPipeline.ReactiveBridge, "idle", new IdleStateHandler(90, 0, 0));
            pipeline.addBefore(NettyPipeline.ReactiveBridge, "frames", new WebSocketFrameAggregator(65536));
            // Netty pins this handler to one ordered worker. Redis operations stay off the I/O loop.
            pipeline.addBefore(workers, NettyPipeline.ReactiveBridge, "commands",
                    new WebSocketHandler(sessionManager, inbox, mapper, identity, profile));
        });
        return inbound.receiveFrames().then();
    }

    @PreDestroy
    void stop() {
        workers.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
}
