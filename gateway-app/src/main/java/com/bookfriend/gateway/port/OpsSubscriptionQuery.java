package com.bookfriend.gateway.port;

/** Read-only subscription aggregates for the ops overview (billing implements). */
public interface OpsSubscriptionQuery {

    /** Subscriptions currently in {@code ACTIVE} status (including those in their grace period). */
    long countActive();
}
