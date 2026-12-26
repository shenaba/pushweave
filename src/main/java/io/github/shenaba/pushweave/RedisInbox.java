package io.github.shenaba.pushweave;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.shenaba.pushweave.netty.listener.RedisMessageListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
@ConditionalOnProperty(name = "pushweave.redis", havingValue = "true")
final class RedisInbox implements Inbox {
    private final StringRedisTemplate redis;
    private final Settings settings;
    private final ObjectMapper mapper;
    private final String topic;
    private final byte[] append;

    RedisInbox(StringRedisTemplate redis, Settings settings, ObjectMapper mapper) throws IOException {
        this.redis = redis;
        this.settings = settings;
        this.mapper = mapper;
        topic = settings.namespace() + ":broadcast:v2";
        append = new ClassPathResource("append.lua").getContentAsByteArray();
    }

    @Bean
    ThreadPoolTaskExecutor broadcastWorker() {
        var worker = new ThreadPoolTaskExecutor();
        worker.setCorePoolSize(1);
        worker.setMaxPoolSize(1);
        worker.setQueueCapacity(2048);
        worker.setThreadNamePrefix("pushweave-broadcast-");
        return worker;
    }

    @Bean
    RedisMessageListenerContainer subscription(RedisConnectionFactory connection, ApplicationEventPublisher events,
                                               ThreadPoolTaskExecutor broadcastWorker) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connection);
        // Dispatch a subscription in order, independently of the Redis subscription task.
        container.setSubscriptionExecutor(new SimpleAsyncTaskExecutor("pushweave-subscribe-"));
        container.setTaskExecutor(broadcastWorker);
        container.addMessageListener(new RedisMessageListener(mapper, events), new ChannelTopic(topic));
        return container;
    }

    private String mailbox(String user) {
        return settings.namespace() + ":{" + user + "}:";
    }

    private String bodyKey(String id) {
        return settings.namespace() + ":message:" + id;
    }

    @Override
    public void send(Delivery delivery) {
        var message = delivery.message();
        String type = message.path("type").asText();
        long ttl = settings.retention().toMillis();
        redis.opsForValue().set(bodyKey(delivery.id()), message.toString(), settings.retention());
        // Keep the pipeline bounded. Each script modifies only one user's hash slot.
        byte[] id = delivery.id().getBytes(UTF_8);
        byte[] time = Long.toString(delivery.time()).getBytes(UTF_8);
        byte[] cutoff = Long.toString(System.currentTimeMillis() - ttl).getBytes(UTF_8);
        byte[] limit = Integer.toString(settings.inboxSize()).getBytes(UTF_8);
        byte[] lifetime = Long.toString(ttl).getBytes(UTF_8);
        byte[] unread = (settings.unread().accepts(type) ? "1" : "0").getBytes(UTF_8);
        byte[] pending = (settings.offline().accepts(type) ? "1" : "0").getBytes(UTF_8);
        var users = delivery.users();
        for (int i = 0; i < users.size(); i += 256) {
            var batch = users.subList(i, Math.min(i + 256, users.size()));
            redis.executePipelined((RedisCallback<Object>) connection -> {
                for (String user : batch) {
                    String key = mailbox(user);
                    connection.scriptingCommands().eval(append, ReturnType.INTEGER, 4,
                            (key + "index").getBytes(UTF_8), (key + "body").getBytes(UTF_8),
                            (key + "unread").getBytes(UTF_8), (key + "pending").getBytes(UTF_8),
                            id, time, cutoff, limit, lifetime, unread, pending);
                }
                return null;
            });
        }
        // Fast ACKs can only arrive after pending state exists.
        try {
            redis.convertAndSend(topic, mapper.writeValueAsString(delivery.broadcast()));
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
        var values = redis.opsForValue().multiGet(ids.stream().map(this::bodyKey).toList());
        // Read pre-upgrade per-user hashes until their original TTL or inbox limit evicts them.
        var legacy = values.contains(null) ? redis.<String, String>opsForHash().multiGet(key + "body", ids) : null;
        var messages = new ArrayList<ObjectNode>();
        for (int i = 0; i < values.size(); i++) {
            String value = values.get(i);
            if (value == null && legacy != null) {
                value = legacy.get(i);
            }
            if (value != null) {
                messages.add(parse(value));
            }
        }
        return messages;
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
