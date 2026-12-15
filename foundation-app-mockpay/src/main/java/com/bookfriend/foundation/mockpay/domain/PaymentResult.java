package com.bookfriend.foundation.mockpay.domain;

import java.util.Locale;

public enum PaymentResult {
    SUCCESS,
    FAILED;

    public static PaymentResult parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("result 不能为空，必须为 SUCCESS 或 FAILED");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (PaymentResult value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("result 必须为 SUCCESS 或 FAILED");
    }
}
