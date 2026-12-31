package com.bookfriend.gateway.common.time;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Business-day calendar shared by reconciliation, billing and notification dedupe. The business
 * timezone defaults to {@code Asia/Shanghai} (decision 2026-12-30) and is configurable through
 * {@code bf.gateway.business-zone}; storage and JSON timestamps stay UTC instants.
 */
@Component
public class BusinessCalendar {

    private final ZoneId zone;

    public BusinessCalendar(@Value("${bf.gateway.business-zone:Asia/Shanghai}") String zoneId) {
        this.zone = ZoneId.of(zoneId);
    }

    public ZoneId zone() {
        return zone;
    }

    /** Offset of the business timezone at {@code instant}, in minutes east of UTC. */
    public int offsetMinutesAt(Instant instant) {
        return zone.getRules().getOffset(instant).getTotalSeconds() / 60;
    }

    public LocalDate bizDate(Instant instant) {
        return LocalDate.ofInstant(instant, zone);
    }

    public Instant startOfDay(LocalDate bizDate) {
        return bizDate.atStartOfDay(zone).toInstant();
    }

    public Instant endOfDay(LocalDate bizDate) {
        return bizDate.plusDays(1).atStartOfDay(zone).toInstant();
    }
}
