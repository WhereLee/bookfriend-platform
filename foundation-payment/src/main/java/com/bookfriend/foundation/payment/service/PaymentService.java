package com.bookfriend.foundation.payment.service;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentService {

    private final PaymentMapper payments;
    private final OrderService orders;
    private final WalletService wallet;
    private final OutboxWriter outbox;
    private final AuditService audit;
    private final Clock clock;

    public PaymentService(PaymentMapper payments, OrderService orders, WalletService wallet,
                          OutboxWriter outbox, AuditService audit, Clock clock) {
        this.payments = payments;
        this.orders = orders;
        this.wallet = wallet;
        this.outbox = outbox;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public Payment pay(long userId, long orderId, String idempotencyKey) {
        String key = requireKey(idempotencyKey);
        Payment existing = payments.findByUserAndKey(userId, key);
        if (existing != null) {
            return existing;
        }
        Order order = orders.lockById(orderId);
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        if (order.status() != OrderStatus.PENDING_PAYMENT) {
            throw new PaymentExceptions.PaymentConflictException("订单状态不允许支付");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        String paymentNo = "PAY-" + UUID.randomUUID();
        try {
            payments.insert(paymentNo, orderId, userId, order.amountCents(), key, now);
        } catch (DuplicateKeyException error) {
            Payment raced = payments.findByUserAndKey(userId, key);
            if (raced != null) {
                return raced;
            }
            throw new PaymentExceptions.PaymentConflictException("支付单创建冲突");
        }
        long paymentId = payments.lastInsertId();
        String externalTxnId = "MOCK-" + UUID.randomUUID();
        if (payments.markSucceeded(paymentId, externalTxnId, now) == 0) {
            throw new PaymentExceptions.PaymentConflictException("支付单状态异常");
        }
        try {
            orders.markPaid(orderId);
        } catch (OrderExceptions.OrderStateConflictException error) {
            throw new PaymentExceptions.PaymentConflictException("订单已被其他支付单支付");
        }
        wallet.postPaymentSuccess(paymentNo, orderId, order.amountCents(),
                "pay:" + paymentNo, now);
        outbox.append("order", orderId, "order.paid",
                "{\"orderId\":" + orderId + ",\"paymentNo\":\"" + paymentNo + "\"}", now);
        audit.append("USER", userId, "ORDER_PAY", "order", orderId,
                "{\"paymentNo\":\"" + paymentNo + "\"}");
        return payments.findByUserAndKey(userId, key);
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank() || key.length() > 64) {
            throw new PaymentExceptions.PaymentConflictException("缺少或非法的 Idempotency-Key");
        }
        return key.trim();
    }
}
