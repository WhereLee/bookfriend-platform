package com.bookfriend.foundation.gateway;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;

public final class RedisTestSupport {

    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:8.12.2").withExposedPorts(6379);

    static {
        REDIS.start();
    }

    private RedisTestSupport() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        try {
            REDIS.execInContainer("redis-cli", "FLUSHALL");
        } catch (Exception ignored) {
        }
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }
}
