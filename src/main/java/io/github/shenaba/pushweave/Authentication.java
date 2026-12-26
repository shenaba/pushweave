package io.github.shenaba.pushweave;

import java.time.Instant;

/** Replace the default JWT implementation with a Spring bean. Reject invalid credentials with HTTP 401. */
public interface Authentication {
    record Identity(String userId, Instant expiresAt) {}
    record Grant(String token, long expiresIn) {}

    void requireAdmin(String authorization);
    Grant issue(String userId);
    Identity authenticate(String authorization);
}
