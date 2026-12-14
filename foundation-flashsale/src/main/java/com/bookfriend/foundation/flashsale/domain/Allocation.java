package com.bookfriend.foundation.flashsale.domain;

public record Allocation(long id, long activityId, long userId, long orderId, String status) {
}
