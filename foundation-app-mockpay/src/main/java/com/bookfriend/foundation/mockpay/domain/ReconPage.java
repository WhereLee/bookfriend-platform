package com.bookfriend.foundation.mockpay.domain;

import java.util.List;

public record ReconPage<T>(List<T> items, Long nextAfterId) {
}
