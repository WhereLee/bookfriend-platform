package com.bookfriend.foundation.mockpay.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CallbackRetryPolicyTest {

    @Test
    void defaultBackoffDoublesAndCapsAtThirtySeconds() {
        long base = 1000L;
        long max = 30000L;
        assertThat(CallbackRetryPolicy.retryDelayMillis(1, base, max)).isEqualTo(1000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(2, base, max)).isEqualTo(2000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(3, base, max)).isEqualTo(4000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(4, base, max)).isEqualTo(8000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(5, base, max)).isEqualTo(16000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(6, base, max)).isEqualTo(30000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(10, base, max)).isEqualTo(30000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(60, base, max)).isEqualTo(30000L);
    }

    @Test
    void customBackoffAndCapAreRespected() {
        assertThat(CallbackRetryPolicy.retryDelayMillis(1, 100L, 250L)).isEqualTo(100L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(2, 100L, 250L)).isEqualTo(200L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(3, 100L, 250L)).isEqualTo(250L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(4, 100L, 250L)).isEqualTo(250L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(1, 5000L, 1000L)).isEqualTo(1000L);
    }

    @Test
    void nonPositiveAttemptBehavesLikeFirstAttempt() {
        assertThat(CallbackRetryPolicy.retryDelayMillis(0, 1000L, 30000L)).isEqualTo(1000L);
        assertThat(CallbackRetryPolicy.retryDelayMillis(-3, 1000L, 30000L)).isEqualTo(1000L);
    }

    @Test
    void exhaustionOccursAtMaxAttempts() {
        assertThat(CallbackRetryPolicy.exhausted(5, 6)).isFalse();
        assertThat(CallbackRetryPolicy.exhausted(6, 6)).isTrue();
        assertThat(CallbackRetryPolicy.exhausted(7, 6)).isTrue();
        assertThat(CallbackRetryPolicy.exhausted(1, 1)).isTrue();
        assertThat(CallbackRetryPolicy.exhausted(1, 0)).isTrue();
    }
}
