package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.web.JdbcChannelNonceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class NonceCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(NonceCleanupJob.class);

    private final JdbcChannelNonceStore nonces;

    public NonceCleanupJob(JdbcChannelNonceStore nonces) {
        this.nonces = nonces;
    }

    @Scheduled(fixedDelayString = "${bookfriend.channel.nonce.cleanup-poll-ms:60000}")
    public void poll() {
        try {
            int removed = nonces.cleanupExpired();
            if (removed > 0) {
                log.info("mockpay cleaned {} expired request nonces", removed);
            }
        } catch (RuntimeException error) {
            log.warn("mockpay nonce cleanup failed", error);
        }
    }
}
