package io.github.shenaba.pushweave.netty.manager;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.shenaba.pushweave.Inbox;
import io.github.shenaba.pushweave.PushRequest;
import io.github.shenaba.pushweave.model.UserSession;
import io.netty.channel.Channel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

@Component
@ConditionalOnProperty(name = "pushweave.redis", havingValue = "false")
public class LocalSessionManager implements SessionManager {
    protected static final AttributeKey<UserSession> SESSION_KEY = AttributeKey.valueOf("pushweave.session");
    private final ChannelGroup globalGroup = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final Map<String, Set<Channel>> userChannelMap = new ConcurrentHashMap<>();
    private final Map<String, Set<Channel>> companyChannelMap = new ConcurrentHashMap<>();
    private final Inbox inbox;

    public LocalSessionManager(Inbox inbox) {
        this.inbox = inbox;
    }

    @Override
    public void bindUser(Channel channel, UserSession session) {
        channel.attr(SESSION_KEY).set(session);
        globalGroup.add(channel);
        add(userChannelMap, session.userId(), channel);
        add(companyChannelMap, session.profile().companyId(), channel);
        checkOnline(channel);
    }

    private static void add(Map<String, Set<Channel>> index, String id, Channel channel) {
        if (id != null) {
            index.compute(id, (key, channels) -> {
                if (channels == null) {
                    channels = ConcurrentHashMap.newKeySet();
                }
                channels.add(channel);
                return channels;
            });
        }
    }

    private static void remove(Map<String, Set<Channel>> index, String id, Channel channel) {
        if (id != null) {
            index.computeIfPresent(id, (key, channels) -> {
                channels.remove(channel);
                return channels.isEmpty() ? null : channels;
            });
        }
    }

    @Override
    public void removeChannel(Channel channel) {
        UserSession session = channel.attr(SESSION_KEY).getAndSet(null);
        if (session == null) return;
        globalGroup.remove(channel);
        remove(userChannelMap, session.userId(), channel);
        remove(companyChannelMap, session.profile().companyId(), channel);
    }

    @Override
    public void checkOnline(Channel channel) {
        // The local channel set already reflects the connection lifecycle.
    }

    @Override
    public long onlineCount(String userId) {
        return userChannelMap.getOrDefault(userId, Set.of()).size();
    }

    @Override
    public boolean match(Channel channel, PushRequest send) {
        UserSession session = channel.attr(SESSION_KEY).get();
        return session != null && send.matches(session.userId(), session.profile());
    }

    @Override
    public Set<Channel> getAllLocalChannels() {
        return globalGroup;
    }

    @Override
    public Set<Channel> channelsInCompany(String companyId) {
        return companyChannelMap.getOrDefault(companyId, Set.of());
    }

    @Override
    public Map<String, Set<Channel>> getUserChannelMap() {
        return userChannelMap;
    }

    @Override
    public void sendMessage(Channel channel, ObjectNode message) {
        UserSession session = channel.attr(SESSION_KEY).get();
        if (session == null || !channel.isActive()) return;
        if (!session.worker().inEventLoop()) {
            try {
                session.worker().execute(() -> sendMessage(channel, message));
            } catch (RejectedExecutionException overloaded) {
                channel.close();
            }
            return;
        }
        if (session.expired() || !channel.isWritable()) {
            channel.close();
            return;
        }
        String id = message.path("id").asText();
        if (!session.firstDelivery(id)) return;
        channel.writeAndFlush(new TextWebSocketFrame(message.toString())).addListener(result -> {
            if (!result.isSuccess()) {
                channel.close();
            } else if (!message.path("requireAck").asBoolean()) {
                // The write listener runs on a Netty I/O loop. Clear just this ID on a worker.
                session.worker().execute(() -> inbox.acknowledge(session.userId(), id));
            }
        });
    }
}
