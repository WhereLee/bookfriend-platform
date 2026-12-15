package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.CallbackDelivery;
import com.bookfriend.foundation.mockpay.service.CallbackDeliveryService.ClaimBatch;
import com.bookfriend.foundation.mockpay.service.CallbackDeliveryService.ClaimedDelivery;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class CallbackDeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(CallbackDeliveryWorker.class);
    private static final int MAX_ERROR_LENGTH = 1000;

    private final CallbackDeliveryService deliveries;
    private final CallbackSender sender;
    private final MockPayTestControl testControl;
    private final MockPayMetrics metrics;
    private final ChannelProperties properties;
    private final Clock clock;
    private final String instanceId;

    @Autowired
    public CallbackDeliveryWorker(CallbackDeliveryService deliveries, CallbackSender sender,
                                  MockPayTestControl testControl, MockPayMetrics metrics,
                                  ChannelProperties properties, Clock clock) {
        this(deliveries, sender, testControl, metrics, properties, clock,
                "mockpay-" + UUID.randomUUID());
    }

    CallbackDeliveryWorker(CallbackDeliveryService deliveries, CallbackSender sender,
                           MockPayTestControl testControl, MockPayMetrics metrics,
                           ChannelProperties properties, Clock clock, String instanceId) {
        this.deliveries = deliveries;
        this.sender = sender;
        this.testControl = testControl;
        this.metrics = metrics;
        this.properties = properties;
        this.clock = clock;
        this.instanceId = instanceId;
    }

    @Scheduled(fixedDelayString = "${bookfriend.channel.callback.poll-ms:200}")
    public void poll() {
        try {
            deliverDue();
        } catch (RuntimeException error) {
            log.warn("mockpay callback delivery poll failed", error);
        }
    }

    public void deliverDue() {
        if (!testControl.isDeliveryEnabled()) {
            return;
        }
        LocalDateTime now = ChannelTime.now(clock);
        int batchSize = Math.max(1, properties.getCallback().getBatchSize());
        long leaseSeconds = Math.max(1L, properties.getCallback().getLeaseSeconds());
        ClaimBatch batch = deliveries.claimDue(now, batchSize, instanceId, leaseSeconds);
        for (CallbackDelivery exhausted : batch.deadOnClaim()) {
            metrics.callbackDelivery("dead");
            log.warn("mockpay callback delivery dead on claim id={} eventId={}",
                    exhausted.id(), exhausted.eventId());
        }
        for (ClaimedDelivery claimed : batch.claimed()) {
            deliverOne(claimed);
        }
    }

    private void deliverOne(ClaimedDelivery claimed) {
        CallbackDelivery delivery = claimed.delivery();
        int attemptNumber = claimed.attemptNumber();
        int maxAttempts = Math.max(1, delivery.maxAttempts());
        CallbackSender.SendResult result;
        if (testControl.takeForcedFailure()) {
            result = new CallbackSender.SendResult(false, "FORCED_FAILURE", null);
        } else {
            result = sender.send(delivery);
        }
        LocalDateTime now = ChannelTime.now(clock);
        if (result.delivered()) {
            int updated = deliveries.markDelivered(delivery.id(), instanceId,
                    result.signature(), now);
            if (updated > 0) {
                metrics.callbackDelivery("delivered");
            } else {
                log.warn("mockpay callback lease lost before delivered id={} eventId={}",
                        delivery.id(), delivery.eventId());
            }
            return;
        }
        String error = truncateError(result.error());
        if (CallbackRetryPolicy.exhausted(attemptNumber, maxAttempts)) {
            int updated = deliveries.markDead(delivery.id(), instanceId, error,
                    result.signature(), now);
            if (updated > 0) {
                metrics.callbackDelivery("dead");
                log.warn("mockpay callback delivery dead id={} eventId={} attempts={} error={}",
                        delivery.id(), delivery.eventId(), attemptNumber, error);
            } else {
                log.warn("mockpay callback lease lost before dead id={} eventId={}",
                        delivery.id(), delivery.eventId());
            }
            return;
        }
        long delayMs = CallbackRetryPolicy.retryDelayMillis(attemptNumber,
                properties.getCallback().getRetryBaseMs(),
                properties.getCallback().getRetryMaxMs());
        LocalDateTime nextAttemptAt = now.plusNanos(delayMs * 1_000_000L);
        int updated = deliveries.markRetry(delivery.id(), instanceId, nextAttemptAt, error,
                result.signature(), now);
        if (updated > 0) {
            metrics.callbackDelivery("retry");
        } else {
            log.warn("mockpay callback lease lost before retry id={} eventId={}",
                    delivery.id(), delivery.eventId());
        }
    }

    private static String truncateError(String error) {
        if (error == null || error.isBlank()) {
            return "DELIVERY_FAILED";
        }
        String trimmed = error.trim();
        return trimmed.length() > MAX_ERROR_LENGTH
                ? trimmed.substring(0, MAX_ERROR_LENGTH) : trimmed;
    }
}
