package com.bookfriend.foundation.flashsale.service;

public final class FlashSaleExceptions {

    private FlashSaleExceptions() {
    }

    public static class ActivityNotFoundException extends RuntimeException {
        public ActivityNotFoundException(String message) {
            super(message);
        }
    }

    public static class ActivityNotActiveException extends RuntimeException {
        public ActivityNotActiveException(String message) {
            super(message);
        }
    }

    public static class SoldOutException extends RuntimeException {
        public SoldOutException(String message) {
            super(message);
        }
    }

    public static class LimitReachedException extends RuntimeException {
        public LimitReachedException(String message) {
            super(message);
        }
    }

    public static class InvalidActivityException extends RuntimeException {
        public InvalidActivityException(String message) {
            super(message);
        }
    }
}
