package com.bookfriend.foundation.payment.service;

public final class PaymentExceptions {

    private PaymentExceptions() {
    }

    public static class PaymentConflictException extends RuntimeException {
        public PaymentConflictException(String message) {
            super(message);
        }
    }

    public static class PaymentNotFoundException extends RuntimeException {
        public PaymentNotFoundException() {
            super("支付单不存在");
        }
    }

    public static class InvalidCallbackSignatureException extends RuntimeException {
        public InvalidCallbackSignatureException(String message) {
            super(message);
        }
    }

    public static class RefundNotFoundException extends RuntimeException {
        public RefundNotFoundException() {
            super("退款记录不存在");
        }
    }

    public static class RefundNotAllowedException extends RuntimeException {
        public RefundNotAllowedException(String message) {
            super(message);
        }
    }

    public static class PaymentChannelUnavailableException extends RuntimeException {
        public PaymentChannelUnavailableException(String message) {
            super(message);
        }
    }

    public static class RefundConflictException extends RuntimeException {
        public RefundConflictException(String message) {
            super(message);
        }
    }
}
