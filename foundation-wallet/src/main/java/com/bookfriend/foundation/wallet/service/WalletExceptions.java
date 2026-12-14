package com.bookfriend.foundation.wallet.service;

public final class WalletExceptions {

    private WalletExceptions() {
    }

    public static class InsufficientCreditsException extends RuntimeException {
        public InsufficientCreditsException(String message) {
            super(message);
        }
    }

    public static class RefundLotUsedException extends RuntimeException {
        public RefundLotUsedException(String message) {
            super(message);
        }
    }

    public static class RefundInsufficientAvailableException extends RuntimeException {
        public RefundInsufficientAvailableException(String message) {
            super(message);
        }
    }


    public static class WalletInconsistencyException extends RuntimeException {
        public WalletInconsistencyException(String message) {
            super(message);
        }
    }
}
