package com.bookfriend.gateway.aop;

/** Per-call flag telling the outer audit aspect that the inner idempotent aspect replayed a response. */
public final class IdempotentContext {

    private static final ThreadLocal<Boolean> REPLAYED = new ThreadLocal<>();

    private IdempotentContext() {}

    public static void markReplayed() {
        REPLAYED.set(Boolean.TRUE);
    }

    public static boolean wasReplayed() {
        return Boolean.TRUE.equals(REPLAYED.get());
    }

    public static void clear() {
        REPLAYED.remove();
    }
}
