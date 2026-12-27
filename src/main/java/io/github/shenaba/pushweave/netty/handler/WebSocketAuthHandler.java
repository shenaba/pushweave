package io.github.shenaba.pushweave.netty.handler;

import io.github.shenaba.pushweave.Authentication;
import io.github.shenaba.pushweave.Directory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.cors.reactive.CorsUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.Connection;
import reactor.netty.http.server.HttpServerResponse;

import java.time.Instant;

/** Authenticate before the upgrade. Boot owns the single HTTP/WS listener and its event loops. */
@RestController
public final class WebSocketAuthHandler {
    private final Authentication authentication;
    private final Directory directory;
    private final WebSocketInitializer initializer;

    public WebSocketAuthHandler(Authentication authentication, Directory directory, WebSocketInitializer initializer) {
        this.authentication = authentication;
        this.directory = directory;
        this.initializer = initializer;
    }

    @GetMapping("/ws")
    public Mono<Void> handshake(ServerHttpRequest request, ServerHttpResponse response) {
        if (CorsUtils.isCorsRequest(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (!"websocket".equalsIgnoreCase(request.getHeaders().getUpgrade())) {
            throw new ResponseStatusException(HttpStatus.UPGRADE_REQUIRED);
        }
        String header = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        String token = request.getQueryParams().getFirst("token");
        String auth = header == null && token != null ? "Bearer " + token : header;
        HttpServerResponse server = ServerHttpResponseDecorator.getNativeResponse(response);
        return Mono.fromCallable(() -> authentication.authenticate(auth))
                .subscribeOn(Schedulers.boundedElastic())
                // Serialize the upgrade and handler installation with the first inbound frame.
                .publishOn(Schedulers.fromExecutor(((Connection) server).channel().eventLoop()))
                .flatMap(identity -> {
                    var profile = directory.profile(identity.userId());
                    if (profile == null || !identity.expiresAt().isAfter(Instant.now())) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                    return response.setComplete().then(Mono.defer(() ->
                            server.sendWebsocket((in, out) -> initializer.initChannel(in, identity, profile))));
                });
    }
}
