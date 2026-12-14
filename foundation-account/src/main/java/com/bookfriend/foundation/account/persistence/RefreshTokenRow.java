package com.bookfriend.foundation.account.persistence;

import java.time.LocalDateTime;

public record RefreshTokenRow(
        String id,
        long userId,
        String familyId,
        String tokenHash,
        LocalDateTime expiresAt,
        LocalDateTime revokedAt,
        String replacedBy,
        String uaHash,
        String ipHash,
        LocalDateTime createdAt) {
}
