package io.github.shenaba.pushweave.netty.manager;

import io.github.shenaba.pushweave.Inbox;
import io.github.shenaba.pushweave.model.UserSession;
import io.netty.channel.Channel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/** Local Netty channels plus one expiring Redis lease per device. */
@Component
@ConditionalOnProperty(name = "pushweave.redis", havingValue = "true")
public final class RedisSessionManager extends LocalSessionManager {
    private final StringRedisTemplate redisTemplate;
    private final String namespace;
    private final DefaultRedisScript<Long> presence = new DefaultRedisScript<>();

    public RedisSessionManager(Inbox inbox, StringRedisTemplate redisTemplate,
                               @Value("${pushweave.namespace}") String namespace) {
        super(inbox);
        this.redisTemplate = redisTemplate;
        this.namespace = namespace;
        presence.setLocation(new ClassPathResource("presence.lua"));
        presence.setResultType(Long.class);
    }

    private long update(String userId, String action, String device) {
        String key = namespace + ":{" + userId + "}:online";
        return redisTemplate.execute(presence, List.of(key), action, device);
    }

    @Override
    public void checkOnline(Channel channel) {
        UserSession session = channel.attr(SESSION_KEY).get();
        if (session != null) {
            update(session.userId(), "renew", channel.id().asLongText());
        }
    }

    @Override
    public void removeChannel(Channel channel) {
        UserSession session = channel.attr(SESSION_KEY).get();
        super.removeChannel(channel);
        if (session != null) {
            update(session.userId(), "remove", channel.id().asLongText());
        }
    }

    @Override
    public long onlineCount(String userId) {
        return update(userId, "count", "");
    }
}
