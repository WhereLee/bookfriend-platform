package com.bookfriend.gateway.common.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Gateway business metrics registered against Micrometer (names follow architecture §9.1). */
@org.springframework.stereotype.Component
public class GatewayMetrics {

    private static final String NONE = "NONE";

    private final MeterRegistry registry;
    private final ConcurrentMap<Long, AtomicInteger> streamsInflight = new ConcurrentHashMap<>();
    private final java.util.Set<Long> registeredStreamGauges = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public GatewayMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void requestCompleted(String model, String status, String errorCode) {
        Counter.builder("bf.gateway.requests")
                .description("Chat requests by model, terminal status and error code")
                .tag("model", safe(model))
                .tag("status", safe(status))
                .tag("error_code", safe(errorCode))
                .register(registry)
                .increment();
    }

    public void ttft(String model, long nanos) {
        Timer.builder("bf.gateway.ttft")
                .description("Time to first forwarded upstream event")
                .tag("model", safe(model))
                .register(registry)
                .record(Duration.ofNanos(Math.max(0, nanos)));
    }

    public void upstreamDuration(long channelId, String outcome, long nanos) {
        Timer.builder("bf.gateway.upstream.duration")
                .description("Upstream attempt duration by channel and outcome")
                .tag("channel", Long.toString(channelId))
                .tag("outcome", outcome)
                .register(registry)
                .record(Duration.ofNanos(Math.max(0, nanos)));
    }

    public void walletHold(String result, long nanos) {
        Timer.builder("bf.gateway.wallet.hold")
                .description("Wallet hold latency by result")
                .tag("result", result)
                .register(registry)
                .record(Duration.ofNanos(Math.max(0, nanos)));
    }

    public void walletSettle(String result, long nanos) {
        Timer.builder("bf.gateway.wallet.settle")
                .description("Wallet settle latency by result")
                .tag("result", result)
                .register(registry)
                .record(Duration.ofNanos(Math.max(0, nanos)));
    }

    public void settleInvariantViolation() {
        Counter.builder("bf.gateway.settle.invariant.violations")
                .description("Money invariant violations; must stay zero")
                .register(registry)
                .increment();
    }

    public void rateLimited(String scope) {
        Counter.builder("bf.gateway.rate.limited")
                .description("Admission/rate limit rejections by scope")
                .tag("scope", safe(scope))
                .register(registry)
                .increment();
    }

    public void subscriptionPeriodAdvanced() {
        Counter.builder("bf.gateway.subscription.period.advanced")
                .description("Subscription periods advanced by the billing job")
                .register(registry)
                .increment();
    }

    public void subscriptionRenewal(String outcome) {
        Counter.builder("bf.gateway.subscription.renewal.total")
                .description("Subscription renewal attempts by outcome")
                .tag("outcome", safe(outcome))
                .register(registry)
                .increment();
    }

    public void subscriptionAgreementRelease(String outcome) {
        Counter.builder("bf.gateway.subscription.agreement.release")
                .description("Pending auto-renew agreement release attempts by outcome")
                .tag("outcome", safe(outcome))
                .register(registry)
                .increment();
    }

    public void subscriptionGraceEntered() {
        Counter.builder("bf.gateway.subscription.grace.entered")
                .description("Subscriptions that entered the renewal grace window")
                .register(registry)
                .increment();
    }

    public void supportKb(String outcome) {
        Counter.builder("bf.gateway.support.kb")
                .description("Knowledge-base search/feedback outcomes")
                .tag("outcome", safe(outcome))
                .register(registry)
                .increment();
    }

    public void supportAssistant(String provider, String status) {
        Counter.builder("bf.gateway.support.assistant")
                .description("Ticket assistant generations by provider and status")
                .tag("provider", safe(provider))
                .tag("status", safe(status))
                .register(registry)
                .increment();
    }

    public void supportSlaBreached(String kind) {
        Counter.builder("bf.gateway.support.sla.breached")
                .description("Support tickets that breached an SLA clock, by kind")
                .tag("kind", safe(kind))
                .register(registry)
                .increment();
    }

    public void holdExpired() {
        Counter.builder("bf.gateway.holds.expired")
                .description("Holds reclaimed by the expiry sweeper")
                .register(registry)
                .increment();
    }

    public void paymentOrder(String status) {
        Counter.builder("bf.gateway.payment.orders")
                .description("Payment order transitions observed")
                .tag("status", safe(status))
                .register(registry)
                .increment();
    }

    public void paymentCallback(String result) {
        Counter.builder("bf.gateway.payment.callbacks")
                .description("Payment callbacks by result")
                .tag("result", safe(result))
                .register(registry)
                .increment();
    }

    public void paymentCallbackInvalid(String reason) {
        Counter.builder("bf.gateway.payment.callback.invalid")
                .description("Rejected payment callbacks by reason")
                .tag("reason", safe(reason))
                .register(registry)
                .increment();
    }

    public void paymentRepair(String result) {
        Counter.builder("bf.gateway.payment.repair")
                .description("Payment maintenance actions by result")
                .tag("result", safe(result))
                .register(registry)
                .increment();
    }

    public void refund(String status) {
        Counter.builder("bf.gateway.refunds")
                .description("Refund orders by status transition")
                .tag("status", safe(status))
                .register(registry)
                .increment();
    }

    public void reconDiffOpen(String kind, String type) {
        Counter.builder("bf.gateway.recon.diff.open")
                .description("Reconciliation diff items created (OPEN)")
                .tag("kind", safe(kind))
                .tag("type", safe(type))
                .register(registry)
                .increment();
    }

    public void reconRun(String kind, String status) {
        Counter.builder("bf.gateway.recon.runs")
                .description("Reconciliation runs completed by kind and status")
                .tag("kind", safe(kind))
                .tag("status", safe(status))
                .register(registry)
                .increment();
    }

    public void reconItemResolved(String kind, String status) {
        Counter.builder("bf.gateway.recon.items.resolved")
                .description("Reconciliation diff items resolved by kind and final status")
                .tag("kind", safe(kind))
                .tag("status", safe(status))
                .register(registry)
                .increment();
    }

    public void outboxPublished(String eventType) {
        Counter.builder("bf.gateway.outbox.published")
                .description("Outbox events published to RocketMQ")
                .tag("event_type", safe(eventType))
                .register(registry)
                .increment();
    }

    public void outboxRetry(String eventType) {
        Counter.builder("bf.gateway.outbox.retry")
                .description("Outbox publication retries scheduled")
                .tag("event_type", safe(eventType))
                .register(registry)
                .increment();
    }

    public void outboxFailed(String eventType) {
        Counter.builder("bf.gateway.outbox.failed")
                .description("Outbox events marked FAILED after exhausting retries")
                .tag("event_type", safe(eventType))
                .register(registry)
                .increment();
    }

    public void notificationCreated(String kind) {
        Counter.builder("bf.gateway.notifications.created")
                .description("Inbox notifications created")
                .tag("kind", safe(kind))
                .register(registry)
                .increment();
    }

    public void mqConsumed(String topic) {
        Counter.builder("bf.gateway.mq.consumed")
                .description("RocketMQ messages consumed successfully")
                .tag("topic", safe(topic))
                .register(registry)
                .increment();
    }

    public void mqConsumeFailed(String topic) {
        Counter.builder("bf.gateway.mq.consume_failed")
                .description("RocketMQ messages failed and were scheduled for redelivery")
                .tag("topic", safe(topic))
                .register(registry)
                .increment();
    }

    public void auditWriteFailure(String action) {
        Counter.builder("bf.gateway.audit.write.failure")
                .description("Audit log write failures")
                .tag("action", safe(action))
                .register(registry)
                .increment();
    }

    public void walletMutation(String method, long nanos) {
        Timer.builder("bf.gateway.wallet.mutation")
                .description("Wallet mutation method duration guarded by @WalletMutation")
                .tag("method", safe(method))
                .register(registry)
                .record(Duration.ofNanos(Math.max(0, nanos)));
    }

    public void streamStarted(long channelId) {
        counter(channelId).incrementAndGet();
        registerStreamGauge(channelId);
    }

    public void streamFinished(long channelId) {
        AtomicInteger counter = counter(channelId);
        counter.updateAndGet(value -> Math.max(0, value - 1));
    }

    private AtomicInteger counter(long channelId) {
        return streamsInflight.computeIfAbsent(channelId, id -> new AtomicInteger());
    }

    private void registerStreamGauge(long channelId) {
        if (registeredStreamGauges.add(channelId)) {
            AtomicInteger counter = counter(channelId);
            Gauge.builder("bf.gateway.streams.inflight", counter, AtomicInteger::get)
                    .description("In-flight SSE streams per upstream channel")
                    .tag("channel", Long.toString(channelId))
                    .register(registry);
        }
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? NONE : value;
    }
}
