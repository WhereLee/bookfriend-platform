package com.bookfriend.foundation.payment.callback;

import java.time.Clock;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PaymentCallbackNonceCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackNonceCleanupJob.class);

    private final PaymentCallbackNonceMapper nonces;
    private final Clock clock;
    private final long retentionSeconds;

    public PaymentCallbackNonceCleanupJob(
            PaymentCallbackNonceMapper nonces, Clock clock,
            @Value("${bookfriend.payment.callback.nonce-retention-seconds:600}")
            long retentionSeconds) {
        this.nonces = nonces;
        this.clock = clock;
        this.retentionSeconds = Math.max(0L, retentionSeconds);
    }

    @Scheduled(fixedDelayString = "${bookfriend.payment.callback.nonce-cleanup-poll-ms:60000}")
    public void cleanup() {
        try {
            LocalDateTime cutoff = LocalDateTime.now(clock).minusSeconds(retentionSeconds);
            int deleted = nonces.deleteExpired(cutoff);
            if (deleted > 0) {
                log.info("deleted {} expired payment callback nonces", deleted);
            }
        } catch (RuntimeException error) {
            log.warn("payment callback nonce cleanup failed error={}",
                    error.getClass().getSimpleName());
        }
    }
}
