package com.bookfriend.foundation.account.domain;

import java.time.LocalDateTime;

public record User(
        long id,
        String username,
        String passwordHash,
        String displayName,
        Role role,
        UserStatus status,
        boolean mustChangePassword,
        LocalDateTime lastLoginAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        int tokenVersion) {
}
