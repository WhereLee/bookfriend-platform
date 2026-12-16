package com.bookfriend.foundation.payment.service;

import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import com.bookfriend.foundation.common.quota.QuotaSettlementGuard;
import com.bookfriend.foundation.common.tx.DeadlockRetryTemplate;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundPage;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import com.bookfriend.foundation.payment.refund.RefundChannelDispatcher;
import com.bookfriend.foundation.payment.refund.RefundMetrics;
import com.bookfriend.foundation.payment.refund.RefundSettlementService;
import com.bookfriend.foundation.payment.refund.RefundSettings;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);
    private static final String LATE_REFUND_REASON = "LATE_PAYMENT_AUTO_REFUND";

    private final RefundMapper refunds;
    private final PaymentMapper payments;
    private final OrderService orders;
    private final WalletService wallet;
    private final QuotaSettlementGuard quotaGuard;
    private final LegacyHashPolicy legacyHashPolicy;
    private final RefundMetrics refundMetrics;
    private final RefundSettlementService settlement;
    private final RefundChannelDispatcher dispatcher;
    private final RefundSettings settings;
    private final DeadlockRetryTemplate retry;
    private final Clock clock;
    private final int windowHours;

    public RefundService(RefundMapper refunds, PaymentMapper payments, OrderService orders,
                         WalletService wallet, QuotaSettlementGuard quotaGuard,
                         LegacyHashPolicy legacyHashPolicy, RefundMetrics refundMetrics,
                         RefundSettlementService settlement, RefundChannelDispatcher dispatcher,
                         RefundSettings settings, PlatformTransactionManager transactionManager,
                         Clock clock,
                         @Value("${bookfriend.payment.refund-window-hours:168}") int windowHours) {
        if (windowHours < 1) {
            throw new IllegalStateException("bookfriend.payment.refund-window-hours must be >= 1");
        }
        this.refunds = refunds;
        this.payments = payments;
        this.orders = orders;
        this.wallet = wallet;
        this.quotaGuard = quotaGuard;
        this.legacyHashPolicy = legacyHashPolicy;
        this.refundMetrics = refundMetrics;
        this.settlement = settlement;
        this.dispatcher = dispatcher;
        this.settings = settings;
        this.retry = new DeadlockRetryTemplate(transactionManager, 5,
                (operation, error) -> refundMetrics.deadlockRetry(operation));
        this.clock = clock;
        this.windowHours = windowHours;
    }

    public Refund refund(long userId, long orderId, Long amountCents, String reason,
                         String idempotencyKey) {
        String key = requireKey(idempotencyKey);
        String normalizedReason = truncate(reason);
        Refund existing = refunds.findByUserAndKey(userId, key);
        if (existing != null) {
            return verifyIdempotentReplay(existing, orderId, amountCents, normalizedReason,
                    LocalDateTime.now(clock));
        }
        CreateOutcome outcome;
        try {
            outcome = retry.execute("refund.create",
                    () -> doRefund(userId, orderId, amountCents, normalizedReason, key));
        } catch (DuplicateKeyException duplicate) {
            Refund winner = refunds.findByUserAndKey(userId, key);
            if (winner != null) {
                return verifyIdempotentReplay(winner, orderId, amountCents, normalizedReason,
                        LocalDateTime.now(clock));
            }
            throw duplicate;
        } catch (PaymentExceptions.RefundNotAllowedException rejected) {
            Refund winner = refunds.findByUserAndKey(userId, key);
            if (winner != null) {
                return verifyIdempotentReplay(winner, orderId, amountCents, normalizedReason,
                        LocalDateTime.now(clock));
            }
            throw rejected;
        }
        if (!outcome.created()) {
            return outcome.refund();
        }
        String refundNo = outcome.refund().refundNo();
        Refund result;
        try {
            result = dispatcher.dispatch(refundNo);
        } catch (RuntimeException error) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw error;
            }
            refundMetrics.dispatchFailure();
            log.error("refund dispatch failed refundNo={}", refundNo, error);
            return currentOr(refundNo, outcome.refund());
        }
        if (result == null) {
            result = refunds.findByRefundNo(refundNo);
        }
        if (result == null) {
            return outcome.refund();
        }
        if (result.status() == RefundStatus.REQUESTED && settings.waitMs() > 0) {
            return awaitProgress(refundNo, settings.waitMs(), result);
        }
        return result;
    }

    private Refund currentOr(String refundNo, Refund fallback) {
        Refund current = refunds.findByRefundNo(refundNo);
        return current == null ? fallback : current;
    }

    private Refund awaitProgress(String refundNo, long waitMs, Refund current) {
        long deadline = System.nanoTime() + waitMs * 1_000_000L;
        Refund latest = current;
        while (latest != null && latest.status() == RefundStatus.REQUESTED
                && System.nanoTime() < deadline) {
            try {
                Thread.sleep(25L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
            latest = refunds.findByRefundNo(refundNo);
        }
        return latest == null ? current : latest;
    }

    public Refund applyRefundSuccess(String refundNo, String channelRefundNo,
                                     LocalDateTime completedAt, LocalDateTime now) {
        return settlement.applyRefundSuccess(refundNo, channelRefundNo, completedAt, now);
    }

    private CreateOutcome doRefund(long userId, long orderId, Long amountCents,
                                   String normalizedReason, String key) {
        LocalDateTime now = LocalDateTime.now(clock);
        Order order = orders.lockById(orderId);
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        Refund existingAfterLock = refunds.findByUserAndKey(userId, key);
        if (existingAfterLock != null) {
            return new CreateOutcome(verifyIdempotentReplay(existingAfterLock, orderId, amountCents,
                    normalizedReason, now), false);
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
        if (quotaGuard.hasOutstandingUnbilled(userId)) {
            long outstanding = quotaGuard.outstandingUnbilledCredits(userId);
            throw new PaymentExceptions.RefundNotAllowedException(
                    "存在未结清的超额用量（" + outstanding + " credits），请先结清后再退款");
        }
        CreditLot lot = wallet.lockLotByOrder(orderId);
        long inFlight = 0;
        for (Long inFlightAmount : refunds.findInFlightAmountsByPayment(lockedPayment.id())) {
            if (inFlightAmount != null) {
                inFlight += inFlightAmount;
            }
        }
        long alreadyRefunded = lockedPayment.refundedCents();
        long committed = alreadyRefunded + inFlight;
        long maxMoneyRemaining = Math.max(0, lockedPayment.amountCents() - committed);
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
            allowedMax = Math.min(maxMoneyRemaining,
                    Math.max(0, maxTotalRefundable - committed));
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
        String refundNo = "REF-" + UUID.randomUUID();
        String requestHash = RequestFingerprint.of("refund", orderId, amount,
                normalizedReason == null ? "" : normalizedReason);
        refunds.insert(refundNo, userId, orderId, payment.id(), amount, normalizedReason, key,
                requestHash, now);
        long refundId = refunds.lastInsertId();
        refundMetrics.state(RefundStatus.REQUESTED);
        Refund created = new Refund(refundId, refundNo, userId, orderId, payment.id(),
                amount, normalizedReason, RefundStatus.REQUESTED, key, null, null, now,
                requestHash, null, null, 0, now, null, null, null, null, null);
        return new CreateOutcome(created, true);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Refund requestLateRefund(Order order, Payment payment, LocalDateTime now) {
        Order lockedOrder = orders.lockById(order.id());
        Payment lockedPayment = payments.lockById(payment.id());
        if (lockedOrder == null || lockedPayment == null
                || lockedPayment.orderId() != lockedOrder.id()) {
            throw new PaymentExceptions.RefundNotAllowedException("迟到支付单状态异常");
        }
        String key = "late-refund:" + lockedPayment.paymentNo();
        long amount = lockedPayment.amountCents();
        String requestHash = RequestFingerprint.of("late-refund", lockedPayment.paymentNo(), amount);
        Refund existing = refunds.findByUserAndKey(lockedPayment.userId(), key);
        if (existing != null) {
            return verifyLateRefundReplay(existing, lockedOrder.id(), requestHash, now);
        }
        String refundNo = "REF-" + UUID.randomUUID();
        RefundClaim claim = claimLateRefund(refundNo, lockedPayment.userId(), lockedOrder.id(),
                lockedPayment.id(), amount, LATE_REFUND_REASON, key, requestHash, now);
        if (!claim.inserted()) {
            return claim.existing();
        }
        refundMetrics.state(RefundStatus.REQUESTED);
        return new Refund(claim.refundId(), refundNo, lockedPayment.userId(), lockedOrder.id(),
                lockedPayment.id(), amount, LATE_REFUND_REASON, RefundStatus.REQUESTED, key, null,
                null, now, requestHash, null, null, 0, now, null, null, null, null, null);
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
        refundMetrics.legacyNullReplay("refund");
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
        refundMetrics.legacyNullReplay("late-refund");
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

    public List<Refund> listByUser(long userId) {
        return refunds.listByUser(userId);
    }

    public RefundPage searchAdmin(Long userId, Long orderId, Long paymentId, String status,
                                  LocalDateTime from, LocalDateTime to, int page, int size) {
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
        List<Refund> items = refunds.searchAdmin(userId, orderId, paymentId, normalized,
                from, to, size, (long) page * size);
        return new RefundPage(items, page, size, total);
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        try {
            return RefundStatus.valueOf(status.trim().toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("非法退款状态: " + status);
        }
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

    private record RefundClaim(boolean inserted, Refund existing, long refundId) {
    }

    private record CreateOutcome(Refund refund, boolean created) {
    }
}
