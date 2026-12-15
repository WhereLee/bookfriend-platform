package com.bookfriend.foundation.core.order;

import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderPage;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class OrderViews {

    private OrderViews() {
    }

    public static Summary summary(Order order) {
        return new Summary(order.id(), order.orderNo(), order.userId(), order.productId(),
                order.quantity(), order.amountCents(), order.status().name(), order.createdAt(),
                order.paidAt(), order.fulfilledAt(), order.closedAt(), order.refundedAt(),
                order.expiresAt());
    }

    public static Page page(OrderPage page) {
        return new Page(page.items().stream().map(OrderViews::summary).toList(), page.page(),
                page.size(), page.total(), page.totalPages(), page.hasNext());
    }

    public static Detail detail(Order order, OrderItem item, List<Payment> payments,
                                List<Refund> refunds) {
        ItemView itemView = item == null ? null : ItemView.from(item);
        SnapshotView snapshot = item == null ? null
                : new SnapshotView(item.sku(), item.name(), item.tokenAmount());
        List<PaymentView> paymentViews = payments.stream().map(PaymentView::from).toList();
        List<RefundView> refundViews = refunds.stream().map(RefundView::from).toList();
        return new Detail(order.id(), order.orderNo(), order.userId(), order.productId(),
                order.quantity(), order.amountCents(), order.status().name(), order.createdAt(),
                order.paidAt(), order.fulfilledAt(), order.closedAt(), order.refundedAt(),
                order.expiresAt(), itemView, snapshot, paymentViews, refundViews, timeline(order));
    }

    private static List<TimelineEvent> timeline(Order order) {
        List<TimelineEvent> events = new ArrayList<>();
        events.add(new TimelineEvent("CREATED", order.createdAt()));
        if (order.paidAt() != null) {
            events.add(new TimelineEvent("PAID", order.paidAt()));
        }
        if (order.fulfilledAt() != null) {
            events.add(new TimelineEvent("FULFILLED", order.fulfilledAt()));
        }
        if (order.closedAt() != null) {
            events.add(new TimelineEvent("CLOSED", order.closedAt()));
        }
        if (order.refundedAt() != null) {
            events.add(new TimelineEvent("REFUNDED", order.refundedAt()));
        }
        events.sort(Comparator.comparing(TimelineEvent::at));
        return events;
    }

    public record Summary(long id, String orderNo, long userId, long productId, int quantity,
                          long amountCents, String status, LocalDateTime createdAt,
                          LocalDateTime paidAt, LocalDateTime fulfilledAt,
                          LocalDateTime closedAt, LocalDateTime refundedAt,
                          LocalDateTime expiresAt) {
    }

    public record Page(List<Summary> items, int page, int size, long total, int totalPages,
                       boolean hasNext) {
    }

    public record ItemView(long productId, String sku, String name, long tokenAmount,
                           int quantity, long unitPriceCents) {
        static ItemView from(OrderItem item) {
            return new ItemView(item.productId(), item.sku(), item.name(), item.tokenAmount(),
                    item.quantity(), item.unitPriceCents());
        }
    }

    public record SnapshotView(String sku, String name, long tokenAmount) {
    }

    public record PaymentView(long id, String paymentNo, long amountCents, long refundedCents,
                              String channel, String status, String externalTxnId,
                              LocalDateTime succeededAt, String failedReason,
                              LocalDateTime createdAt, String channelPaymentNo,
                              String channelPayUrl, String channelStatus) {
        static PaymentView from(Payment payment) {
            return new PaymentView(payment.id(), payment.paymentNo(), payment.amountCents(),
                    payment.refundedCents(), payment.channel(), payment.status().name(),
                    payment.externalTxnId(), payment.succeededAt(), payment.failedReason(),
                    payment.createdAt(), payment.channelPaymentNo(), payment.channelPayUrl(),
                    payment.channelStatus());
        }
    }

    public record RefundView(long id, String refundNo, long paymentId, long amountCents,
                             String reason, String status, LocalDateTime succeededAt,
                             String failedReason, LocalDateTime createdAt,
                             String channelRefundNo, String channelStatus,
                             LocalDateTime channelCompletedAt, String lastError) {
        static RefundView from(Refund refund) {
            return new RefundView(refund.id(), refund.refundNo(), refund.paymentId(),
                    refund.amountCents(), refund.reason(), refund.status().name(),
                    refund.succeededAt(), refund.failedReason(), refund.createdAt(),
                    refund.channelRefundNo(), refund.channelStatus(),
                    refund.channelCompletedAt(), refund.lastError());
        }
    }

    public record TimelineEvent(String status, LocalDateTime at) {
    }

    public record Detail(long id, String orderNo, long userId, long productId, int quantity,
                         long amountCents, String status, LocalDateTime createdAt,
                         LocalDateTime paidAt, LocalDateTime fulfilledAt,
                         LocalDateTime closedAt, LocalDateTime refundedAt,
                         LocalDateTime expiresAt, ItemView item,
                         SnapshotView snapshot, List<PaymentView> payments,
                         List<RefundView> refunds, List<TimelineEvent> timeline) {
    }
}
