package com.bookfriend.virtualpay;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.virtualpay.service.FailureInjection;
import com.bookfriend.virtualpay.web.SimControlController;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** PAY-13: failure-injection switches behind the test-only /vp/sim control endpoint. */
class SimControlControllerTest {

    @Test
    void togglesFailureSwitchesAndReportsState() {
        FailureInjection injection = new FailureInjection();
        SimControlController controller = new SimControlController(injection);

        assertThat(controller.state()).containsEntry("refundFail", false).containsEntry("debitFail", false);

        controller.update(Map.of("refundFail", true));
        assertThat(injection.refundFail()).isTrue();
        assertThat(injection.debitFail()).isFalse();

        controller.update(Map.of("debitFail", true, "refundFail", false));
        assertThat(injection.refundFail()).isFalse();
        assertThat(injection.debitFail()).isTrue();
        assertThat(controller.state()).containsEntry("debitFail", true).containsEntry("refundFail", false);
    }
}
