package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.persistence.ChannelNonceMapper;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import java.time.Clock;
import java.time.LocalDateTime;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

@Component
public class JdbcChannelNonceStore implements ChannelNonceStore {

    private final ChannelNonceMapper nonces;
    private final ChannelProperties properties;
    private final Clock clock;

    public JdbcChannelNonceStore(ChannelNonceMapper nonces, ChannelProperties properties,
                                 Clock clock) {
        this.nonces = nonces;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public boolean tryRegister(String nonce) {
        LocalDateTime now = ChannelTime.now(clock);
        long ttlSeconds = Math.max(60L, properties.getNonce().getTtlSeconds());
        try {
            return nonces.insert(nonce, now.plusSeconds(ttlSeconds), now) == 1;
        } catch (DuplicateKeyException replay) {
            return false;
        }
    }

    public int cleanupExpired() {
        return nonces.deleteExpired(ChannelTime.now(clock));
    }
}
