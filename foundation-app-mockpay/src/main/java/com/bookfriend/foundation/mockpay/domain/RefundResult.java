package com.bookfriend.foundation.mockpay.domain;

import java.util.Locale;

public enum RefundResult {
    SUCCEEDED,
    FAILED;

    public static RefundResult parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("result 不能为空，必须为 SUCCEEDED 或 FAILED");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (RefundResult value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("result 必须为 SUCCEEDED 或 FAILED");
    }
}
