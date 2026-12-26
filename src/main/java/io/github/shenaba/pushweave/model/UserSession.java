package io.github.shenaba.pushweave.model;

import io.github.shenaba.pushweave.Authentication.Identity;
import io.github.shenaba.pushweave.UserDirectory.Profile;
import io.netty.util.concurrent.EventExecutor;

import java.time.Instant;
import java.util.LinkedHashSet;

/** Bound to one authenticated Channel. Only its ordered worker modifies the recent IDs. */
public final class UserSession {
    private final Identity identity;
    private final Profile profile;
    private final EventExecutor worker;
    private final LinkedHashSet<String> recent = new LinkedHashSet<>();

    public UserSession(Identity identity, Profile profile, EventExecutor worker) {
        this.identity = identity;
        this.profile = profile;
        this.worker = worker;
    }

    public String userId() {
        return identity.userId();
    }

    public Profile profile() {
        return profile;
    }

    public EventExecutor worker() {
        return worker;
    }

    public boolean expired() {
        return !identity.expiresAt().isAfter(Instant.now());
    }

    public boolean firstDelivery(String id) {
        if (!recent.add(id)) {
            return false;
        }
        if (recent.size() > 1024) {
            recent.remove(recent.iterator().next());
        }
        return true;
    }
}
