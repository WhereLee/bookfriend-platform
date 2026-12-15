package com.bookfriend.foundation.payment.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PaymentChannelSyncJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentChannelSyncJob.class);

    private final PaymentService payments;

    public PaymentChannelSyncJob(PaymentService payments) {
        this.payments = payments;
    }

    @Scheduled(fixedDelayString = "${bookfriend.payment.channel-sync.poll-ms:5000}")
    public void poll() {
        try {
            int processed = payments.syncChannelPayments();
            if (processed > 0) {
                log.info("synced {} payment channel records", processed);
            }
        } catch (RuntimeException error) {
            log.warn("payment channel sync scan failed error={}", error.getClass().getSimpleName());
        }
    }
}
