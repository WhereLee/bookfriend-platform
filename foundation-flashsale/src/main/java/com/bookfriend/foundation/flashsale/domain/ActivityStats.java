package com.bookfriend.foundation.flashsale.domain;

public record ActivityStats(Activity activity, int remaining, String effectiveStatus,
                            int progressBp, long activeOrders, long releasedCount,
                            long timeoutReleasedCount) {
}
