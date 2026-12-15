package com.bookfriend.foundation.flashsale.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class FlashSaleStatusJob {

    private static final Logger log = LoggerFactory.getLogger(FlashSaleStatusJob.class);

    private final FlashSaleService flashSales;

    public FlashSaleStatusJob(FlashSaleService flashSales) {
        this.flashSales = flashSales;
    }

    @Scheduled(fixedDelayString = "${bookfriend.flashsale.poll-ms:30000}")
    public void poll() {
        try {
            flashSales.activateDue();
            flashSales.endDue();
            flashSales.reconcileActive();
        } catch (RuntimeException error) {
            log.warn("flashsale status scan failed", error);
        }
    }
}
