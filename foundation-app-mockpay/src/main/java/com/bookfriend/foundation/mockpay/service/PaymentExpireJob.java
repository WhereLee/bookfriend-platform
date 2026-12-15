package com.bookfriend.foundation.mockpay.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PaymentExpireJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentExpireJob.class);

    private final ChannelPaymentService payments;

    public PaymentExpireJob(ChannelPaymentService payments) {
        this.payments = payments;
    }

    @Scheduled(fixedDelayString = "${bookfriend.channel.payment.expire-poll-ms:5000}")
    public void poll() {
        try {
            payments.expireOverdue();
        } catch (RuntimeException error) {
            log.warn("mockpay payment expire scan failed", error);
        }
    }
}
