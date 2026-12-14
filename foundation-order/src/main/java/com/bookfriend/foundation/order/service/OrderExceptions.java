package com.bookfriend.foundation.order.service;

public final class OrderExceptions {

    private OrderExceptions() {
    }

    public static class OrderNotFoundException extends RuntimeException {
        public OrderNotFoundException(String message) {
            super(message);
        }
    }

    public static class OrderStateConflictException extends RuntimeException {
        public OrderStateConflictException(String message) {
            super(message);
        }
    }

    public static class ProductUnavailableException extends RuntimeException {
        public ProductUnavailableException(String message) {
            super(message);
        }
    }
}
