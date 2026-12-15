package com.bookfriend.foundation.common.idempotency;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class LegacyHashPolicyTest {

    @Test
    void allowsNullHashOnlyBeforeConfiguredCutoff() {
        LegacyHashPolicy policy = new LegacyHashPolicy("2026-02-01T00:00:00");
        assertTrue(policy.allowsNullHash(LocalDateTime.of(2026, 1, 31, 23, 59, 59)));
        assertFalse(policy.allowsNullHash(LocalDateTime.of(2026, 2, 1, 0, 0)));
        assertFalse(policy.allowsNullHash(LocalDateTime.of(2026, 2, 1, 0, 0, 1)));
    }

    @Test
    void blankCutoffFailsClosedAndInvalidValueFailsFast() {
        assertFalse(new LegacyHashPolicy("").allowsNullHash(LocalDateTime.MIN));
        assertThrows(IllegalStateException.class, () -> new LegacyHashPolicy("not-a-date"));
    }
}
