package com.bookfriend.foundation.payment.service;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.common.tx.DeadlockRetryTemplate;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentPage;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

@Service
public class PaymentService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int STALE_BATCH = 200;
    private static final int STALE_MAX_BATCHES = 100;

    private final PaymentMapper payments;
    private final PaymentCallbackMapper callbacks;
    private final RefundService refunds;
    private final OrderService orders;
    private final WalletService wallet;
    private final OutboxWriter outbox;
    private final AuditService audit;
    private final MeterRegistry metrics;
    private final LegacyHashPolicy legacyHashPolicy;
    private final DeadlockRetryTemplate retry;
    private final Clock clock;

    public PaymentService(PaymentMapper payments, PaymentCallbackMapper callbacks,
                          RefundService refunds, OrderService orders, WalletService wallet,
                          OutboxWriter outbox, AuditService audit, MeterRegistry metrics,
                          LegacyHashPolicy legacyHashPolicy,
                          PlatformTransactionManager transactionManager, Clock clock) {
        this.payments = payments;
        this.callbacks = callbacks;
        this.refunds = refunds;
        this.orders = orders;
        this.wallet = wallet;
        this.outbox = outbox;
        this.audit = audit;
        this.metrics = metrics;
        this.legacyHashPolicy = legacyHashPolicy;
        this.retry = new DeadlockRetryTemplate(transactionManager, 3,
                (operation, error) -> metrics.counter("trade_deadlock_retry_total",
                        "operation", operation).increment());
        this.clock = clock;
    }

    public Payment pay(long userId, long orderId, String idempotencyKey) {
        return retry.execute("payment.pay", () -> doPay(userId, orderId, idempotencyKey));
    }

    private Payment doPay(long userId, long orderId, String idempotencyKey) {
        String key = requireKey(idempotencyKey);
        String requestHash = RequestFingerprint.of("payment.pay", orderId);
        LocalDateTime now = LocalDateTime.now(clock);
        Payment existing = payments.findByUserAndKey(userId, key);
        if (existing != null) {
            verifyPaymentReplay(existing, orderId, requestHash, now);
            return completeExistingPayment(userId, existing, now);
        }
        Order order = lockPayableOrder(userId, orderId);
        Payment raced = payments.findForShareByUserAndKey(userId, key);
        if (raced != null) {
            verifyPaymentReplay(raced, orderId, requestHash, now);
            return completeExistingPayment(userId, raced, now);
        }
        requireNoActivePayment(order.id());
        Payment intent = insertIntent(order, userId, key, requestHash, now);
        if (intent.status() == PaymentStatus.INITIATED
                || intent.status() == PaymentStatus.PAYING) {
            Payment locked = payments.lockByPaymentNo(intent.paymentNo());
            return applySuccess(order, locked, "MOCK-" + UUID.randomUUID(), now).payment();
        }
        return intent;
    }

    public Payment createIntent(long userId, long orderId, String idempotencyKey) {
        return retry.execute("payment.createIntent",
                () -> doCreateIntent(userId, orderId, idempotencyKey));
    }

    private Payment doCreateIntent(long userId, long orderId, String idempotencyKey) {
        String key = requireKey(idempotencyKey);
        String requestHash = RequestFingerprint.of("payment.intent", orderId);
        LocalDateTime now = LocalDateTime.now(clock);
        Payment existing = payments.findByUserAndKey(userId, key);
        if (existing != null) {
            verifyPaymentReplay(existing, orderId, requestHash, now);
            return existing;
        }
        Order order = lockPayableOrder(userId, orderId);
        Payment raced = payments.findForShareByUserAndKey(userId, key);
        if (raced != null) {
            verifyPaymentReplay(raced, orderId, requestHash, now);
            return raced;
        }
        requireNoActivePayment(order.id());
        return insertIntent(order, userId, key, requestHash, now);
    }

    public Payment confirmMock(long userId, String paymentNo) {
        return retry.execute("payment.confirmMock", () -> doConfirmMock(userId, paymentNo));
    }

    private Payment doConfirmMock(long userId, String paymentNo) {
        Payment snapshot = payments.findByPaymentNo(paymentNo);
        if (snapshot == null || snapshot.userId() != userId) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        Order order = orders.lockById(snapshot.orderId());
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        Payment locked = payments.lockByPaymentNo(paymentNo);
        if (locked == null || locked.userId() != userId) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        if (locked.status() == PaymentStatus.SUCCEEDED) {
            return locked;
        }
        if (locked.status() != PaymentStatus.INITIATED && locked.status() != PaymentStatus.PAYING) {
            throw new PaymentExceptions.PaymentConflictException("支付单状态不允许支付");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (locked.status() == PaymentStatus.INITIATED) {
            payments.markPaying(locked.id(), now);
            locked = payments.lockByPaymentNo(paymentNo);
        }
        Applied applied = applySuccess(order, locked, "MOCK-" + UUID.randomUUID(), now);
        return applied.payment();
    }

    public CallbackResult applyCallback(CallbackCommand command, String payloadSha256,
                                        String signature) {
        return retry.execute("payment.callback",
                () -> doApplyCallback(command, payloadSha256, signature));
    }

    private CallbackResult doApplyCallback(CallbackCommand command, String payloadSha256,
                                           String signature) {
        validateCallback(command, payloadSha256);
        String status = command.status().trim().toUpperCase(java.util.Locale.ROOT);
        if (!"SUCCESS".equals(status) && !"FAILED".equals(status)) {
            throw new IllegalArgumentException("非法回调的状态: " + command.status());
        }
        LocalDateTime now = LocalDateTime.now(clock);
        Payment existingPayment = payments.findByPaymentNo(command.paymentNo());
        if (existingPayment == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        callbacks.claim(command.paymentNo(), command.externalTxnId(), payloadSha256,
                signature, now, false, command.amountCents(), status,
                truncateCallbackReason(command.reason()));
        PaymentCallbackRecord callback = callbacks.lockByPaymentAndExternal(
                command.paymentNo(), command.externalTxnId());
        if (callback == null) {
            throw new PaymentExceptions.PaymentConflictException("回调幂等记录冲突");
        }
        if (!Objects.equals(callback.payloadSha256(), payloadSha256)) {
            throw new PaymentExceptions.PaymentConflictException("回调内容与已接收记录不一致");
        }
        if (callback.applied()) {
            Payment current = payments.findByPaymentNo(command.paymentNo());
            metrics.counter("payment_callback_duplicate_total").increment();
            return new CallbackResult(current == null ? existingPayment : current, true, false,
                    null);
        }
        if (existingPayment.amountCents() != command.amountCents()) {
            throw new PaymentExceptions.PaymentConflictException("回调金额不一致");
        }
        Order order = orders.lockById(existingPayment.orderId());
        if (order == null) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        Payment locked = payments.lockByPaymentNo(command.paymentNo());
        if (locked == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        if (locked.orderId() != order.id()) {
            throw new PaymentExceptions.PaymentConflictException("支付单订单归属不一致");
        }
        if (locked.status() == PaymentStatus.SUCCEEDED) {
            if (!Objects.equals(locked.externalTxnId(), command.externalTxnId())) {
                throw new PaymentExceptions.PaymentConflictException("支付流水不一致");
            }
            markApplied(callback.id(), now);
            metrics.counter("payment_callback_duplicate_total").increment();
            return new CallbackResult(locked, true, false, null);
        }
        if ("FAILED".equals(status)) {
            if (locked.status() == PaymentStatus.INITIATED
                    || locked.status() == PaymentStatus.PAYING) {
                if (payments.markFailed(locked.id(), truncate(command.reason()), now) == 0) {
                    throw new PaymentExceptions.PaymentConflictException("支付单状态异常");
                }
                markApplied(callback.id(), now);
                outbox.append("payment", locked.id(), "payment.failed",
                        "{\"paymentNo\":\"" + locked.paymentNo() + "\",\"orderId\":"
                                + order.id() + "}", now);
                audit.append("SYSTEM", 0, "PAYMENT_FAILED", "order", order.id(),
                        "{\"paymentNo\":\"" + locked.paymentNo() + "\"}");
                metrics.counter("payment_callback_failed_total").increment();
                return new CallbackResult(payments.findByPaymentNo(locked.paymentNo()), false,
                        false, null);
            }
            markApplied(callback.id(), now);
            metrics.counter("payment_callback_duplicate_total").increment();
            return new CallbackResult(locked, true, false, null);
        }
        Applied applied;
        try {
            applied = applySuccess(order, locked, command.externalTxnId(), now);
        } catch (DuplicateKeyException duplicate) {
            throw new PaymentExceptions.PaymentConflictException("支付流水号重复");
        }
        markApplied(callback.id(), now);
        metrics.counter("payment_callback_total", "result",
                applied.lateRefund() ? "late_refund" : "success").increment();
        return new CallbackResult(applied.payment(), false, applied.lateRefund(),
                applied.refundNo());
    }

    private void markApplied(long callbackId, LocalDateTime now) {
        if (callbacks.markApplied(callbackId, now) == 0) {
            throw new PaymentExceptions.PaymentConflictException("回调状态异常");
        }
    }

    private static String truncateCallbackReason(String reason) {
        if (reason == null) {
            return null;
        }
        String trimmed = reason.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
    }

    public int closeStalePayments(int timeoutMinutes) {
        if (timeoutMinutes < 0) {
            throw new IllegalArgumentException("timeoutMinutes 不能小于 0");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime cutoff = now.minusMinutes(timeoutMinutes);
        int expired = 0;
        int closed = 0;
        for (int batch = 0; batch < STALE_MAX_BATCHES; batch++) {
            List<Long> ids = payments.findStaleCandidateIds(cutoff, STALE_BATCH);
            if (ids.isEmpty()) {
                break;
            }
            for (Long id : ids) {
                int outcome = retry.execute("payment.closeStale",
                        () -> closeStaleCandidate(id, cutoff, now));
                if (outcome == 1) {
                    expired++;
                } else if (outcome == 2) {
                    closed++;
                }
            }
            if (ids.size() < STALE_BATCH) {
                break;
            }
        }
        if (expired > 0) {
            metrics.counter("payment_expired_total").increment(expired);
        }
        if (closed > 0) {
            metrics.counter("payment_closed_total").increment(closed);
        }
        return expired + closed;
    }

    private int closeStaleCandidate(long paymentId, LocalDateTime cutoff, LocalDateTime now) {
        Payment snapshot = payments.findById(paymentId);
        if (snapshot == null || !isActive(snapshot.status())) {
            return 0;
        }
        Order order = orders.lockById(snapshot.orderId());
        if (order == null) {
            return 0;
        }
        Payment locked = payments.lockById(paymentId);
        if (locked == null || !isActive(locked.status())) {
            return 0;
        }
        if (locked.createdAt() != null && locked.createdAt().isBefore(cutoff)) {
            if (payments.markExpiredIfStale(paymentId, cutoff, now) == 0) {
                return 0;
            }
            return 1;
        }
        if (order.status() != OrderStatus.PENDING_PAYMENT) {
            if (payments.markClosedIfActive(paymentId, now) == 0) {
                return 0;
            }
            return 2;
        }
        return 0;
    }

    private static boolean isActive(PaymentStatus status) {
        return status == PaymentStatus.INITIATED || status == PaymentStatus.PAYING;
    }

    public Payment getOwned(long userId, String paymentNo) {
        Payment payment = payments.findByPaymentNo(paymentNo);
        if (payment == null || payment.userId() != userId) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        return payment;
    }

    public Payment get(String paymentNo) {
        Payment payment = payments.findByPaymentNo(paymentNo);
        if (payment == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        return payment;
    }

    public List<Payment> listByOrder(long userId, long orderId) {
        orders.getOwned(userId, orderId);
        return payments.listByOrder(orderId);
    }

    public PaymentPage listByUser(long userId, int page, int size) {
        int safePage = normalizePage(page);
        int safeSize = normalizeSize(size);
        long total = payments.countByUser(userId);
        return new PaymentPage(payments.listByUser(userId, safeSize, (long) safePage * safeSize),
                safePage, safeSize, total);
    }

    public PaymentPage searchAdmin(Long userId, Long orderId, String paymentNo, String status,
                                   int page, int size) {
        int safePage = normalizePage(page);
        int safeSize = normalizeSize(size);
        String normalizedStatus = normalizeStatus(status);
        String normalizedPaymentNo = paymentNo == null || paymentNo.isBlank()
                ? null : paymentNo.trim();
        long total = payments.countAdmin(userId, orderId, normalizedPaymentNo, normalizedStatus);
        return new PaymentPage(payments.searchAdmin(userId, orderId, normalizedPaymentNo,
                normalizedStatus, safeSize, (long) safePage * safeSize), safePage, safeSize, total);
    }

    private Payment completeExistingPayment(long userId, Payment existing, LocalDateTime now) {
        if (!isActive(existing.status())) {
            return existing;
        }
        Order order = orders.lockById(existing.orderId());
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        Payment locked = payments.lockByPaymentNo(existing.paymentNo());
        if (locked == null || locked.userId() != userId) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        if (!isActive(locked.status())) {
            return locked;
        }
        return applySuccess(order, locked, "MOCK-" + UUID.randomUUID(), now).payment();
    }

    private void verifyPaymentReplay(Payment existing, long orderId, String requestHash,
                                     LocalDateTime now) {
        if (existing.orderId() != orderId) {
            throw new PaymentExceptions.PaymentConflictException("幂等键已用于其他订单");
        }
        verifyStoredHash(existing.requestHash(), requestHash, now, "payment");
    }

    private void verifyStoredHash(String storedHash, String requestHash, LocalDateTime now,
                                  String resource) {
        if (storedHash != null) {
            if (!storedHash.equals(requestHash)) {
                throw new PaymentExceptions.PaymentConflictException("幂等键请求参数不一致");
            }
            return;
        }
        if (!legacyHashPolicy.allowsNullHash(now)) {
            throw new PaymentExceptions.PaymentConflictException(
                    "旧幂等记录已超过兼容截止时间，请更换 Idempotency-Key");
        }
        metrics.counter("idempotency_legacy_null_replay_total", "resource", resource).increment();
    }

    private void requireNoActivePayment(long orderId) {
        Payment active = payments.findActiveByOrderForShare(orderId);
        if (active != null) {
            throw new PaymentExceptions.PaymentConflictException("订单已存在进行中的支付单");
        }
    }

    private Order lockPayableOrder(long userId, long orderId) {
        Order order = orders.lockById(orderId);
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        if (order.status() != OrderStatus.PENDING_PAYMENT) {
            throw new PaymentExceptions.PaymentConflictException("订单状态不允许支付");
        }
        return order;
    }

    private Payment insertIntent(Order order, long userId, String key, String requestHash,
                                 LocalDateTime now) {
        String paymentNo = "PAY-" + UUID.randomUUID();
        try {
            payments.insert(paymentNo, order.id(), userId, order.amountCents(), key,
                    requestHash, now);
        } catch (DuplicateKeyException error) {
            Payment raced = payments.findForShareByUserAndKey(userId, key);
            if (raced != null) {
                verifyPaymentReplay(raced, order.id(), requestHash, now);
                return raced;
            }
            Payment active = payments.findActiveByOrderForShare(order.id());
            if (active != null) {
                throw new PaymentExceptions.PaymentConflictException("订单已存在进行中的支付单");
            }
            throw new PaymentExceptions.PaymentConflictException("支付单冲突");
        }
        return payments.findByPaymentNo(paymentNo);
    }

    private Applied applySuccess(Order order, Payment lockedPayment, String externalTxnId,
                                 LocalDateTime now) {
        if (lockedPayment == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        if (lockedPayment.status() == PaymentStatus.SUCCEEDED) {
            if (!Objects.equals(lockedPayment.externalTxnId(), externalTxnId)) {
                throw new PaymentExceptions.PaymentConflictException("支付流水不一致");
            }
            return new Applied(lockedPayment, false, null);
        }
        if (externalTxnId == null || externalTxnId.isBlank()) {
            throw new PaymentExceptions.PaymentConflictException("缺少支付流水号");
        }
        boolean active = isActive(lockedPayment.status());
        int updated = active
                ? payments.markSucceeded(lockedPayment.id(), externalTxnId, now)
                : payments.markLateSucceeded(lockedPayment.id(), externalTxnId, now);
        if (updated == 0) {
            throw new PaymentExceptions.PaymentConflictException("支付单状态异常");
        }
        if (order.status() == OrderStatus.PENDING_PAYMENT) {
            try {
                orders.markPaid(order.id());
            } catch (OrderExceptions.OrderStateConflictException error) {
                throw new PaymentExceptions.PaymentConflictException("订单已被关闭或已支付");
            }
            int closedOthers = payments.closeOtherActiveForOrder(order.id(), lockedPayment.id(), now);
            if (closedOthers > 0) {
                metrics.counter("payment_closed_total").increment(closedOthers);
            }
            wallet.postPaymentSuccess(order.userId(), lockedPayment.paymentNo(), order.id(),
                    lockedPayment.amountCents(), "pay:" + lockedPayment.paymentNo(), now);
            outbox.append("order", order.id(), "order.paid",
                    "{\"orderId\":" + order.id() + ",\"paymentNo\":\""
                            + lockedPayment.paymentNo() + "\"}", now);
            outbox.append("payment", lockedPayment.id(), "payment.succeeded",
                    "{\"paymentNo\":\"" + lockedPayment.paymentNo() + "\",\"orderId\":"
                            + order.id() + ",\"amountCents\":" + lockedPayment.amountCents() + "}",
                    now);
            audit.append("USER", order.userId(), "ORDER_PAY", "order", order.id(),
                    "{\"paymentNo\":\"" + lockedPayment.paymentNo() + "\"}");
            metrics.counter("payment_succeeded_total").increment();
            return new Applied(payments.findByPaymentNo(lockedPayment.paymentNo()), false, null);
        }
        return compensateLatePayment(order, lockedPayment, now);
    }

    private Applied compensateLatePayment(Order order, Payment payment, LocalDateTime now) {
        wallet.postPaymentSuccess(payment.userId(), payment.paymentNo(), order.id(),
                payment.amountCents(), "pay:" + payment.paymentNo(), now);
        var refund = refunds.refundLatePayment(order, payment, now);
        outbox.append("payment", payment.id(), "payment.succeeded",
                "{\"paymentNo\":\"" + payment.paymentNo() + "\",\"orderId\":" + order.id()
                        + ",\"amountCents\":" + payment.amountCents() + "}", now);
        audit.append("SYSTEM", 0, "PAYMENT_LATE_REFUND", "order", order.id(),
                "{\"paymentNo\":\"" + payment.paymentNo() + "\",\"refundNo\":\""
                        + refund.refundNo() + "\"}");
        metrics.counter("payment_late_refund_total").increment();
        return new Applied(payments.findByPaymentNo(payment.paymentNo()), true,
                refund.refundNo());
    }

    private static void validateCallback(CallbackCommand command, String payloadSha256) {
        if (command == null) {
            throw new IllegalArgumentException("回调参数为空");
        }
        if (command.paymentNo() == null || command.paymentNo().isBlank()
                || command.externalTxnId() == null || command.externalTxnId().isBlank()) {
            throw new IllegalArgumentException("回调缺少支付单号或渠道流水号");
        }
        if (command.amountCents() <= 0) {
            throw new IllegalArgumentException("回调金额必须为正数");
        }
        if (command.status() == null || command.status().isBlank()) {
            throw new IllegalArgumentException("回调缺少状态");
        }
        if (payloadSha256 == null || payloadSha256.isBlank()) {
            throw new IllegalArgumentException("回调摘要为空");
        }
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank() || key.length() > 64) {
            throw new PaymentExceptions.PaymentConflictException("缺少或非法的 Idempotency-Key");
        }
        return key.trim();
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        try {
            return PaymentStatus.valueOf(status.trim().toUpperCase(java.util.Locale.ROOT)).name();
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("非法支付状态: " + status);
        }
    }

    private static int normalizePage(int page) {
        if (page < 0) {
            throw new IllegalArgumentException("page 不能小于 0");
        }
        return page;
    }

    private static int normalizeSize(int size) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size 需在 1-100 之间");
        }
        return size;
    }

    private static String truncate(String reason) {
        if (reason == null || reason.isBlank()) {
            return "CHANNEL_FAILED";
        }
        String trimmed = reason.trim();
        return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
    }

    public record CallbackCommand(String paymentNo, String externalTxnId, long amountCents,
                                  String status, String reason) {
    }

    public record CallbackResult(Payment payment, boolean duplicate, boolean lateRefund,
                                 String refundNo) {
    }

    private record Applied(Payment payment, boolean lateRefund, String refundNo) {
    }
}
