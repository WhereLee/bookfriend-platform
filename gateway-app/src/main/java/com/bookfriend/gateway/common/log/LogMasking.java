package com.bookfriend.gateway.common.log;

/** Log-safe masking helpers for personal data (never log raw emails or credentials). */
public final class LogMasking {

    private LogMasking() {}

    /** Masks an email like {@code reader@example.com} to {@code r***@example.com}. */
    public static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return "";
        }
        int at = email.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        return email.charAt(0) + "***" + email.substring(at);
    }
}
