package io.github.shenaba.pushweave;

import java.time.Duration;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("pushweave")
record Settings(String adminKey, String jwtSecret, String directory, boolean redis, String namespace,
                int inboxSize, Duration retention, @DefaultValue Rule offline, @DefaultValue Rule unread) {
    Settings {
        if (inboxSize < 1 || inboxSize > 10000 || retention.toSeconds() < 1) {
            throw new IllegalArgumentException("Set inbox-size to 1..10000 and retention to at least 1s");
        }
        if (!namespace.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid Redis namespace");
        }
    }

    record Rule(Set<String> includeTypes, Set<String> excludeTypes) {
        Rule {
            includeTypes = includeTypes == null ? Set.of() : Set.copyOf(includeTypes);
            excludeTypes = excludeTypes == null ? Set.of() : Set.copyOf(excludeTypes);
        }

        boolean accepts(String type) {
            return !excludeTypes.contains(type) && (includeTypes.isEmpty() || includeTypes.contains(type));
        }
    }
}
