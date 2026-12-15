package com.bookfriend.foundation.quota.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.quota.domain.UsageSummary;
import com.bookfriend.foundation.quota.persistence.QuotaMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuotaQueryServiceTest {

    @Test
    void searchNormalizesStatusAndReturnsSummary() {
        QuotaMapper mapper = mock(QuotaMapper.class);
        LocalDateTime from = LocalDateTime.of(2026, 1, 1, 0, 0);
        LocalDateTime to = LocalDateTime.of(2026, 1, 2, 0, 0);
        when(mapper.countReservations(7L, "SETTLED", from, to)).thenReturn(2L);
        when(mapper.searchReservations(7L, "SETTLED", from, to, 20, 0)).thenReturn(List.of());
        when(mapper.summarizeReservations(eq(7L), eq("SETTLED"), any(), any()))
                .thenReturn(new UsageSummary(2, 100, 40, 0));
        QuotaQueryService service = new QuotaQueryService(mapper);
        QuotaQueryService.UsageResult result = service.search(7L, " settled ", from, to, 0, 20);
        assertEquals(2, result.page().total());
        assertEquals(40, result.summary().totalActualCredits());
    }

    @Test
    void searchRejectsInvalidStatusPaginationAndRange() {
        QuotaQueryService service = new QuotaQueryService(mock(QuotaMapper.class));
        assertThrows(IllegalArgumentException.class, () -> service.search(1L, "BOGUS", null, null, 0, 20));
        assertThrows(IllegalArgumentException.class, () -> service.search(1L, null, null, null, -1, 20));
        assertThrows(IllegalArgumentException.class, () -> service.search(1L, null, null, null, 0, 101));
        LocalDateTime now = LocalDateTime.now();
        assertThrows(IllegalArgumentException.class,
                () -> service.search(1L, null, now, now.minusDays(1), 0, 20));
    }
}
