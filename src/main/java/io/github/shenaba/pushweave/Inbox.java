package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

public interface Inbox {
    enum View { HISTORY, UNREAD, PENDING }

    record Delivery(List<String> users, Broadcast broadcast) {
        ObjectNode message() {
            return broadcast.request().message();
        }

        String id() {
            return message().path("id").asText();
        }

        long time() {
            return message().path("time").asLong();
        }
    }

    /** Save for every recipient before notifying any connected clients. */
    void send(Delivery delivery);

    /** Newest first, both bounds inclusive. */
    List<ObjectNode> list(String user, View view, long from, long to);

    void markRead(String user, Set<String> ids);

    /** True only when this call removed a pending delivery. */
    boolean acknowledge(String user, String id);

    void heartbeat(String user, String task);

    boolean isActive(String user, String task);
}
