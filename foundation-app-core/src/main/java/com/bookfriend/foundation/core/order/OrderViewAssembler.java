package com.bookfriend.foundation.core.order;

import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import org.springframework.stereotype.Component;

@Component
public class OrderViewAssembler {

    private final OrderService orders;
    private final PaymentMapper payments;
    private final RefundMapper refunds;

    public OrderViewAssembler(OrderService orders, PaymentMapper payments, RefundMapper refunds) {
        this.orders = orders;
        this.payments = payments;
        this.refunds = refunds;
    }

    public OrderViews.Detail detail(Order order) {
        OrderItem item = orders.item(order.id());
        return OrderViews.detail(order, item, payments.listByOrder(order.id()),
                refunds.listByOrder(order.id()));
    }
}
