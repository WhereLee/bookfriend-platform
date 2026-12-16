package com.bookfriend.foundation.quota.service;

import java.util.Locale;
import java.util.Set;

public final class UsageAttribution {

    public static final String UNKNOWN = "UNKNOWN";
    public static final int MAX_REQUEST_ID_LENGTH = 128;
    public static final int MAX_REASON_LENGTH = 256;

    private static final Set<String> SOURCES = Set.of("PYTHON", "ADMIN", "SYSTEM");

    private UsageAttribution() {
    }

    public static String optionalSource(String raw) {
        if (raw == null) {
            return UNKNOWN;
        }
        return requireValidSource(raw);
    }

    public static String requiredSource(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new QuotaExceptions.QuotaValidationException("缺少 source");
        }
        return requireValidSource(raw);
    }

    public static String optionalRequestId(String raw) {
        if (raw == null) {
            return null;
        }
        return requireValidRequestId(raw);
    }

    public static String requiredRequestId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new QuotaExceptions.QuotaValidationException("缺少 source_request_id");
        }
        return requireValidRequestId(raw);
    }

    public static String optionalReason(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_REASON_LENGTH) {
            throw new QuotaExceptions.QuotaValidationException("reason 不能超过 256 字符");
        }
        return trimmed;
    }

    private static String requireValidSource(String raw) {
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!SOURCES.contains(normalized)) {
            throw new QuotaExceptions.QuotaValidationException("source 仅支持 PYTHON/ADMIN/SYSTEM");
        }
        return normalized;
    }

    private static String requireValidRequestId(String raw) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_REQUEST_ID_LENGTH) {
            throw new QuotaExceptions.QuotaValidationException(
                    "source_request_id 长度需在 1-128 之间");
        }
        return trimmed;
    }
}
