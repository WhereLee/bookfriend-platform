package com.bookfriend.gateway.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.common.money.Micros;
import org.junit.jupiter.api.Test;

class MicrosTest {

    @Test
    void rejectsNegativeAmounts() {
        assertThatThrownBy(() -> Micros.of(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void zeroFactoryReturnsCanonicalInstance() {
        assertThat(Micros.of(0)).isSameAs(Micros.ZERO);
        assertThat(Micros.of(0).isZero()).isTrue();
        assertThat(Micros.of(0).isPositive()).isFalse();
    }

    @Test
    void arithmeticIsExactAndOverflowChecked() {
        Micros five = Micros.of(5);
        Micros three = Micros.of(3);

        assertThat(five.plus(three)).isEqualTo(Micros.of(8));
        assertThat(five.minus(three)).isEqualTo(Micros.of(2));
        assertThat(five.min(Micros.of(4))).isEqualTo(Micros.of(4));
        assertThat(five.compareTo(three)).isPositive();
        assertThat(Micros.of(1_000_000).amount()).isEqualTo(1_000_000L);
        assertThatThrownBy(() -> five.minus(Micros.of(6))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Micros.of(Long.MAX_VALUE).plus(Micros.of(1))).isInstanceOf(ArithmeticException.class);
    }
}
