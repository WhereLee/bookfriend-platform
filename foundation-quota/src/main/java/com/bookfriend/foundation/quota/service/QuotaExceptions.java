package com.bookfriend.foundation.quota.service;

public final class QuotaExceptions {

    private QuotaExceptions() {
    }

    public static class ReservationNotFoundException extends RuntimeException {
        public ReservationNotFoundException(String message) {
            super(message);
        }
    }

    public static class QuotaValidationException extends RuntimeException {
        public QuotaValidationException(String message) {
            super(message);
        }
    }

    public static class QuotaConflictException extends RuntimeException {
        public QuotaConflictException(String message) {
            super(message);
        }
    }

    public static class UnbilledOutstandingException extends QuotaConflictException {
        public UnbilledOutstandingException(String message) {
            super(message);
        }
    }

    public static class CreditLimitExceededException extends RuntimeException {
        public CreditLimitExceededException(String message) {
            super(message);
        }
    }

    public static class PricingRuleNotFoundException extends RuntimeException {
        public PricingRuleNotFoundException() {
            super("定价规则不存在");
        }
    }
}
