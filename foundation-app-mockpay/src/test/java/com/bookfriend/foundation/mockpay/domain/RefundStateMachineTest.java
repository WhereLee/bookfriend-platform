package com.bookfriend.foundation.mockpay.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RefundStateMachineTest {

    @Test
    void processingAcceptsBothOutcomes() {
        assertThat(RefundStateMachine.decide(ChannelRefundStatus.PROCESSING, RefundResult.SUCCEEDED))
                .isEqualTo(RefundStateMachine.Decision.SUCCEED);
        assertThat(RefundStateMachine.decide(ChannelRefundStatus.PROCESSING, RefundResult.FAILED))
                .isEqualTo(RefundStateMachine.Decision.FAIL);
    }

    @Test
    void terminalStatesAreIdempotentOnlyForSameOutcome() {
        assertThat(RefundStateMachine.decide(ChannelRefundStatus.SUCCEEDED, RefundResult.SUCCEEDED))
                .isEqualTo(RefundStateMachine.Decision.IDEMPOTENT);
        assertThat(RefundStateMachine.decide(ChannelRefundStatus.SUCCEEDED, RefundResult.FAILED))
                .isEqualTo(RefundStateMachine.Decision.CONFLICT);
        assertThat(RefundStateMachine.decide(ChannelRefundStatus.FAILED, RefundResult.FAILED))
                .isEqualTo(RefundStateMachine.Decision.IDEMPOTENT);
        assertThat(RefundStateMachine.decide(ChannelRefundStatus.FAILED, RefundResult.SUCCEEDED))
                .isEqualTo(RefundStateMachine.Decision.CONFLICT);
    }

    @Test
    void rejectsNullArguments() {
        assertThatThrownBy(() -> RefundStateMachine.decide(null, RefundResult.SUCCEEDED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RefundStateMachine.decide(ChannelRefundStatus.PROCESSING, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesOnlyContractResultValues() {
        assertThat(RefundResult.parse("SUCCEEDED")).isEqualTo(RefundResult.SUCCEEDED);
        assertThat(RefundResult.parse(" failed ")).isEqualTo(RefundResult.FAILED);
        assertThatThrownBy(() -> RefundResult.parse(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("result");
        assertThatThrownBy(() -> RefundResult.parse("SUCCESS"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SUCCEEDED");
    }
}
