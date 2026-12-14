package com.bookfriend.foundation.catalog.domain;

import java.time.LocalDateTime;

public record Book(
        long id,
        long ownerUserId,
        String title,
        String source,
        long uploadId,
        BookStatus status,
        String parserJobId,
        String fingerprint,
        LocalDateTime createdAt) {
}
