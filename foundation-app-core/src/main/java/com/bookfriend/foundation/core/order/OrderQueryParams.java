package com.bookfriend.foundation.core.order;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;

final class OrderQueryParams {

    private OrderQueryParams() {
    }

    static LocalDateTime parseTime(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim());
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException(field + " 需为 ISO-8601 本地时间");
        }
    }
}
