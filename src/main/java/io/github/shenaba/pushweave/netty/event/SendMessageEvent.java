package io.github.shenaba.pushweave.netty.event;

import io.github.shenaba.pushweave.Broadcast;
import org.springframework.context.ApplicationEvent;

public class SendMessageEvent extends ApplicationEvent {
    private final Broadcast sendMessage;

    public SendMessageEvent(Object source, Broadcast sendMessage) {
        super(source);
        this.sendMessage = sendMessage;
    }

    public Broadcast getSendMessage() {
        return sendMessage;
    }
}
