package com.bookfriend.foundation.catalog.domain;

import java.time.LocalDateTime;

public record Upload(
        long id,
        long ownerUserId,
        String originalName,
        String sha256,
        long sizeBytes,
        String storageKey,
        UploadStatus status,
        LocalDateTime createdAt) {
}
