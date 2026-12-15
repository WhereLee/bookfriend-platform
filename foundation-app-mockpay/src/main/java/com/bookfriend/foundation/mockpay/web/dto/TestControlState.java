package com.bookfriend.foundation.mockpay.web.dto;

public record TestControlState(
        int callbackDelayMillis,
        int duplicateCallbacks,
        int failCallbackAttempts,
        boolean autoCompleteRefunds,
        int refundCompletionDelayMillis,
        String nextRefundOutcome,
        boolean deliveryEnabled) {
}
