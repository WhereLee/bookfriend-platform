package com.bookfriend.gateway.common.lock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * PAY-14: lease-based database mutex so only one gateway instance runs a given scheduled job at a
 * time. Expiry-based: if a holder crashes the lease lapses and another instance takes over. Unlock
 * only deletes the row when this instance still owns it (an expired-and-stolen lease is left alone).
 */
@Component
public class JobLock {

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final String ownerPrefix;
    private final Map<String, String> heldTokens = new ConcurrentHashMap<>();

    public JobLock(JdbcTemplate jdbcTemplate, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
        this.ownerPrefix = System.getProperty("user.name", "gw") + "-"
                + ProcessHandle.current().pid();
    }

    public boolean tryLock(String name, Duration lease) {
        Instant now = clock.instant();
        Instant until = now.plus(lease);
        String token = ownerPrefix + "-" + UUID.randomUUID();
        int renewed = jdbcTemplate.update(
                "UPDATE job_locks SET locked_until = ?, owner = ?, updated_at = ? "
                        + "WHERE name = ? AND locked_until <= ?",
                until,
                token,
                now,
                name,
                now);
        if (renewed == 1) {
            heldTokens.put(name, token);
            return true;
        }
        try {
            jdbcTemplate.update(
                    "INSERT INTO job_locks (name, locked_until, owner, updated_at) VALUES (?, ?, ?, ?)",
                    name,
                    until,
                    token,
                    now);
        } catch (DuplicateKeyException held) {
            return false;
        }
        heldTokens.put(name, token);
        return true;
    }

    public void unlock(String name) {
        String token = heldTokens.remove(name);
        if (token == null) {
            return;
        }
        jdbcTemplate.update("DELETE FROM job_locks WHERE name = ? AND owner = ?", name, token);
    }
}
