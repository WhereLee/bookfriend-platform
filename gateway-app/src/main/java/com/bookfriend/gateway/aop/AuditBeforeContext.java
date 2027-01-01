package com.bookfriend.gateway.aop;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OPS-9: services capture the real pre-change row inside the transaction via {@link #set(Map)};
 * the outer {@code @AuditLog} aspect picks it up as the audit {@code before} snapshot instead of
 * recording the request payload.
 */
public final class AuditBeforeContext {

    private static final ThreadLocal<Map<String, Object>> SNAPSHOT = new ThreadLocal<>();

    private AuditBeforeContext() {}

    public static void set(Map<String, Object> snapshot) {
        SNAPSHOT.set(new LinkedHashMap<>(snapshot));
    }

    public static Map<String, Object> poll() {
        Map<String, Object> snapshot = SNAPSHOT.get();
        SNAPSHOT.remove();
        return snapshot;
    }

    public static void clear() {
        SNAPSHOT.remove();
    }
}
