package com.bookfriend.gateway.common.redis;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Lua scripts loaded from {@code classpath:redis/lua}. Spring Data Redis executes them via EVALSHA
 * and transparently falls back to EVAL on NOSCRIPT; {@code now} is always passed in by the caller.
 */
@Component
public class RedisScripts {

    private final DefaultRedisScript<String> admission = load("redis/lua/admission.lua");
    private final DefaultRedisScript<String> release = load("redis/lua/release.lua");
    private final DefaultRedisScript<String> channelAcquire = load("redis/lua/channel_acquire.lua");
    private final DefaultRedisScript<String> channelRelease = load("redis/lua/channel_release.lua");
    private final DefaultRedisScript<String> authRateLimit = load("redis/lua/auth_rate_limit.lua");

    public DefaultRedisScript<String> admission() {
        return admission;
    }

    public DefaultRedisScript<String> release() {
        return release;
    }

    public DefaultRedisScript<String> channelAcquire() {
        return channelAcquire;
    }

    public DefaultRedisScript<String> channelRelease() {
        return channelRelease;
    }

    public DefaultRedisScript<String> authRateLimit() {
        return authRateLimit;
    }

    private static DefaultRedisScript<String> load(String path) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(String.class);
        return script;
    }
}
