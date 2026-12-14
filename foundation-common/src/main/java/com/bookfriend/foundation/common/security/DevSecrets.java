package com.bookfriend.foundation.common.security;

import java.util.Locale;
import java.util.Set;







public final class DevSecrets {


    public static final String DEV_ONLY_PREFIX = "dev-only";

    private static final Set<String> PUBLIC_PLACEHOLDERS = Set.of("dev-secret", "change-me");

    private DevSecrets() {
    }







    public static boolean isPlaceholder(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty()
                || PUBLIC_PLACEHOLDERS.contains(normalized)
                || normalized.startsWith(DEV_ONLY_PREFIX);
    }
}
