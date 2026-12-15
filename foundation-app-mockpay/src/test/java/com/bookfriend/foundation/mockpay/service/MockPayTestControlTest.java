package com.bookfriend.foundation.mockpay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.RefundResult;
import com.bookfriend.foundation.mockpay.web.dto.TestControlState;
import org.junit.jupiter.api.Test;

class MockPayTestControlTest {

    private static ChannelProperties properties(boolean autoComplete, long completionDelayMs) {
        ChannelProperties properties = new ChannelProperties();
        properties.getRefund().setAutoComplete(autoComplete);
        properties.getRefund().setCompletionDelayMs(completionDelayMs);
        return properties;
    }

    @Test
    void defaultsFollowProperties() {
        MockPayTestControl control = new MockPayTestControl(properties(false, 250));
        TestControlState state = control.snapshot();
        assertThat(state.callbackDelayMillis()).isZero();
        assertThat(state.duplicateCallbacks()).isZero();
        assertThat(state.failCallbackAttempts()).isZero();
        assertThat(state.autoCompleteRefunds()).isFalse();
        assertThat(state.refundCompletionDelayMillis()).isEqualTo(250);
        assertThat(state.nextRefundOutcome()).isNull();
        assertThat(state.deliveryEnabled()).isTrue();

        MockPayTestControl defaults = new MockPayTestControl(properties(true, 1000));
        assertThat(defaults.isAutoCompleteRefunds()).isTrue();
        assertThat(defaults.refundCompletionDelayMillis()).isEqualTo(1000);
    }

    @Test
    void updatesAndSnapshotReflectCurrentSwitches() {
        MockPayTestControl control = new MockPayTestControl(properties(true, 1000));
        control.setCallbackDelayMillis(500);
        control.setDuplicateCallbacks(2);
        control.setFailCallbackAttempts(3);
        control.setAutoCompleteRefunds(false);
        control.setRefundCompletionDelayMillis(50);
        control.setNextRefundOutcome(RefundResult.FAILED);
        control.setDeliveryEnabled(false);

        TestControlState state = control.snapshot();
        assertThat(state.callbackDelayMillis()).isEqualTo(500);
        assertThat(state.duplicateCallbacks()).isEqualTo(2);
        assertThat(state.failCallbackAttempts()).isEqualTo(3);
        assertThat(state.autoCompleteRefunds()).isFalse();
        assertThat(state.refundCompletionDelayMillis()).isEqualTo(50);
        assertThat(state.nextRefundOutcome()).isEqualTo("FAILED");
        assertThat(state.deliveryEnabled()).isFalse();
    }

    @Test
    void forcedFailuresAreConsumedOneAtATime() {
        MockPayTestControl control = new MockPayTestControl(properties(true, 1000));
        control.setFailCallbackAttempts(2);
        assertThat(control.takeForcedFailure()).isTrue();
        assertThat(control.takeForcedFailure()).isTrue();
        assertThat(control.takeForcedFailure()).isFalse();
        assertThat(control.failCallbackAttempts()).isZero();
        control.setFailCallbackAttempts(1);
        assertThat(control.takeForcedFailure()).isTrue();
        assertThat(control.takeForcedFailure()).isFalse();
    }

    @Test
    void nextRefundOutcomeIsClaimedOnce() {
        MockPayTestControl control = new MockPayTestControl(properties(true, 1000));
        control.setNextRefundOutcome(RefundResult.FAILED);
        assertThat(control.claimNextRefundOutcome()).isEqualTo(RefundResult.FAILED);
        assertThat(control.claimNextRefundOutcome()).isNull();
        assertThat(control.nextRefundOutcome()).isNull();
        assertThat(control.snapshot().nextRefundOutcome()).isNull();
    }

    @Test
    void boundOutcomesAreTakenOnce() {
        MockPayTestControl control = new MockPayTestControl(properties(true, 1000));
        control.bindRefundOutcome("MREF-1", RefundResult.FAILED);
        assertThat(control.takeBoundRefundOutcome("MREF-1")).isEqualTo(RefundResult.FAILED);
        assertThat(control.takeBoundRefundOutcome("MREF-1")).isNull();
        control.bindRefundOutcome(null, RefundResult.FAILED);
        assertThat(control.takeBoundRefundOutcome(null)).isNull();
    }

    @Test
    void rejectsNegativeValues() {
        MockPayTestControl control = new MockPayTestControl(properties(true, 1000));
        assertThatThrownBy(() -> control.setCallbackDelayMillis(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("callbackDelayMillis");
        assertThatThrownBy(() -> control.setDuplicateCallbacks(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicateCallbacks");
        assertThatThrownBy(() -> control.setFailCallbackAttempts(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("failCallbackAttempts");
        assertThatThrownBy(() -> control.setRefundCompletionDelayMillis(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("refundCompletionDelayMillis");
    }
}
