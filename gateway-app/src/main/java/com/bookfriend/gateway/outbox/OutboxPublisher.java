package com.bookfriend.gateway.outbox;

/** Transport abstraction used by {@link OutboxRelay} to hand one outbox event to RocketMQ. */
public interface OutboxPublisher {

    /** Publishes one event synchronously; throws on failure so the relay can schedule a retry. */
    void publish(String topic, String key, String payloadJson);
}
