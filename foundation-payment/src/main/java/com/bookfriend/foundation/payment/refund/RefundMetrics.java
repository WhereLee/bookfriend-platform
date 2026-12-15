package com.bookfriend.foundation.payment.refund;

import com.bookfriend.foundation.payment.domain.RefundStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

@Component
public class RefundMetrics {

    public static final String UNKNOWN_AGED_GAUGE = "bookfriend_refund_unknown_aged";

    private final MeterRegistry metrics;
    private final AtomicLong unknownAged = new AtomicLong();

    public RefundMetrics(MeterRegistry metrics) {
        this.metrics = metrics;
        Gauge.builder(UNKNOWN_AGED_GAUGE, unknownAged, AtomicLong::get).register(metrics);
    }

    public void state(RefundStatus status) {
        metrics.counter("refund_state_total", "status", status.name()).increment();
    }

    public void channelCall(String operation, String result) {
        metrics.counter("refund_channel_call_total", "operation", operation, "result", result)
                .increment();
    }

    public void unknownTransition() {
        metrics.counter("refund_unknown_total").increment();
    }

    public void clawInsufficient() {
        metrics.counter("refund_claw_insufficient_total").increment();
    }

    public void failedToSucceeded() {
        metrics.counter("refund_failed_to_succeeded_total").increment();
    }

    public void overRefund() {
        metrics.counter("refund_over_refund_total").increment();
    }

    public void applyFailure() {
        metrics.counter("refund_apply_failure_total").increment();
    }

    public void leaseLost() {
        metrics.counter("refund_lease_lost_total").increment();
    }

    public void dispatchFailure() {
        metrics.counter("refund_dispatch_failure_total").increment();
    }

    public void deadlockRetry(String operation) {
        metrics.counter("trade_deadlock_retry_total", "operation", operation).increment();
    }

    public void legacyNullReplay(String resource) {
        metrics.counter("idempotency_legacy_null_replay_total", "resource", resource).increment();
    }

    public void updateUnknownAged(long count) {
        unknownAged.set(Math.max(0L, count));
    }

    public long unknownAged() {
        return unknownAged.get();
    }
}
