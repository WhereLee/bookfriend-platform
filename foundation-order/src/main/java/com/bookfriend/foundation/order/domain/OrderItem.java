package com.bookfriend.foundation.order.domain;

public record OrderItem(long id, long orderId, long productId, String sku, String name,
                        long tokenAmount, int quantity, long unitPriceCents) {
}
