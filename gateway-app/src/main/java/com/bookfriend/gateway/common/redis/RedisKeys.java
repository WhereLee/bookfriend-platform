package com.bookfriend.gateway.common.redis;

/** Redis key layout (prefix {@code bf:gw:}, hash tags for cluster compatibility, every key has a TTL). */
public final class RedisKeys {

    public static final String PREFIX = "bf:gw:";

    private RedisKeys() {}

    public static String rpmKey(long userId, long epochMinute) {
        return PREFIX + "rl:{" + userId + "}:rpm:" + epochMinute;
    }

    public static String inflightKey(long userId) {
        return PREFIX + "rl:{" + userId + "}:inflight";
    }

    public static String tpmKey(long userId, long epochMinute) {
        return PREFIX + "rl:{" + userId + "}:tpm:" + epochMinute;
    }

    public static String channelKey(long channelId) {
        return PREFIX + "ch:{" + channelId + "}";
    }

    public static String authWindowKey(String scope, String discriminator) {
        return PREFIX + "auth:" + scope + ":" + discriminator;
    }
}
