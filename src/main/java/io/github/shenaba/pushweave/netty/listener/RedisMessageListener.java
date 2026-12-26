package io.github.shenaba.pushweave.netty.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.shenaba.pushweave.Broadcast;
import io.github.shenaba.pushweave.netty.event.SendMessageEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

import java.io.IOException;

/** Redis transports the original scope. Each node matches only its own channels. */
public final class RedisMessageListener implements MessageListener {
    private static final Logger log = LoggerFactory.getLogger(RedisMessageListener.class);
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher publisher;

    public RedisMessageListener(ObjectMapper objectMapper, ApplicationEventPublisher publisher) {
        this.objectMapper = objectMapper;
        this.publisher = publisher;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        byte[] body = message.getBody();
        if (body == null || body.length == 0) {
            return;
        }
        try {
            Broadcast send = objectMapper.readValue(body, Broadcast.class);
            publisher.publishEvent(new SendMessageEvent(this, send));
        } catch (IOException e) {
            log.warn("Ignoring an invalid broadcast");
        }
    }
}
