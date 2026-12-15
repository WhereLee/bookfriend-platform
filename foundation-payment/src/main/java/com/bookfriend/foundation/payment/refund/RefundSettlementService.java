package com.bookfriend.foundation.payment.refund;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.common.tx.DeadlockRetryTemplate;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

@Service
public class RefundSettlementService implements RefundSuccessApplier {

    private static final Logger log = LoggerFactory.getLogger(RefundSettlementService.class);

    public static final String LATE_PAYMENT_REASON = "LATE_PAYMENT_AUTO_REFUND";

    private final RefundMapper refunds;
    private final PaymentMapper payments;
    private final OrderService orders;
    private final WalletService wallet;
    private final AuditService audit;
    private final OutboxWriter outbox;
    private final RefundMetrics metrics;
    private final DeadlockRetryTemplate retry;
    private final Clock clock;

    public RefundSettlementService(RefundMapper refunds, PaymentMapper payments,
                                   OrderService orders, WalletService wallet, AuditService audit,
                                   OutboxWriter outbox, RefundMetrics metrics,
                                   PlatformTransactionManager transactionManager, Clock clock) {
        this.refunds = refunds;
        this.payments = payments;
        this.orders = orders;
        this.wallet = wallet;
        this.audit = audit;
        this.outbox = outbox;
        this.metrics = metrics;
        this.retry = new DeadlockRetryTemplate(transactionManager, 5,
                (operation, error) -> metrics.deadlockRetry(operation));
        this.clock = clock;
    }

    @Override
    public Refund applyRefundSuccess(String refundNo, String channelRefundNo,
                                     LocalDateTime completedAt, LocalDateTime now) {
        if (refundNo == null || refundNo.isBlank()) {
            throw new IllegalArgumentException("退款单号为空");
        }
        LocalDateTime effectiveNow = now == null ? LocalDateTime.now(clock) : now;
        LocalDateTime effectiveCompletedAt = completedAt == null ? effectiveNow : completedAt;
        return retry.execute("refund.applySuccess",
                () -> apply(refundNo, channelRefundNo, effectiveCompletedAt, effectiveNow));
    }

    private Refund apply(String refundNo, String channelRefundNo, LocalDateTime completedAt,
                         LocalDateTime now) {
        Refund snapshot = refunds.findByRefundNo(refundNo);
        if (snapshot == null) {
            throw new PaymentExceptions.RefundNotFoundException();
        }
        Order order = orders.lockById(snapshot.orderId());
        Payment lockedPayment = payments.lockById(snapshot.paymentId());
        if (lockedPayment == null) {
            throw new PaymentExceptions.RefundConflictException("退款对应支付单不存在");
        }
        Refund refund = refunds.lockByRefundNo(refundNo);
        if (refund == null) {
            throw new PaymentExceptions.RefundNotFoundException();
        }
        if (refund.status() == RefundStatus.SUCCEEDED) {
            return refund;
        }
        boolean correctedFromFailed = refund.status() == RefundStatus.FAILED;
        if (correctedFromFailed) {
            metrics.failedToSucceeded();
            log.error("refund corrected from FAILED to SUCCEEDED refundNo={} orderId={} failedReason={}",
                    refundNo, refund.orderId(), refund.failedReason());
        }
        Payment primaryPayment = payments.findSucceededByOrderForShare(refund.orderId());
        boolean primary = primaryPayment != null && primaryPayment.id() == refund.paymentId();
        boolean autoLateRefund = LATE_PAYMENT_REASON.equals(refund.reason());
        boolean eligibleForOrderEffects = !autoLateRefund && primary;
        WalletAccount account = wallet.lockAccount(refund.userId());
        CreditLot lot = wallet.lockLotByOrder(refund.orderId());
        long totalRefundedAfter = lockedPayment.refundedCents() + refund.amountCents();
        if (payments.addRefunded(refund.paymentId(), refund.amountCents(), now) == 0) {
            metrics.overRefund();
            log.error("refund over-refund conflict refundNo={} paymentId={} refundedCents={} amountCents={}",
                    refundNo, refund.paymentId(), lockedPayment.refundedCents(),
                    refund.amountCents());
            throw new PaymentExceptions.RefundConflictException("退款金额超过支付金额");
        }
        wallet.postPaymentRefund(refund.userId(), refundNo, refund.orderId(), refund.amountCents(),
                "refund:" + refundNo, now);
        long clawCredits = 0;
        long clawShortfall = 0;
        String lastError = null;
        boolean everFulfilled = order != null
                && (order.status() == OrderStatus.FULFILLED || order.fulfilledAt() != null);
        long totalCreditsIssued = 0;
        if (eligibleForOrderEffects && everFulfilled) {
            OrderItem item = orders.item(refund.orderId());
            totalCreditsIssued = item == null ? 0 : item.tokenAmount() * order.quantity();
        }
        if (eligibleForOrderEffects && everFulfilled && totalCreditsIssued > 0
                && order.amountCents() > 0) {
            long targetClawed = multiplyDivideCeil(totalRefundedAfter, totalCreditsIssued,
                    order.amountCents());
            long alreadyClawed = lot == null ? 0 : lot.refundedCredits();
            long desired = Math.max(0, targetClawed - alreadyClawed);
            if (desired > 0) {
                if (lot == null) {
                    clawShortfall = desired;
                    lastError = "CLAW_LOT_MISSING desired=" + desired;
                    metrics.clawInsufficient();
                    log.error("refund claw lot missing refundNo={} orderId={} desired={}", refundNo,
                            refund.orderId(), desired);
                } else {
                    long lotRemaining = Math.max(0, lot.remaining());
                    long available = account == null ? 0
                            : Math.max(0, account.availableCredits());
                    long recoverable = Math.min(lotRemaining, available);
                    clawCredits = Math.min(desired, recoverable);
                    if (clawCredits > 0) {
                        wallet.refundCreditsFromLot(refund.userId(), refund.orderId(), refundNo,
                                clawCredits, now);
                    }
                    if (clawCredits < desired) {
                        clawShortfall = desired - clawCredits;
                        lastError = "CLAW_INSUFFICIENT desired=" + desired + " clawed=" + clawCredits
                                + " lotRemaining=" + lotRemaining + " accountAvailable=" + available;
                        metrics.clawInsufficient();
                        log.error("refund claw insufficient refundNo={} orderId={} desired={} clawed={} shortfall={} lotRemaining={} accountAvailable={}",
                                refundNo, refund.orderId(), desired, clawCredits, clawShortfall,
                                lotRemaining, available);
                    }
                }
            }
        }
        boolean markOrderRefunded = eligibleForOrderEffects && order != null
                && (order.status() == OrderStatus.PAID || order.status() == OrderStatus.FULFILLED)
                && totalRefundedAfter == lockedPayment.amountCents();
        if (markOrderRefunded) {
            orders.markRefunded(refund.orderId());
        }
        String correction = correctedFromFailed
                ? "CORRECTED_FROM_FAILED" + (refund.failedReason() == null
                || refund.failedReason().isBlank() ? "" : ":" + refund.failedReason())
                : null;
        String storedLastError = joinErrors(lastError, correction);
        int updated = refunds.markSuccess(refund.id(), channelRefundNo, completedAt, completedAt,
                storedLastError, now);
        if (updated == 0) {
            Refund current = refunds.lockByRefundNo(refundNo);
            if (current != null && current.status() == RefundStatus.SUCCEEDED) {
                return current;
            }
            throw new PaymentExceptions.RefundConflictException("退款状态异常");
        }
        if (outbox != null) {
            outbox.append("refund", refund.id(), "refund.succeeded",
                    "{\"refundNo\":\"" + refundNo + "\",\"orderId\":" + refund.orderId()
                            + ",\"amountCents\":" + refund.amountCents() + "}", now);
        }
        StringBuilder detail = new StringBuilder("{\"refundNo\":\"").append(refundNo)
                .append("\",\"amount_cents\":").append(refund.amountCents())
                .append(",\"claw_credits\":").append(clawCredits);
        if (correctedFromFailed) {
            detail.append(",\"corrected_from_failed\":true");
        }
        if (clawShortfall > 0) {
            detail.append(",\"claw_shortfall\":").append(clawShortfall);
        }
        detail.append("}");
        audit.append("USER", refund.userId(), "ORDER_REFUND", "order", refund.orderId(),
                detail.toString());
        metrics.state(RefundStatus.SUCCEEDED);
        return refunds.findByRefundNo(refundNo);
    }

    private static String joinErrors(String first, String second) {
        if (first == null || first.isBlank()) {
            return second;
        }
        if (second == null || second.isBlank()) {
            return first;
        }
        return first + "; " + second;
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
}
