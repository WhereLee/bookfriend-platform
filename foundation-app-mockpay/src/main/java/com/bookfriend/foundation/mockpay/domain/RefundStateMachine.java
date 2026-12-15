package com.bookfriend.foundation.mockpay.domain;

public final class RefundStateMachine {

    public enum Decision {
        SUCCEED,
        FAIL,
        IDEMPOTENT,
        CONFLICT
    }

    private RefundStateMachine() {
    }

    public static Decision decide(ChannelRefundStatus status, RefundResult result) {
        if (status == null || result == null) {
            throw new IllegalArgumentException("退款状态与结果不能为空");
        }
        return switch (status) {
            case PROCESSING -> result == RefundResult.SUCCEEDED ? Decision.SUCCEED : Decision.FAIL;
            case SUCCEEDED -> result == RefundResult.SUCCEEDED ? Decision.IDEMPOTENT : Decision.CONFLICT;
            case FAILED -> result == RefundResult.FAILED ? Decision.IDEMPOTENT : Decision.CONFLICT;
        };
    }
}
