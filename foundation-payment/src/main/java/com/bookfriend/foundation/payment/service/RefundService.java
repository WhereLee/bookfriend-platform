package com.bookfriend.foundation.payment.service;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RefundService {

    private final RefundMapper refunds;
    private final PaymentMapper payments;
    private final OrderService orders;
    private final WalletService wallet;
    private final AuditService audit;
    private final OutboxWriter outbox;
    private final Clock clock;
    private final int windowHours;

    @org.springframework.beans.factory.annotation.Autowired
    public RefundService(RefundMapper refunds, PaymentMapper payments, OrderService orders,
                         WalletService wallet, AuditService audit, OutboxWriter outbox,
                         Clock clock,
                         @Value("${bookfriend.payment.refund-window-hours:168}") int windowHours) {
        if (windowHours < 1) {
            throw new IllegalStateException("bookfriend.payment.refund-window-hours must be >= 1");
        }
        this.refunds = refunds;
        this.payments = payments;
        this.orders = orders;
        this.wallet = wallet;
        this.audit = audit;
        this.outbox = outbox;
        this.clock = clock;
        this.windowHours = windowHours;
    }

    public RefundService(RefundMapper refunds, PaymentMapper payments, OrderService orders,
                         WalletService wallet, AuditService audit, Clock clock, int windowHours) {
        this(refunds, payments, orders, wallet, audit, null, clock, windowHours);
    }

    @Transactional
    public Refund refund(long userId, long orderId, Long amountCents, String reason,
                         String idempotencyKey) {
        String key = requireKey(idempotencyKey);

        Refund existing = refunds.findByUserAndKey(userId, key);
        if (existing != null) {
            if (existing.orderId() != orderId) {
                throw new PaymentExceptions.RefundNotAllowedException("幂等键已用于其他订单");
            }
            return existing;
        }
        orders.getOwned(userId, orderId);
        Payment payment = payments.findSucceededByOrder(orderId);
        if (payment == null) {
            throw new PaymentExceptions.RefundNotAllowedException("未找到已成功的支付单");
        }


        Payment lockedPayment = payments.lockById(payment.id());
        if (lockedPayment == null) {
            throw new PaymentExceptions.RefundNotAllowedException("未找到已成功的支付单");
        }
        Order order = orders.lockById(orderId);
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        if (order.status() != OrderStatus.PAID && order.status() != OrderStatus.FULFILLED) {

            Refund raced = refunds.findForShareByUserAndKey(userId, key);
            if (raced != null) {
                if (raced.orderId() != orderId) {
                    throw new PaymentExceptions.RefundNotAllowedException("幂等键已用于其他订单");
                }
                return raced;
            }
            throw new PaymentExceptions.RefundNotAllowedException("订单状态不允许退款");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (order.paidAt() == null || order.paidAt().isBefore(now.minusHours(windowHours))) {
            throw new PaymentExceptions.RefundNotAllowedException("已超过退款窗口");
        }
        boolean wasFulfilled = order.status() == OrderStatus.FULFILLED;
        long totalCreditsIssued = 0;
        if (wasFulfilled) {
            OrderItem item = orders.item(orderId);
            totalCreditsIssued = item.tokenAmount() * order.quantity();
        }

        wallet.lockAccount(userId);
        CreditLot lot = wallet.lockLotByOrder(orderId);
        long refundableCredits = lot == null ? 0 : lot.remaining();

        long alreadyRefunded = lockedPayment.refundedCents();
        long maxMoneyRefund = lockedPayment.amountCents() - alreadyRefunded;
        long creditBound = totalCreditsIssued > 0 && order.amountCents() > 0
                ? refundableCredits * order.amountCents() / totalCreditsIssued
                : maxMoneyRefund;
        long allowedMax = Math.min(maxMoneyRefund, creditBound);
        long amount = amountCents == null ? allowedMax : amountCents;
        if (amount <= 0) {
            throw new PaymentExceptions.RefundNotAllowedException("无可退金额");
        }
        if (amount > allowedMax) {
            throw new PaymentExceptions.RefundNotAllowedException("超过可退上限");
        }


        long clawCredits = totalCreditsIssued > 0
                ? (amount * totalCreditsIssued + order.amountCents() - 1) / order.amountCents()
                : 0;
        String refundNo = "REF-" + UUID.randomUUID();

        try {
            refunds.insert(refundNo, userId, orderId, payment.id(), amount, truncate(reason), key, now);
        } catch (DuplicateKeyException racedKey) {
            Refund winner = refunds.findForShareByUserAndKey(userId, key);
            if (winner != null) {
                if (winner.orderId() != orderId) {
                    throw new PaymentExceptions.RefundNotAllowedException("幂等键已用于其他订单");
                }
                return winner;
            }
            throw racedKey;
        }
        long refundId = refunds.lastInsertId();

        if (payments.addRefunded(payment.id(), amount, now) == 0) {
            throw new PaymentExceptions.RefundNotAllowedException("超过可退上限");
        }
        wallet.postPaymentRefund(refundNo, orderId, amount, "refund:" + refundNo, now);
        if (wasFulfilled && clawCredits > 0) {
            wallet.refundCreditsFromLot(userId, orderId, refundNo, clawCredits, now);
        }
        if (alreadyRefunded + amount == lockedPayment.amountCents()) {
            orders.markRefunded(orderId);
        }
        refunds.markSucceeded(refundId, now);
        if (outbox != null) {
            outbox.append("refund", refundId, "refund.succeeded",
                    "{\"refundNo\":\"" + refundNo + "\",\"orderId\":" + orderId
                            + ",\"amountCents\":" + amount + "}", now);
        }
        audit.append("USER", userId, "ORDER_REFUND", "order", orderId,
                "{\"refundNo\":\"" + refundNo + "\",\"amount_cents\":" + amount
                        + ",\"claw_credits\":" + clawCredits + "}");
        return refunds.findByUserAndKey(userId, key);
    }

    public Refund getOwned(long userId, String refundNo) {
        Refund refund = refunds.findByRefundNo(refundNo);
        if (refund == null || refund.userId() != userId) {
            throw new PaymentExceptions.RefundNotFoundException();
        }
        return refund;
    }

    public Refund get(String refundNo) {
        Refund refund = refunds.findByRefundNo(refundNo);
        if (refund == null) {
            throw new PaymentExceptions.RefundNotFoundException();
        }
        return refund;
    }

    public java.util.List<Refund> listByUser(long userId) {
        return refunds.listByUser(userId);
    }

    public com.bookfriend.foundation.payment.domain.RefundPage searchAdmin(
            Long userId, Long orderId, Long paymentId, String status,
            java.time.LocalDateTime from, java.time.LocalDateTime to, int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("page 不能小于 0");
        }
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("size 需在 1-100 之间");
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("时间范围不合法");
        }
        String normalized = normalizeStatus(status);
        long total = refunds.countAdmin(userId, orderId, paymentId, normalized, from, to);
        java.util.List<Refund> items = refunds.searchAdmin(userId, orderId, paymentId, normalized,
                from, to, size, (long) page * size);
        return new com.bookfriend.foundation.payment.domain.RefundPage(items, page, size, total);
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.trim().toUpperCase(java.util.Locale.ROOT);
        if (!normalized.equals("REQUESTED") && !normalized.equals("SUCCEEDED")
                && !normalized.equals("FAILED")) {
            throw new IllegalArgumentException("非法退款状态: " + status);
        }
        return normalized;
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank() || key.length() > 64) {
            throw new PaymentExceptions.RefundNotAllowedException("缺少或非法的 Idempotency-Key");
        }
        return key.trim();
    }

    private static String truncate(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() > 500 ? reason.substring(0, 500) : reason;
    }
}
