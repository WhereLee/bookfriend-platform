package com.bookfriend.gateway.auth.model;

/** Response of {@code POST /api/auth/device/start} (field names follow the Phase 1 client contract). */
public record DeviceStartResult(
        String deviceCode, String userCode, String verificationUri, int intervalS, long expiresInS) {}
