package io.github.shenaba.pushweave.netty.handler;

import io.github.shenaba.pushweave.Directory;
import io.github.shenaba.pushweave.PushRequest;
import io.github.shenaba.pushweave.netty.event.SendMessageEvent;
import io.github.shenaba.pushweave.netty.manager.SessionManager;
import io.netty.channel.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

@Component
public final class WebSocketSendEventHandler {
    private static final Logger log = LoggerFactory.getLogger(WebSocketSendEventHandler.class);
    private final SessionManager sessionManager;
    private final Directory directory;

    public WebSocketSendEventHandler(SessionManager sessionManager, Directory directory) {
        this.sessionManager = sessionManager;
        this.directory = directory;
    }

    @EventListener
    public void handleSend(SendMessageEvent event) {
        if (!directory.revision().equals(event.getSendMessage().revision())) {
            log.warn("Skipping broadcast from a node using a different user directory");
            return;
        }
        PushRequest send = event.getSendMessage().request();
        if (!send.users().isEmpty()) {
            Map<String, Set<Channel>> userChannelMap = sessionManager.getUserChannelMap();
            send.users().forEach(userId -> {
                Set<Channel> channels = userChannelMap.get(userId);
                if (channels != null) {
                    sendToMatched(channels, send);
                }
            });
            return;
        }
        sendToMatched(send.companyId() == null ? sessionManager.getAllLocalChannels()
                : sessionManager.channelsInCompany(send.companyId()), send);
    }

    private void sendToMatched(Set<Channel> channels, PushRequest send) {
        for (Channel channel : channels) {
            if (sessionManager.match(channel, send)) {
                sessionManager.sendMessage(channel, send.message());
            }
        }
    }
}
