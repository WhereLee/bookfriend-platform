package com.bookfriend.foundation.catalog.domain;

import java.time.LocalDateTime;

public record Product(
        long id,
        String sku,
        String name,
        ProductKind kind,
        long tokenAmount,
        long priceCents,
        ProductStatus status,
        int version,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
