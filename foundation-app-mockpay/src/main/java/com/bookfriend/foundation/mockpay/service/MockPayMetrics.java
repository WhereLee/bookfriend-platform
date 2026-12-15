package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.persistence.CallbackDeliveryMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MockPayMetrics {

    private static final Logger log = LoggerFactory.getLogger(MockPayMetrics.class);

    private final MeterRegistry registry;
    private final CallbackDeliveryMapper deliveries;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong dead = new AtomicLong();

    public MockPayMetrics(MeterRegistry registry, CallbackDeliveryMapper deliveries) {
        this.registry = registry;
        this.deliveries = deliveries;
        Gauge.builder("mockpay_callback_delivery_pending", pending, AtomicLong::doubleValue)
                .description("MOCK 渠道待投递回调数量（NEW/PROCESSING）")
                .register(registry);
        Gauge.builder("mockpay_callback_delivery_dead", dead, AtomicLong::doubleValue)
                .description("MOCK 渠道进入 DEAD 的回调数量")
                .register(registry);
    }

    public void callbackDelivery(String result) {
        registry.counter("mockpay_callback_delivery_total", "result", result).increment();
    }

    public void payment(String event) {
        registry.counter("mockpay_payment_total", "event", event).increment();
    }

    public void payment(String event, long count) {
        if (count > 0) {
            registry.counter("mockpay_payment_total", "event", event).increment(count);
        }
    }

    public void refund(String event) {
        registry.counter("mockpay_refund_total", "event", event).increment();
    }

    @Scheduled(fixedDelayString = "${bookfriend.channel.metrics-poll-ms:1000}")
    public void refreshGauges() {
        try {
            pending.set(deliveries.countPending());
            dead.set(deliveries.countDead());
        } catch (RuntimeException error) {
            log.warn("mockpay gauge refresh failed error={}", error.getClass().getSimpleName());
        }
    }
}
