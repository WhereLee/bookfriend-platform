package com.bookfriend.virtualpay.repo;

import java.time.Instant;

/** Row model for {@code vp_notify_tasks}. */
public record VpNotifyTask(
        long id,
        String notifyId,
        String eventType,
        String tradeNo,
        String refundNo,
        String payloadJson,
        String notifyUrl,
        int attempts,
        int maxAttempts,
        Instant nextRetryAt,
        String status) {

    public static final String PENDING = "PENDING";
    public static final String SUCCESS = "SUCCESS";
    public static final String DEAD = "DEAD";
}
