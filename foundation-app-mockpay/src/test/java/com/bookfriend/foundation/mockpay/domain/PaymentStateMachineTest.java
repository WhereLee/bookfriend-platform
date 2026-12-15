package com.bookfriend.foundation.mockpay.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PaymentStateMachineTest {

    @Test
    void initiatedAcceptsBothOutcomes() {
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.INITIATED, PaymentResult.SUCCESS))
                .isEqualTo(PaymentStateMachine.Decision.PAY);
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.INITIATED, PaymentResult.FAILED))
                .isEqualTo(PaymentStateMachine.Decision.FAIL);
    }

    @Test
    void paidIsIdempotentOnSuccessAndRejectsFailure() {
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.PAID, PaymentResult.SUCCESS))
                .isEqualTo(PaymentStateMachine.Decision.IDEMPOTENT);
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.PAID, PaymentResult.FAILED))
                .isEqualTo(PaymentStateMachine.Decision.CONFLICT);
    }

    @Test
    void failedAndExpiredAllowLateSuccessAndIgnoreLateFailure() {
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.FAILED, PaymentResult.SUCCESS))
                .isEqualTo(PaymentStateMachine.Decision.LATE_PAY);
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.FAILED, PaymentResult.FAILED))
                .isEqualTo(PaymentStateMachine.Decision.IDEMPOTENT);
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.EXPIRED, PaymentResult.SUCCESS))
                .isEqualTo(PaymentStateMachine.Decision.LATE_PAY);
        assertThat(PaymentStateMachine.decide(ChannelPaymentStatus.EXPIRED, PaymentResult.FAILED))
                .isEqualTo(PaymentStateMachine.Decision.IDEMPOTENT);
    }

    @Test
    void rejectsNullArguments() {
        assertThatThrownBy(() -> PaymentStateMachine.decide(null, PaymentResult.SUCCESS))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentStateMachine.decide(ChannelPaymentStatus.PAID, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesOnlyContractResultValues() {
        assertThat(PaymentResult.parse("SUCCESS")).isEqualTo(PaymentResult.SUCCESS);
        assertThat(PaymentResult.parse(" success ")).isEqualTo(PaymentResult.SUCCESS);
        assertThat(PaymentResult.parse("FAILED")).isEqualTo(PaymentResult.FAILED);
        assertThatThrownBy(() -> PaymentResult.parse(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("result");
        assertThatThrownBy(() -> PaymentResult.parse(" "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentResult.parse("PAID"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SUCCESS");
    }
}
