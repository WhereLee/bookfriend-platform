package com.bookfriend.foundation.payment.service;

public final class PaymentExceptions {

    private PaymentExceptions() {
    }

    public static class PaymentConflictException extends RuntimeException {
        public PaymentConflictException(String message) {
            super(message);
        }
    }

    public static class RefundNotAllowedException extends RuntimeException {
        public RefundNotAllowedException(String message) {
            super(message);
        }
    }
}
