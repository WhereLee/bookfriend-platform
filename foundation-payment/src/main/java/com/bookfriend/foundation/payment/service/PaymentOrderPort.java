package com.bookfriend.foundation.payment.service;

import com.bookfriend.foundation.order.service.OrderPaymentPort;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import java.time.LocalDateTime;
import org.springframework.stereotype.Component;

@Component
public class PaymentOrderPort implements OrderPaymentPort {

    private final PaymentMapper payments;

    public PaymentOrderPort(PaymentMapper payments) {
        this.payments = payments;
    }

    @Override
    public boolean hasInFlightPayment(long orderId) {
        Payment active = payments.findActiveByOrderForShare(orderId);
        return active != null && active.status() == PaymentStatus.PAYING;
    }

    @Override
    public int closeActivePayments(long orderId, String reason, LocalDateTime now) {
        return payments.closeActiveForOrder(orderId, reason, now);
    }
}
