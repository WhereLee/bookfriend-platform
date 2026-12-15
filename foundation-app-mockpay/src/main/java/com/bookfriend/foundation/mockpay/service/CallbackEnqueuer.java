package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.CallbackEventType;
import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.persistence.CallbackDeliveryMapper;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import java.time.Clock;
import java.time.LocalDateTime;
import org.springframework.stereotype.Component;

@Component
public class CallbackEnqueuer {

    private final CallbackDeliveryMapper deliveries;
    private final ChannelProperties properties;
    private final MockPayTestControl testControl;
    private final Clock clock;

    public CallbackEnqueuer(CallbackDeliveryMapper deliveries, ChannelProperties properties,
                            MockPayTestControl testControl, Clock clock) {
        this.deliveries = deliveries;
        this.properties = properties;
        this.testControl = testControl;
        this.clock = clock;
    }

    public void enqueuePaymentEvent(ChannelPayment payment, CallbackEventType eventType,
                                    String reason, LocalDateTime occurredAt) {
        CallbackPayloadBuilder.CallbackPayload payload = CallbackPayloadBuilder.build(
                eventType, payment.merchantPaymentNo(), payment.externalTxnId(),
                payment.amountCents(), reason, occurredAt);
        LocalDateTime now = ChannelTime.now(clock);
        long delayMillis = Math.max(0, testControl.callbackDelayMillis());
        LocalDateTime nextAttemptAt = now.plusNanos(delayMillis * 1_000_000L);
        int maxAttempts = Math.max(1, properties.getCallback().getMaxAttempts());
        int duplicates = Math.max(0, testControl.duplicateCallbacks());
        for (int copy = 0; copy <= duplicates; copy++) {
            deliveries.insert(
                    payload.eventId(),
                    payload.eventType().name(),
                    payment.merchantPaymentNo(),
                    payment.externalTxnId(),
                    payment.notifyUrl(),
                    payload.payloadJson(),
                    payload.payloadSha256(),
                    maxAttempts,
                    nextAttemptAt,
                    now);
        }
    }
}
