package com.bookfriend.foundation.mockpay.service;

public final class CallbackRetryPolicy {

    private CallbackRetryPolicy() {
    }

    public static long retryDelayMillis(int attempt, long baseMs, long maxMs) {
        long base = Math.max(1L, baseMs);
        long cap = Math.max(1L, maxMs);
        long delay = Math.min(base, cap);
        int exponent = Math.max(0, attempt - 1);
        for (int i = 0; i < exponent && delay < cap; i++) {
            delay = delay > cap / 2 ? cap : delay * 2;
        }
        return Math.min(delay, cap);
    }

    public static boolean exhausted(int attempt, int maxAttempts) {
        return attempt >= Math.max(1, maxAttempts);
    }
}
