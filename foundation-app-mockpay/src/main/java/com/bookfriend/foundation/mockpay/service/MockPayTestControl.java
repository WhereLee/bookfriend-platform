package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.RefundResult;
import com.bookfriend.foundation.mockpay.web.dto.TestControlState;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

@Component
public class MockPayTestControl {

    private final AtomicInteger callbackDelayMillis = new AtomicInteger(0);
    private final AtomicInteger duplicateCallbacks = new AtomicInteger(0);
    private final AtomicInteger failCallbackAttempts = new AtomicInteger(0);
    private final AtomicBoolean autoCompleteRefunds;
    private final AtomicInteger refundCompletionDelayMillis;
    private final AtomicReference<RefundResult> nextRefundOutcome = new AtomicReference<>();
    private final AtomicBoolean deliveryEnabled = new AtomicBoolean(true);
    private final ConcurrentHashMap<String, RefundResult> boundRefundOutcomes =
            new ConcurrentHashMap<>();

    public MockPayTestControl(ChannelProperties properties) {
        this.autoCompleteRefunds = new AtomicBoolean(properties.getRefund().isAutoComplete());
        this.refundCompletionDelayMillis =
                new AtomicInteger(clampToInt(properties.getRefund().getCompletionDelayMs()));
    }

    public int callbackDelayMillis() {
        return callbackDelayMillis.get();
    }

    public void setCallbackDelayMillis(int value) {
        callbackDelayMillis.set(requireNonNegative(value, "callbackDelayMillis"));
    }

    public int duplicateCallbacks() {
        return duplicateCallbacks.get();
    }

    public void setDuplicateCallbacks(int value) {
        duplicateCallbacks.set(requireNonNegative(value, "duplicateCallbacks"));
    }

    public int failCallbackAttempts() {
        return failCallbackAttempts.get();
    }

    public void setFailCallbackAttempts(int value) {
        failCallbackAttempts.set(requireNonNegative(value, "failCallbackAttempts"));
    }

    public boolean isAutoCompleteRefunds() {
        return autoCompleteRefunds.get();
    }

    public void setAutoCompleteRefunds(boolean value) {
        autoCompleteRefunds.set(value);
    }

    public int refundCompletionDelayMillis() {
        return refundCompletionDelayMillis.get();
    }

    public void setRefundCompletionDelayMillis(int value) {
        refundCompletionDelayMillis.set(requireNonNegative(value, "refundCompletionDelayMillis"));
    }

    public RefundResult nextRefundOutcome() {
        return nextRefundOutcome.get();
    }

    public void setNextRefundOutcome(RefundResult value) {
        nextRefundOutcome.set(value);
    }

    public RefundResult claimNextRefundOutcome() {
        return nextRefundOutcome.getAndSet(null);
    }

    public boolean isDeliveryEnabled() {
        return deliveryEnabled.get();
    }

    public void setDeliveryEnabled(boolean value) {
        deliveryEnabled.set(value);
    }

    public void bindRefundOutcome(String channelRefundNo, RefundResult outcome) {
        if (channelRefundNo != null && outcome != null) {
            boundRefundOutcomes.put(channelRefundNo, outcome);
        }
    }

    public RefundResult takeBoundRefundOutcome(String channelRefundNo) {
        return channelRefundNo == null ? null : boundRefundOutcomes.remove(channelRefundNo);
    }

    public boolean takeForcedFailure() {
        while (true) {
            int current = failCallbackAttempts.get();
            if (current <= 0) {
                return false;
            }
            if (failCallbackAttempts.compareAndSet(current, current - 1)) {
                return true;
            }
        }
    }

    public TestControlState snapshot() {
        RefundResult outcome = nextRefundOutcome.get();
        return new TestControlState(
                callbackDelayMillis.get(),
                duplicateCallbacks.get(),
                failCallbackAttempts.get(),
                autoCompleteRefunds.get(),
                refundCompletionDelayMillis.get(),
                outcome == null ? null : outcome.name(),
                deliveryEnabled.get());
    }

    private static int requireNonNegative(int value, String field) {
        if (value < 0) {
            throw new IllegalArgumentException(field + " 不能小于 0");
        }
        return value;
    }

    private static int clampToInt(long value) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, value));
    }
}
