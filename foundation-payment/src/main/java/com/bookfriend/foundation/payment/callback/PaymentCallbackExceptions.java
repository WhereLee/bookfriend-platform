package com.bookfriend.foundation.payment.callback;

import com.bookfriend.foundation.payment.service.PaymentExceptions;

public final class PaymentCallbackExceptions {

    private PaymentCallbackExceptions() {
    }

    public static class CallbackStorageUnavailableException extends RuntimeException {
        public CallbackStorageUnavailableException(String message) {
            super(message);
        }
    }

    public static class CallbackConflictException extends PaymentExceptions.PaymentConflictException {
        public CallbackConflictException(String message) {
            super(message);
        }
    }

    public static class CallbackNotFoundException extends PaymentExceptions.PaymentNotFoundException {
        public CallbackNotFoundException() {
            super();
        }

        @Override
        public String getMessage() {
            return "回调记录不存在";
        }
    }

    public static class LeaseLostException extends RuntimeException {
        public LeaseLostException(String message) {
            super(message);
        }
    }

    public static class PayloadIntegrityException extends RuntimeException {
        public PayloadIntegrityException(String message) {
            super(message);
        }
    }
}
