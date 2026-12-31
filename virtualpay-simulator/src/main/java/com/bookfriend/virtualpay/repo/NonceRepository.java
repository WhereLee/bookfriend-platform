package com.bookfriend.virtualpay.repo;

import java.time.Instant;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** One-time nonces ({@code vp_nonces}) for both signed API requests and cashier forms. */
@Repository
public class NonceRepository {

    private final JdbcTemplate jdbc;

    public NonceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns false when the nonce was already used (replay). */
    public boolean insertIfAbsent(String appId, String nonce, Instant now) {
        try {
            jdbc.update(
                    "INSERT INTO vp_nonces (nonce, app_id, created_at) VALUES (?, ?, ?)",
                    nonce,
                    appId,
                    java.sql.Timestamp.from(now));
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    /** Atomically consumes a cashier form nonce; returns true only for the first valid use. */
    public boolean consume(String appId, String nonce, Instant notBefore) {
        int deleted = jdbc.update(
                "DELETE FROM vp_nonces WHERE nonce = ? AND app_id = ? AND created_at >= ?",
                nonce,
                appId,
                java.sql.Timestamp.from(notBefore));
        return deleted == 1;
    }

    public int deleteOlderThan(Instant cutoff) {
        return jdbc.update("DELETE FROM vp_nonces WHERE created_at < ?", java.sql.Timestamp.from(cutoff));
    }
}
