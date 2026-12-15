package com.bookfriend.foundation.quota.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.quota.domain.PricingRuleAdmin;
import com.bookfriend.foundation.quota.persistence.PricingMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class PricingAdminServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    @Test
    void createValidatesAndEvictsPricingCache() {
        PricingMapper mapper = mock(PricingMapper.class);
        PricingCache cache = mock(PricingCache.class);
        PricingRuleAdmin created = new PricingRuleAdmin(9, "mimo", "m1", 1, 2, 2, 0, NOW, true, NOW);
        when(mapper.lastInsertId()).thenReturn(9L);
        when(mapper.findAdminById(9L)).thenReturn(created);
        PricingAdminService service = new PricingAdminService(mapper, cache, CLOCK);

        assertEquals(created, service.create(" mimo ", "m1", 1, 2, 2, 0, NOW, null));
        verify(mapper).insertAdmin(eq("mimo"), eq("m1"), eq(1L), eq(2L), eq(2L), eq(0L),
                eq(NOW), eq(true), eq(NOW));
        verify(cache).evict("mimo", "m1");
    }

    @Test
    void createRejectsInvalidRatesAndMissingFields() {
        PricingMapper mapper = mock(PricingMapper.class);
        PricingCache cache = mock(PricingCache.class);
        PricingAdminService service = new PricingAdminService(mapper, cache, CLOCK);
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> service.create("", "m1", 1, 2, 2, 0, NOW, true));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> service.create("p", "m1", -1, 2, 2, 0, NOW, true));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> service.create("p", "m1", 1, 2, 2, 0, null, true));
        verify(mapper, never()).insertAdmin(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void deactivateRejectsMissingRule() {
        PricingMapper mapper = mock(PricingMapper.class);
        PricingCache cache = mock(PricingCache.class);
        when(mapper.findAdminById(99L)).thenReturn(null);
        PricingAdminService service = new PricingAdminService(mapper, cache, CLOCK);
        assertThrows(QuotaExceptions.PricingRuleNotFoundException.class,
                () -> service.deactivate(99L));
        verify(mapper, never()).deactivate(99L);
    }
}
