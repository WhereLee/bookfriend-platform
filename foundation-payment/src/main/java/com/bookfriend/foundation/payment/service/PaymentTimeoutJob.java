package com.bookfriend.foundation.payment.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PaymentTimeoutJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentTimeoutJob.class);

    private final PaymentService payments;
    private final int timeoutMinutes;

    public PaymentTimeoutJob(PaymentService payments,
                             @Value("${bookfriend.payment.timeout-minutes:15}") int timeoutMinutes) {
        this.payments = payments;
        this.timeoutMinutes = timeoutMinutes;
    }

    @Scheduled(fixedDelayString = "${bookfriend.payment.timeout-poll-ms:30000}")
    public void poll() {
        try {
            int changed = payments.closeStalePayments(timeoutMinutes);
            if (changed > 0) {
                log.info("closed {} stale payment records", changed);
            }
        } catch (RuntimeException error) {
            log.warn("payment timeout scan failed", error);
        }
    }
}
