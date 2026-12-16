package com.bookfriend.foundation.order.service;

import java.time.LocalDateTime;

public interface OrderPaymentPort {

    boolean hasInFlightPayment(long orderId);

    int closeActivePayments(long orderId, String reason, LocalDateTime now);
}
