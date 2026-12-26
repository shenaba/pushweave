package io.github.shenaba.pushweave;

/** Only the targeting predicate and the message cross the wire, never an expanded group roster. */
public record Broadcast(String revision, PushRequest request) {}
