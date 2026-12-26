package io.github.shenaba.pushweave;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Component
@ConditionalOnProperty(name = "pushweave.redis", havingValue = "true")
final class RedisInbox implements Inbox {
    private final StringRedisTemplate redis;
    private final Settings settings;
    private final ObjectMapper mapper;
    private final String topic;
    private final DefaultRedisScript<Long> append = new DefaultRedisScript<>();

    RedisInbox(StringRedisTemplate redis, Settings settings, ObjectMapper mapper) {
        this.redis = redis;
        this.settings = settings;
        this.mapper = mapper;
        topic = settings.namespace() + ":deliver";
        append.setLocation(new ClassPathResource("append.lua"));
        append.setResultType(Long.class);
    }

    @Bean
    RedisMessageListenerContainer subscription(RedisConnectionFactory connection, ApplicationEventPublisher events) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connection);
        container.addMessageListener((message, pattern) -> {
            try {
                events.publishEvent(mapper.readValue(message.getBody(), Delivery.class));
            } catch (IOException ex) {
                throw new IllegalStateException("Invalid delivery on Redis channel", ex);
            }
        }, new ChannelTopic(topic));
        return container;
    }

    private String mailbox(String user) {
        return settings.namespace() + ":{" + user + "}:";
    }

    @Override
    public void send(Delivery delivery) {
        var message = delivery.message();
        String type = message.path("type").asText();
        String payload = message.toString();
        long ttl = settings.retention().toMillis();
        for (String user : delivery.users()) {
            String key = mailbox(user);
            redis.execute(append, List.of(key + "index", key + "body", key + "unread", key + "pending"),
                    delivery.id(), Long.toString(delivery.time()), payload,
                    Long.toString(System.currentTimeMillis() - ttl),
                    Integer.toString(settings.inboxSize()), Long.toString(ttl),
                    settings.unread().accepts(type) ? "1" : "0", settings.offline().accepts(type) ? "1" : "0");
        }
        try {
            redis.convertAndSend(topic, mapper.writeValueAsString(delivery));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot encode delivery", ex);
        }
    }

    @Override
    public List<ObjectNode> list(String user, View view, long from, long to) {
        String key = mailbox(user);
        long cutoff = System.currentTimeMillis() - settings.retention().toMillis();
        Set<String> ids = redis.opsForZSet().reverseRangeByScore(key + "index", Math.max(cutoff, from), to);
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        if (view != View.HISTORY) {
            Set<String> flags = redis.opsForSet().members(key + (view == View.UNREAD ? "unread" : "pending"));
            if (flags == null) {
                return List.of();
            }
            ids.retainAll(flags);
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        return redis.<String, String>opsForHash().multiGet(key + "body", ids).stream()
                .filter(Objects::nonNull).map(this::parse).toList();
    }

    private ObjectNode parse(String json) {
        try {
            return mapper.readValue(json, ObjectNode.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Invalid inbox data", ex);
        }
    }

    @Override
    public void markRead(String user, Set<String> ids) {
        redis.opsForSet().remove(mailbox(user) + "unread", ids.toArray());
    }

    @Override
    public boolean acknowledge(String user, String id) {
        return Long.valueOf(1).equals(redis.opsForSet().remove(mailbox(user) + "pending", id));
    }

    @Override
    public void heartbeat(String user, String task) {
        redis.opsForValue().set(mailbox(user) + "active:" + task, "1", Duration.ofMinutes(1));
    }

    @Override
    public boolean isActive(String user, String task) {
        return Boolean.TRUE.equals(redis.hasKey(mailbox(user) + "active:" + task));
    }
}
