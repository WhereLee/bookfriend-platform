package com.bookfriend.foundation.mockpay.domain;

public final class PaymentStateMachine {

    public enum Decision {
        PAY,
        FAIL,
        LATE_PAY,
        IDEMPOTENT,
        CONFLICT
    }

    private PaymentStateMachine() {
    }

    public static Decision decide(ChannelPaymentStatus status, PaymentResult result) {
        if (status == null || result == null) {
            throw new IllegalArgumentException("支付状态与结果不能为空");
        }
        boolean success = result == PaymentResult.SUCCESS;
        return switch (status) {
            case INITIATED -> success ? Decision.PAY : Decision.FAIL;
            case PAID -> success ? Decision.IDEMPOTENT : Decision.CONFLICT;
            case FAILED -> success ? Decision.LATE_PAY : Decision.IDEMPOTENT;
            case EXPIRED -> success ? Decision.LATE_PAY : Decision.IDEMPOTENT;
        };
    }
}
