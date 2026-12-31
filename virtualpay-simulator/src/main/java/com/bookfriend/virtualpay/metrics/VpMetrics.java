package com.bookfriend.virtualpay.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Channel-side counters exposed through /actuator/prometheus. */
@Component
public class VpMetrics {

    private final MeterRegistry registry;

    public VpMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void tradePaid() {
        Counter.builder("vp_trade_paid_total")
                .description("VirtualPay trades marked PAID")
                .register(registry)
                .increment();
    }

    public void refundSuccess() {
        Counter.builder("vp_refund_success_total")
                .description("VirtualPay refunds finished SUCCESS")
                .register(registry)
                .increment();
    }

    public void notifyDead() {
        Counter.builder("vp_notify_dead_total")
                .description("VirtualPay callbacks moved to DEAD after exhausting retries")
                .register(registry)
                .increment();
    }

    public void agreementSigned() {
        Counter.builder("vp_agreement_signed_total")
                .description("VirtualPay auto-renew agreements signed on the cashier page")
                .register(registry)
                .increment();
    }

    public void agreementCancelled() {
        Counter.builder("vp_agreement_cancelled_total")
                .description("VirtualPay auto-renew agreements cancelled by the merchant")
                .register(registry)
                .increment();
    }

    public void notifyDelivered() {
        Counter.builder("vp_notify_delivered_total")
                .description("VirtualPay callbacks acknowledged with SUCCESS")
                .register(registry)
                .increment();
    }
}
