package com.bookfriend.foundation.core.internal;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class JdbcInternalNonceStore implements InternalNonceStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcInternalNonceStore.class);
    private static final long NONCE_TTL_SECONDS = 600;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final AtomicLong inserts = new AtomicLong();

    public JdbcInternalNonceStore(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    public boolean tryRegister(String nonce) {
        LocalDateTime now = LocalDateTime.now(clock);
        try {
            int inserted = jdbc.update("""
                    INSERT INTO common_internal_nonces (nonce, expires_at, created_at)
                    VALUES (?, ?, ?)
                    """, nonce, now.plusSeconds(NONCE_TTL_SECONDS), now);
            if (inserted != 1) {
                return false;
            }
        } catch (DuplicateKeyException replay) {
            return false;
        }
        if (inserts.incrementAndGet() % 256 == 0) {
            try {
                jdbc.update("DELETE FROM common_internal_nonces WHERE expires_at < ?", now);
            } catch (RuntimeException cleanupError) {
                log.warn("internal nonce cleanup failed error={}", cleanupError.getClass().getSimpleName());
            }
        }
        return true;
    }
}
