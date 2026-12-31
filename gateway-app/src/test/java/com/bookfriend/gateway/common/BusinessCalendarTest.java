package com.bookfriend.gateway.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.common.time.BusinessCalendar;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class BusinessCalendarTest {

    @Test
    void defaultBusinessZoneIsAsiaShanghaiAndBoundariesUseIt() {
        BusinessCalendar calendar = new BusinessCalendar("Asia/Shanghai");
        assertThat(calendar.zone().getId()).isEqualTo("Asia/Shanghai");

        // 2026-12-30T16:00:00Z is exactly 2026-12-31T00:00:00+08:00.
        Instant boundary = Instant.parse("2026-12-30T16:00:00Z");
        assertThat(calendar.bizDate(boundary)).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(calendar.bizDate(boundary.minusMillis(1))).isEqualTo(LocalDate.of(2026, 12, 30));
        assertThat(calendar.startOfDay(LocalDate.of(2026, 12, 31))).isEqualTo(boundary);
        assertThat(calendar.endOfDay(LocalDate.of(2026, 12, 31))).isEqualTo(Instant.parse("2026-12-31T16:00:00Z"));
    }

    @Test
    void zoneIsConfigurableAndInvalidZoneFailsFast() {
        BusinessCalendar utc = new BusinessCalendar("UTC");
        assertThat(utc.bizDate(Instant.parse("2026-12-30T23:59:59Z"))).isEqualTo(LocalDate.of(2026, 12, 30));
        assertThat(utc.startOfDay(LocalDate.of(2026, 12, 30))).isEqualTo(Instant.parse("2026-12-30T00:00:00Z"));

        assertThatThrownBy(() -> new BusinessCalendar("Not/AZone")).isInstanceOf(DateTimeException.class);
    }
}
