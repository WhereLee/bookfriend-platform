package com.bookfriend.foundation.payment.service;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.common.quota.QuotaSettlementGuard;
import com.bookfriend.foundation.common.tx.DeadlockRetryTemplate;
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
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RefundService {

    private final RefundMapper refunds;
    private final PaymentMapper payments;
    private final OrderService orders;
    private final WalletService wallet;
    private final AuditService audit;
    private final OutboxWriter outbox;
    private final QuotaSettlementGuard quotaGuard;
    private final LegacyHashPolicy legacyHashPolicy;
    private final MeterRegistry metrics;
    private final DeadlockRetryTemplate retry;
    private final Clock clock;
    private final int windowHours;

    @org.springframework.beans.factory.annotation.Autowired
    public RefundService(RefundMapper refunds, PaymentMapper payments, OrderService orders,
                         WalletService wallet, AuditService audit, OutboxWriter outbox,
                         QuotaSettlementGuard quotaGuard, LegacyHashPolicy legacyHashPolicy,
                         MeterRegistry metrics, PlatformTransactionManager transactionManager,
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
        this.quotaGuard = quotaGuard;
        this.legacyHashPolicy = legacyHashPolicy;
        this.metrics = metrics;
        this.retry = new DeadlockRetryTemplate(transactionManager, 3,
                (operation, error) -> metrics.counter("trade_deadlock_retry_total",
                        "operation", operation).increment());
        this.clock = clock;
        this.windowHours = windowHours;
    }

    public Refund refund(long userId, long orderId, Long amountCents, String reason,
                         String idempotencyKey) {
        return retry.execute("refund.create",
                () -> doRefund(userId, orderId, amountCents, reason, idempotencyKey));
    }

    private Refund doRefund(long userId, long orderId, Long amountCents, String reason,
                            String idempotencyKey) {
        String key = requireKey(idempotencyKey);
        String normalizedReason = truncate(reason);
        LocalDateTime now = LocalDateTime.now(clock);
        Refund existing = refunds.findByUserAndKey(userId, key);
        if (existing != null) {
            return verifyIdempotentReplay(existing, orderId, amountCents, normalizedReason, now);
        }
        Order order = orders.lockById(orderId);
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        Payment payment = payments.findSucceededByOrderForShare(orderId);
        if (payment == null) {
            throw new PaymentExceptions.RefundNotAllowedException("未找到已成功的支付单");
        }
        Payment lockedPayment = payments.lockById(payment.id());
        if (lockedPayment == null) {
            throw new PaymentExceptions.RefundNotAllowedException("未找到已成功的支付单");
        }
        if (order.status() != OrderStatus.PAID && order.status() != OrderStatus.FULFILLED) {
            Refund raced = refunds.findForShareByUserAndKey(userId, key);
            if (raced != null) {
                return verifyIdempotentReplay(raced, orderId, amountCents, normalizedReason, now);
            }
            throw new PaymentExceptions.RefundNotAllowedException("订单状态不允许退款");
        }
        if (order.paidAt() == null || order.paidAt().isBefore(now.minusHours(windowHours))) {
            throw new PaymentExceptions.RefundNotAllowedException("已超过退款窗口");
        }
        boolean wasFulfilled = order.status() == OrderStatus.FULFILLED;
        long totalCreditsIssued = 0;
        if (wasFulfilled) {
            OrderItem item = orders.item(orderId);
            totalCreditsIssued = item == null ? 0 : item.tokenAmount() * order.quantity();
        }
        wallet.lockAccount(userId);
        if (quotaGuard.hasOpenReservations(userId)) {
            throw new PaymentExceptions.RefundNotAllowedException(
                    "存在未结算或未上报用量的额度预留，请先上报用量（零用量也需上报）后再退款");
        }
        CreditLot lot = wallet.lockLotByOrder(orderId);
        long alreadyRefunded = lockedPayment.refundedCents();
        long maxMoneyRemaining = Math.max(0, lockedPayment.amountCents() - alreadyRefunded);
        long allowedMax;
        if (wasFulfilled && totalCreditsIssued > 0) {
            if (lot == null) {
                throw new WalletExceptions.RefundLotUsedException("订单已履约但缺少额度批次");
            }
            long maxClawableCredits = lot.grantedCredits() - lot.consumedCredits();
            if (maxClawableCredits < 0) {
                throw new WalletExceptions.RefundLotUsedException("额度批次数据不一致");
            }
            long maxTotalByCredits = multiplyDivideFloor(maxClawableCredits,
                    order.amountCents(), totalCreditsIssued);
            long maxTotalRefundable = Math.min(lockedPayment.amountCents(), maxTotalByCredits);
            allowedMax = Math.min(maxMoneyRemaining, Math.max(0, maxTotalRefundable - alreadyRefunded));
        } else {
            allowedMax = maxMoneyRemaining;
        }
        long amount = amountCents == null ? allowedMax : amountCents;
        if (amount <= 0) {
            throw new PaymentExceptions.RefundNotAllowedException("无可退金额");
        }
        if (amount > allowedMax) {
            throw new PaymentExceptions.RefundNotAllowedException("超过可退上限");
        }
        long clawCredits = 0;
        if (wasFulfilled && totalCreditsIssued > 0) {
            long totalRefundedAfter = alreadyRefunded + amount;
            long targetClawed = multiplyDivideCeil(totalRefundedAfter,
                    totalCreditsIssued, order.amountCents());
            long alreadyClawed = lot.refundedCredits();
            clawCredits = Math.max(0, targetClawed - alreadyClawed);
            if (clawCredits > lot.remaining()) {
                throw new WalletExceptions.RefundLotUsedException("退款额度超过批次剩余");
            }
        }
        String refundNo = "REF-" + UUID.randomUUID();
        String requestHash = RequestFingerprint.of("refund", orderId, amount,
                normalizedReason == null ? "" : normalizedReason);
        RefundClaim claim = claimRefund(refundNo, userId, orderId, payment.id(), amount,
                normalizedReason, key, requestHash, amountCents, now);
        if (!claim.inserted()) {
            return claim.existing();
        }
        if (payments.addRefunded(payment.id(), amount, now) == 0) {
            throw new PaymentExceptions.RefundNotAllowedException("超过可退上限");
        }
        wallet.postPaymentRefund(userId, refundNo, orderId, amount, "refund:" + refundNo, now);
        if (wasFulfilled && clawCredits > 0) {
            wallet.refundCreditsFromLot(userId, orderId, refundNo, clawCredits, now);
        }
        if (alreadyRefunded + amount == lockedPayment.amountCents()) {
            orders.markRefunded(orderId);
        }
        if (refunds.markSucceeded(claim.refundId(), now) == 0) {
            throw new PaymentExceptions.RefundNotAllowedException("退款状态异常");
        }
        if (outbox != null) {
            outbox.append("refund", claim.refundId(), "refund.succeeded",
                    "{\"refundNo\":\"" + refundNo + "\",\"orderId\":" + orderId
                            + ",\"amountCents\":" + amount + "}", now);
        }
        audit.append("USER", userId, "ORDER_REFUND", "order", orderId,
                "{\"refundNo\":\"" + refundNo + "\",\"amount_cents\":" + amount
                        + ",\"claw_credits\":" + clawCredits + "}");
        return refunds.findByUserAndKey(userId, key);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Refund refundLatePayment(Order order, Payment payment, LocalDateTime now) {
        Order lockedOrder = orders.lockById(order.id());
        Payment lockedPayment = payments.lockById(payment.id());
        if (lockedOrder == null || lockedPayment == null
                || lockedPayment.orderId() != lockedOrder.id()) {
            throw new PaymentExceptions.RefundNotAllowedException("迟到支付单状态异常");
        }
        String key = "late-refund:" + lockedPayment.paymentNo();
        String reason = "LATE_PAYMENT_AUTO_REFUND";
        long amount = lockedPayment.amountCents();
        String requestHash = RequestFingerprint.of("late-refund", lockedPayment.paymentNo(), amount);
        Refund existing = refunds.findByUserAndKey(lockedPayment.userId(), key);
        if (existing != null) {
            return verifyLateRefundReplay(existing, lockedOrder.id(), requestHash, now);
        }
        String refundNo = "REF-" + UUID.randomUUID();
        RefundClaim claim = claimLateRefund(refundNo, lockedPayment.userId(), lockedOrder.id(),
                lockedPayment.id(), amount, reason, key, requestHash, now);
        if (!claim.inserted()) {
            return claim.existing();
        }
        if (payments.addRefunded(lockedPayment.id(), amount, now) == 0) {
            throw new PaymentExceptions.RefundNotAllowedException("超过可退上限");
        }
        wallet.postPaymentRefund(lockedPayment.userId(), refundNo, lockedOrder.id(), amount,
                "refund:" + refundNo, now);
        if (refunds.markSucceeded(claim.refundId(), now) == 0) {
            throw new PaymentExceptions.RefundNotAllowedException("退款状态异常");
        }
        if (outbox != null) {
            outbox.append("refund", claim.refundId(), "refund.succeeded",
                    "{\"refundNo\":\"" + refundNo + "\",\"orderId\":" + lockedOrder.id()
                            + ",\"amountCents\":" + amount + "}", now);
        }
        return refunds.findByUserAndKey(lockedPayment.userId(), key);
    }

    private RefundClaim claimRefund(String refundNo, long userId, long orderId, long paymentId,
                                    long amount, String reason, String key, String requestHash,
                                    Long requestedAmount, LocalDateTime now) {
        try {
            refunds.insert(refundNo, userId, orderId, paymentId, amount, reason, key,
                    requestHash, now);
            return new RefundClaim(true, null, refunds.lastInsertId());
        } catch (DuplicateKeyException racedKey) {
            Refund winner = refunds.findForShareByUserAndKey(userId, key);
            if (winner != null) {
                return new RefundClaim(false,
                        verifyRefundReplay(winner, orderId, requestedAmount, reason, now), 0L);
            }
            throw racedKey;
        }
    }

    private RefundClaim claimLateRefund(String refundNo, long userId, long orderId, long paymentId,
                                        long amount, String reason, String key, String requestHash,
                                        LocalDateTime now) {
        try {
            refunds.insert(refundNo, userId, orderId, paymentId, amount, reason, key,
                    requestHash, now);
            return new RefundClaim(true, null, refunds.lastInsertId());
        } catch (DuplicateKeyException racedKey) {
            Refund winner = refunds.findForShareByUserAndKey(userId, key);
            if (winner != null) {
                return new RefundClaim(false,
                        verifyLateRefundReplay(winner, orderId, requestHash, now), 0L);
            }
            throw racedKey;
        }
    }

    private Refund verifyIdempotentReplay(Refund existing, long orderId, Long requestedAmount,
                                          String normalizedReason, LocalDateTime now) {
        return verifyRefundReplay(existing, orderId, requestedAmount, normalizedReason, now);
    }

    private Refund verifyRefundReplay(Refund existing, long orderId, Long requestedAmount,
                                      String normalizedReason, LocalDateTime now) {
        if (existing.orderId() != orderId) {
            throw new PaymentExceptions.RefundNotAllowedException("幂等键已用于其他订单");
        }
        if (existing.requestHash() != null) {
            String reason = normalizedReason == null ? "" : normalizedReason;
            String canonical = RequestFingerprint.of("refund", orderId,
                    requestedAmount == null ? existing.amountCents() : requestedAmount, reason);
            String raw = RequestFingerprint.of("refund", orderId, requestedAmount, reason);
            String legacyNull = RequestFingerprint.of("refund", orderId, (Long) null, reason);
            boolean matchesCanonical = existing.requestHash().equals(canonical)
                    || existing.requestHash().equals(raw);
            boolean matchesLegacyNull = requestedAmount != null
                    && requestedAmount == existing.amountCents()
                    && existing.requestHash().equals(legacyNull);
            if (!matchesCanonical && !matchesLegacyNull) {
                throw new PaymentExceptions.RefundNotAllowedException("幂等键请求参数不一致");
            }
            return existing;
        }
        if (!legacyHashPolicy.allowsNullHash(now)) {
            throw new PaymentExceptions.RefundNotAllowedException(
                    "旧幂等记录已超过兼容截止时间，请更换 Idempotency-Key");
        }
        metrics.counter("idempotency_legacy_null_replay_total", "resource", "refund").increment();
        return existing;
    }

    private Refund verifyLateRefundReplay(Refund existing, long orderId, String requestHash,
                                          LocalDateTime now) {
        if (existing.orderId() != orderId) {
            throw new PaymentExceptions.RefundNotAllowedException("幂等键已用于其他订单");
        }
        if (existing.requestHash() != null) {
            if (!existing.requestHash().equals(requestHash)) {
                throw new PaymentExceptions.RefundNotAllowedException("幂等键请求参数不一致");
            }
            return existing;
        }
        if (!legacyHashPolicy.allowsNullHash(now)) {
            throw new PaymentExceptions.RefundNotAllowedException(
                    "旧幂等记录已超过兼容截止时间，请更换 Idempotency-Key");
        }
        metrics.counter("idempotency_legacy_null_replay_total", "resource", "late-refund")
                .increment();
        return existing;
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

    private static long multiplyDivideFloor(long left, long right, long divisor) {
        return BigInteger.valueOf(left).multiply(BigInteger.valueOf(right))
                .divide(BigInteger.valueOf(divisor)).longValueExact();
    }

    private static long multiplyDivideCeil(long left, long right, long divisor) {
        BigInteger numerator = BigInteger.valueOf(left).multiply(BigInteger.valueOf(right));
        BigInteger divisorValue = BigInteger.valueOf(divisor);
        BigInteger[] quotientAndRemainder = numerator.divideAndRemainder(divisorValue);
        BigInteger quotient = quotientAndRemainder[0];
        if (quotientAndRemainder[1].signum() > 0) {
            quotient = quotient.add(BigInteger.ONE);
        }
        return quotient.longValueExact();
    }

    private record RefundClaim(boolean inserted, Refund existing, long refundId) {
    }
}
