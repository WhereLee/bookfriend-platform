package com.bookfriend.foundation.mockpay.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RefundAutoCompleteJob {

    private static final Logger log = LoggerFactory.getLogger(RefundAutoCompleteJob.class);

    private final ChannelRefundService refunds;

    public RefundAutoCompleteJob(ChannelRefundService refunds) {
        this.refunds = refunds;
    }

    @Scheduled(fixedDelayString = "${bookfriend.channel.refund.completion-poll-ms:300}")
    public void poll() {
        try {
            refunds.completeDueAuto();
        } catch (RuntimeException error) {
            log.warn("mockpay refund auto complete scan failed", error);
        }
    }
}
