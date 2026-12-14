package com.bookfriend.foundation.account.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.account.persistence.RefreshTokenMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class RefreshTokenServiceTest {

    @Test
    void purgeExpiredDeletesInBatchesUntilUnderBatchSize() {
        RefreshTokenMapper mapper = mock(RefreshTokenMapper.class);
        RefreshTokenService service = new RefreshTokenService(mapper,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        LocalDateTime now = LocalDateTime.of(2026, 1, 1, 0, 0);
        when(mapper.deleteExpired(now, 500)).thenReturn(500, 120);

        int purged = service.purgeExpired(now);

        assertEquals(620, purged);
        verify(mapper, times(2)).deleteExpired(now, 500);
    }

    @Test
    void purgeExpiredIsBoundedPerRun() {
        RefreshTokenMapper mapper = mock(RefreshTokenMapper.class);
        RefreshTokenService service = new RefreshTokenService(mapper,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        LocalDateTime now = LocalDateTime.of(2026, 1, 1, 0, 0);
        when(mapper.deleteExpired(any(), anyInt())).thenAnswer(invocation -> 500);

        int purged = service.purgeExpired(now);

        assertEquals(10_000, purged);
        verify(mapper, times(20)).deleteExpired(now, 500);
    }
}
