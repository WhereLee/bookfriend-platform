package com.bookfriend.foundation.quota.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class UsageAttributionTest {

    @Test
    void optionalSourceDefaultsToUnknownAndNormalizesAllowedSources() {
        assertEquals("UNKNOWN", UsageAttribution.optionalSource(null));
        assertEquals("PYTHON", UsageAttribution.optionalSource(" python "));
        assertEquals("ADMIN", UsageAttribution.optionalSource("Admin"));
        assertEquals("SYSTEM", UsageAttribution.optionalSource("system"));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalSource(""));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalSource("  "));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalSource("ROBOT"));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalSource("UNKNOWN"));
    }

    @Test
    void requiredSourceRejectsMissingAndInvalidValues() {
        assertEquals("PYTHON", UsageAttribution.requiredSource("PYTHON"));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.requiredSource(null));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.requiredSource(" "));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.requiredSource("other"));
    }

    @Test
    void requestIdIsTrimmedAndBounded() {
        assertNull(UsageAttribution.optionalRequestId(null));
        assertEquals("turn-1:usage", UsageAttribution.optionalRequestId(" turn-1:usage "));
        assertEquals("a".repeat(128), UsageAttribution.requiredRequestId("a".repeat(128)));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.requiredRequestId("a".repeat(129)));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.requiredRequestId(""));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.requiredRequestId("   "));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalRequestId(""));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalRequestId("   "));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalRequestId("a".repeat(129)));
    }

    @Test
    void reasonIsOptionalAndBounded() {
        assertNull(UsageAttribution.optionalReason(null));
        assertNull(UsageAttribution.optionalReason("  "));
        assertEquals("cancelled_without_usage",
                UsageAttribution.optionalReason(" cancelled_without_usage "));
        assertEquals("r".repeat(256), UsageAttribution.optionalReason("r".repeat(256)));
        assertThrows(QuotaExceptions.QuotaValidationException.class,
                () -> UsageAttribution.optionalReason("r".repeat(257)));
    }
}
