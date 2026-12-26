package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.shenaba.pushweave.netty.event.SendMessageEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
@ConditionalOnProperty(name = "pushweave.redis", havingValue = "false")
final class LocalInbox implements Inbox {
    private final Settings settings;
    private final ApplicationEventPublisher events;
    private final Map<String, Mailbox> mailboxes = new HashMap<>();
    private final Map<Activity, Long> activities = new HashMap<>();

    private record Activity(String user, String task) {}

    private static class Mailbox {
        final LinkedHashMap<String, ObjectNode> messages = new LinkedHashMap<>();
        final Set<String> unread = new HashSet<>();
        final Set<String> pending = new HashSet<>();

        void prune(long cutoff, int limit) {
            var iterator = messages.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (messages.size() <= limit && entry.getValue().path("time").asLong() >= cutoff) {
                    continue;
                }
                unread.remove(entry.getKey());
                pending.remove(entry.getKey());
                iterator.remove();
            }
        }
    }

    LocalInbox(Settings settings, ApplicationEventPublisher events) {
        this.settings = settings;
        this.events = events;
    }

    @Override
    public void send(Delivery delivery) {
        String type = delivery.message().path("type").asText();
        synchronized (this) {
            for (String user : delivery.users()) {
                Mailbox box = mailboxes.computeIfAbsent(user, key -> new Mailbox());
                box.messages.put(delivery.id(), delivery.message());
                if (settings.unread().accepts(type)) {
                    box.unread.add(delivery.id());
                }
                if (settings.offline().accepts(type)) {
                    box.pending.add(delivery.id());
                }
                box.prune(cutoff(), settings.inboxSize());
            }
        }
        events.publishEvent(new SendMessageEvent(this, delivery.broadcast()));
    }

    private long cutoff() {
        return System.currentTimeMillis() - settings.retention().toMillis();
    }

    @Scheduled(fixedDelay = 60000)
    synchronized void expire() {
        activities.values().removeIf(until -> until <= System.currentTimeMillis());
        mailboxes.values().forEach(box -> box.prune(cutoff(), settings.inboxSize()));
    }

    @Override
    public synchronized List<ObjectNode> list(String user, View view, long from, long to) {
        Mailbox box = mailboxes.get(user);
        if (box == null) {
            return List.of();
        }
        long start = Math.max(from, cutoff());
        Set<String> ids = switch (view) {
            case HISTORY -> box.messages.keySet();
            case PENDING -> box.pending;
            case UNREAD -> box.unread;
        };
        return ids.stream().map(box.messages::get)
                .filter(m -> m.path("time").asLong() >= start && m.path("time").asLong() <= to)
                .sorted(Comparator.comparingLong((ObjectNode m) -> m.path("time").asLong()).reversed())
                .toList();
    }

    @Override
    public synchronized void markRead(String user, Set<String> ids) {
        Mailbox box = mailboxes.get(user);
        if (box != null) {
            box.unread.removeAll(ids);
        }
    }

    @Override
    public synchronized boolean acknowledge(String user, String id) {
        Mailbox box = mailboxes.get(user);
        return box != null && box.pending.remove(id);
    }

    @Override
    public synchronized void heartbeat(String user, String task) {
        activities.put(new Activity(user, task), System.currentTimeMillis() + 60000);
    }

    @Override
    public synchronized boolean isActive(String user, String task) {
        return activities.getOrDefault(new Activity(user, task), 0L) > System.currentTimeMillis();
    }
}
