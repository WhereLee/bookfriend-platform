package com.bookfriend.foundation.order.domain;

import java.util.List;

public record OrderPage(List<Order> items, int page, int size, long total) {

    public int totalPages() {
        return total == 0 ? 0 : (int) ((total + size - 1) / size);
    }

    public boolean hasNext() {
        return (long) (page + 1) * size < total;
    }
}
