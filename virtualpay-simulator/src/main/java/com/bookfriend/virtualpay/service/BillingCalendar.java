package com.bookfriend.virtualpay.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Channel business-day calendar for daily bills. Defaults to {@code Asia/Shanghai} to match the
 * merchant gateway business timezone ({@code bf.virtualpay.business-zone}).
 */
@Component
public class BillingCalendar {

    private final ZoneId zone;

    public BillingCalendar(@Value("${bf.virtualpay.business-zone:Asia/Shanghai}") String zoneId) {
        this.zone = ZoneId.of(zoneId);
    }

    public LocalDate bizDate(Instant instant) {
        return LocalDate.ofInstant(instant, zone);
    }

    public Instant startOfDay(LocalDate billDate) {
        return billDate.atStartOfDay(zone).toInstant();
    }

    public Instant endOfDay(LocalDate billDate) {
        return billDate.plusDays(1).atStartOfDay(zone).toInstant();
    }
}
