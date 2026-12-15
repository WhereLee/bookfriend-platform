package com.bookfriend.foundation.mockpay.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.RefundResult;
import com.bookfriend.foundation.mockpay.service.MockPayTestControl;
import com.bookfriend.foundation.mockpay.web.dto.TestControlState;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class TestControlControllerTest {

    private MockPayTestControl control;
    private TestControlController controller;

    @BeforeEach
    void setUp() {
        ChannelProperties properties = new ChannelProperties();
        control = new MockPayTestControl(properties);
        controller = new TestControlController(control);
    }

    @Test
    void getReturnsCurrentSnapshot() {
        TestControlState state = controller.get();
        assertThat(state.callbackDelayMillis()).isZero();
        assertThat(state.duplicateCallbacks()).isZero();
        assertThat(state.failCallbackAttempts()).isZero();
        assertThat(state.autoCompleteRefunds()).isTrue();
        assertThat(state.refundCompletionDelayMillis()).isEqualTo(1000);
        assertThat(state.nextRefundOutcome()).isNull();
        assertThat(state.deliveryEnabled()).isTrue();
    }

    @Test
    void partialUpdateKeepsUnspecifiedValues() {
        control.setDuplicateCallbacks(2);
        TestControlState first = controller.update(Map.of("callbackDelayMillis", 300));
        assertThat(first.callbackDelayMillis()).isEqualTo(300);
        assertThat(first.duplicateCallbacks()).isEqualTo(2);
        assertThat(first.autoCompleteRefunds()).isTrue();

        TestControlState second = controller.update(Map.of("deliveryEnabled", false));
        assertThat(second.callbackDelayMillis()).isEqualTo(300);
        assertThat(second.deliveryEnabled()).isFalse();
    }

    @Test
    void updateAllFields() {
        TestControlState state = controller.update(Map.of(
                "callbackDelayMillis", 1500,
                "duplicateCallbacks", 2,
                "failCallbackAttempts", 3,
                "autoCompleteRefunds", false,
                "refundCompletionDelayMillis", 40,
                "nextRefundOutcome", "FAILED",
                "deliveryEnabled", false));
        assertThat(state.callbackDelayMillis()).isEqualTo(1500);
        assertThat(state.duplicateCallbacks()).isEqualTo(2);
        assertThat(state.failCallbackAttempts()).isEqualTo(3);
        assertThat(state.autoCompleteRefunds()).isFalse();
        assertThat(state.refundCompletionDelayMillis()).isEqualTo(40);
        assertThat(state.nextRefundOutcome()).isEqualTo("FAILED");
        assertThat(state.deliveryEnabled()).isFalse();
    }

    @Test
    void explicitNullClearsNextRefundOutcome() {
        control.setNextRefundOutcome(RefundResult.FAILED);
        Map<String, Object> body = new HashMap<>();
        body.put("nextRefundOutcome", null);
        TestControlState state = controller.update(body);
        assertThat(state.nextRefundOutcome()).isNull();
        assertThat(control.nextRefundOutcome()).isNull();
    }

    @Test
    void absentOrUnknownFieldsDoNotChangeState() {
        control.setCallbackDelayMillis(77);
        assertThat(controller.update(null).callbackDelayMillis()).isEqualTo(77);
        assertThat(controller.update(Map.of()).callbackDelayMillis()).isEqualTo(77);
        assertThat(controller.update(Map.of("unknown", "value")).callbackDelayMillis())
                .isEqualTo(77);
    }

    @Test
    void acceptsLongNumbersWithinRange() {
        TestControlState state = controller.update(Map.of("callbackDelayMillis", 100L));
        assertThat(state.callbackDelayMillis()).isEqualTo(100);
    }

    @Test
    void rejectsInvalidTypesAndValues() {
        assertValidation(() -> controller.update(Map.of("callbackDelayMillis", -1)));
        assertValidation(() -> controller.update(Map.of("callbackDelayMillis", "100")));
        assertValidation(() -> controller.update(Map.of("callbackDelayMillis", 1.5)));
        assertValidation(() -> controller.update(Map.of("callbackDelayMillis", 3_000_000_000L)));
        Map<String, Object> nullValue = new HashMap<>();
        nullValue.put("duplicateCallbacks", null);
        assertValidation(() -> controller.update(nullValue));
        assertValidation(() -> controller.update(Map.of("autoCompleteRefunds", "true")));
        assertValidation(() -> controller.update(Map.of("deliveryEnabled", 1)));
        assertValidation(() -> controller.update(Map.of("nextRefundOutcome", "SUCCESS")));
        assertValidation(() -> controller.update(Map.of("nextRefundOutcome", 1)));
    }

    private static void assertValidation(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ChannelApiException.class)
                .satisfies(error -> {
                    ChannelApiException api = (ChannelApiException) error;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("VALIDATION_FAILED");
                });
    }
}
