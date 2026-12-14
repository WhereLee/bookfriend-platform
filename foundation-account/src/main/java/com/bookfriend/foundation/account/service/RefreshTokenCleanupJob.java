package com.bookfriend.foundation.account.service;

import java.time.Clock;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


@Component
public class RefreshTokenCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenCleanupJob.class);

    private final RefreshTokenService refreshTokens;
    private final Clock clock;

    public RefreshTokenCleanupJob(RefreshTokenService refreshTokens, Clock clock) {
        this.refreshTokens = refreshTokens;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${bookfriend.account.refresh-token-cleanup-ms:3600000}",
            initialDelayString = "${bookfriend.account.refresh-token-cleanup-initial-delay-ms:60000}")
    public void poll() {
        try {
            int purged = refreshTokens.purgeExpired(LocalDateTime.now(clock));
            if (purged > 0) {
                log.info("purged {} expired refresh tokens", purged);
            }
        } catch (RuntimeException error) {
            log.warn("refresh token cleanup failed", error);
        }
    }
}
