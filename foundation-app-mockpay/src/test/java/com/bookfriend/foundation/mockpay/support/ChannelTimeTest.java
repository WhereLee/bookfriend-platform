package com.bookfriend.foundation.mockpay.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class ChannelTimeTest {

    @Test
    void nowUsesInjectedClockAndTruncatesToMillis() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T05:30:00.123987Z"), ZoneOffset.UTC);
        assertThat(ChannelTime.now(clock))
                .isEqualTo(LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000));
    }

    @Test
    void epochMillisConvertUsingUtcWallTime() {
        long millis = Instant.parse("2026-12-16T05:30:00.123Z").toEpochMilli();
        LocalDateTime local = ChannelTime.fromEpochMillis(millis);
        assertThat(local).isEqualTo(LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000));
        assertThat(ChannelTime.toEpochMillis(local)).isEqualTo(millis);
        assertThat(ChannelTime.utcMillis(local)).isEqualTo("2026-12-16T05:30:00.123Z");
    }

    @Test
    void utcMillisAlwaysWritesThreeFractionDigits() {
        assertThat(ChannelTime.utcMillis(LocalDateTime.of(2026, 1, 1, 0, 0, 0)))
                .isEqualTo("2026-01-01T00:00:00.000Z");
        assertThat(ChannelTime.utcMillis(LocalDateTime.of(2026, 12, 16, 23, 59, 59, 5_000_000)))
                .isEqualTo("2026-12-16T23:59:59.005Z");
    }
}
