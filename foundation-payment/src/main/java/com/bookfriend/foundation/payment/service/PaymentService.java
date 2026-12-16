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
import com.bookfriend.foundation.payment.channel.ChannelNotifyUrlResolver;
import com.bookfriend.foundation.payment.channel.ChannelPayment;
import com.bookfriend.foundation.payment.channel.ConfirmPaymentCommand;
import com.bookfriend.foundation.payment.channel.CreatePaymentCommand;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.domain.PaymentPage;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

@Service
public class PaymentService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int STALE_BATCH = 200;
    private static final int STALE_MAX_BATCHES = 100;
    private static final long CALLBACK_POLL_INTERVAL_MS = 25L;

    private final PaymentMapper payments;
    private final RefundService refunds;
    private final OrderService orders;
    private final WalletService wallet;
    private final OutboxWriter outbox;
    private final AuditService audit;
    private final MeterRegistry metrics;
    private final LegacyHashPolicy legacyHashPolicy;
    private final DeadlockRetryTemplate retry;
    private final Clock clock;
    private final PaymentChannelClient channel;
    private final ChannelNotifyUrlResolver notifyUrls;
    private final int timeoutMinutes;
    private final long callbackWaitMs;
    private final int syncBatchSize;
    private final long syncPollMs;

    public PaymentService(PaymentMapper payments, RefundService refunds, OrderService orders,
                          WalletService wallet, OutboxWriter outbox, AuditService audit,
                          MeterRegistry metrics, LegacyHashPolicy legacyHashPolicy,
                          PlatformTransactionManager transactionManager, Clock clock,
                          PaymentChannelClient channel, ChannelNotifyUrlResolver notifyUrls,
                          @Value("${bookfriend.payment.timeout-minutes:15}") int timeoutMinutes,
                          @Value("${bookfriend.payment.callback-wait-ms:2000}") long callbackWaitMs,
                          @Value("${bookfriend.payment.channel-sync.batch-size:50}")
                          int syncBatchSize,
                          @Value("${bookfriend.payment.channel-sync.poll-ms:5000}") long syncPollMs) {
        this.payments = payments;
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
        this.channel = channel;
        this.notifyUrls = notifyUrls;
        this.timeoutMinutes = Math.max(0, timeoutMinutes);
        this.callbackWaitMs = Math.max(0L, callbackWaitMs);
        this.syncBatchSize = Math.max(1, syncBatchSize);
        this.syncPollMs = Math.max(1000L, syncPollMs);
    }

    public Payment pay(long userId, long orderId, String idempotencyKey) {
        IntentOutcome outcome = createOrReuseIntent(userId, orderId, idempotencyKey,
                "payment.pay", "payment.pay");
        Payment payment = outcome.payment();
        if (!isActive(payment.status())) {
            if (payment.status() == PaymentStatus.SUCCEEDED) {
                return payment;
            }
            Order order = orders.get(payment.orderId());
            if (order == null) {
                throw new OrderExceptions.OrderNotFoundException("订单不存在");
            }
            if (order.status() != OrderStatus.PENDING_PAYMENT) {
                throw new PaymentExceptions.PaymentConflictException("订单状态不允许支付");
            }
            return payment;
        }
        return confirm(userId, payment.paymentNo(), "SUCCESS", null);
    }

    public Payment createIntent(long userId, long orderId, String idempotencyKey) {
        return createOrReuseIntent(userId, orderId, idempotencyKey, "payment.intent",
                "payment.createIntent").payment();
    }

    public Payment confirmMock(long userId, String paymentNo) {
        return confirm(userId, paymentNo, "SUCCESS", null);
    }

    public Payment confirmMock(long userId, String paymentNo, String result, String reason) {
        return confirm(userId, paymentNo, result, reason);
    }

    private Payment confirm(long userId, String paymentNo, String result, String reason) {
        String normalized = normalizeConfirmResult(result);
        Payment prepared = retry.execute("payment.confirm.prepare",
                () -> prepareConfirm(userId, paymentNo));
        if (prepared.status() == PaymentStatus.SUCCEEDED) {
            return prepared;
        }
        Payment ensured;
        try {
            ensured = ensureChannelPayment(prepared);
        } catch (RuntimeException error) {
            if (prepared.status() == PaymentStatus.PAYING) {
                revertPaying(prepared);
            }
            throw error;
        }
        if (!isActive(ensured.status())) {
            return ensured;
        }
        if (ensured.channelPaymentNo() == null || ensured.channelPaymentNo().isBlank()) {
            throw new PaymentExceptions.PaymentChannelUnavailableException(
                    "支付渠道暂不可用，请稍后重试");
        }
        ChannelPayment channelPayment;
        try {
            channelPayment = channel.confirmPayment(ensured.channelPaymentNo(),
                    new ConfirmPaymentCommand(normalized, reason));
        } catch (PaymentChannelException error) {
            if (error.kind() == PaymentChannelException.Kind.REJECTED) {
                throw new PaymentExceptions.PaymentConflictException("支付渠道不允许当前支付操作");
            }
            throw new PaymentExceptions.PaymentChannelUnavailableException(
                    "支付渠道暂不可用，请稍后重试");
        }
        if (channelPayment != null && channelPayment.status() != null) {
            try {
                retry.execute("payment.confirm.meta", () -> {
                    LocalDateTime now = LocalDateTime.now(clock);
                    Payment current = payments.findByPaymentNo(paymentNo);
                    if (current != null && isActive(current.status())) {
                        payments.updateChannelState(current.id(), channelPayment.payUrl(),
                                channelPayment.expireAt(), channelPayment.status(), now);
                    }
                    return null;
                });
            } catch (RuntimeException ignored) {
                metrics.counter("payment_channel_meta_update_failed_total").increment();
            }
        }
        return awaitTerminal(paymentNo);
    }

    private Payment prepareConfirm(long userId, String paymentNo) {
        LocalDateTime now = LocalDateTime.now(clock);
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
        if (order.status() != OrderStatus.PENDING_PAYMENT) {
            throw new PaymentExceptions.PaymentConflictException("订单状态不允许支付");
        }
        if (locked.status() == PaymentStatus.INITIATED) {
            payments.markPaying(locked.id(), now);
            locked = payments.lockByPaymentNo(paymentNo);
        }
        return locked;
    }

    private void revertPaying(Payment payment) {
        try {
            retry.execute("payment.confirm.revert", () -> {
                LocalDateTime now = LocalDateTime.now(clock);
                Order order = orders.lockById(payment.orderId());
                if (order == null) {
                    return null;
                }
                if (order.status() == OrderStatus.PENDING_PAYMENT) {
                    payments.revertPayingToInitiated(payment.id(), now);
                } else {
                    payments.markClosedIfActive(payment.id(), now);
                }
                return null;
            });
        } catch (RuntimeException error) {
            metrics.counter("payment_confirm_revert_total", "result", "FAILED").increment();
        }
    }

    private Payment awaitTerminal(String paymentNo) {
        long deadline = System.nanoTime() + callbackWaitMs * 1_000_000L;
        Payment current = payments.findByPaymentNo(paymentNo);
        while (current != null && isActive(current.status())
                && System.nanoTime() < deadline) {
            try {
                Thread.sleep(CALLBACK_POLL_INTERVAL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
            current = payments.findByPaymentNo(paymentNo);
        }
        if (current == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        return current;
    }

    private IntentOutcome createOrReuseIntent(long userId, long orderId, String idempotencyKey,
                                              String hashTag, String operation) {
        String key = requireKey(idempotencyKey);
        String requestHash = RequestFingerprint.of(hashTag, orderId);
        IntentOutcome outcome = retry.execute(operation + ".local", () -> {
            LocalDateTime now = LocalDateTime.now(clock);
            Payment existing = payments.findByUserAndKey(userId, key);
            if (existing != null) {
                verifyPaymentReplay(existing, orderId, requestHash, now);
                return new IntentOutcome(existing, false);
            }
            Order order = lockPayableOrder(userId, orderId);
            Payment raced = payments.findForShareByUserAndKey(userId, key);
            if (raced != null) {
                verifyPaymentReplay(raced, orderId, requestHash, now);
                return new IntentOutcome(raced, false);
            }
            requireNoActivePayment(order.id());
            return new IntentOutcome(insertIntent(order, userId, key, requestHash, now), true);
        });
        return new IntentOutcome(ensureChannelPayment(outcome.payment()), outcome.created());
    }

    private Payment ensureChannelPayment(Payment payment) {
        Payment current = payments.findByPaymentNo(payment.paymentNo());
        if (current == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        if (!isActive(current.status()) || current.channelPaymentNo() != null) {
            return current;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        CreatePaymentCommand command = new CreatePaymentCommand(current.paymentNo(),
                current.amountCents(), "order:" + current.orderId(),
                current.createdAt().plusMinutes(timeoutMinutes), notifyUrls.resolve());
        ChannelPayment created;
        try {
            created = channel.createPayment(command);
        } catch (PaymentChannelException error) {
            if (error.kind() == PaymentChannelException.Kind.REJECTED) {
                markChannelRejected(current, error, now);
                throw new PaymentExceptions.PaymentConflictException("支付渠道拒绝创建支付单");
            }
            ChannelPayment recovered = queryByMerchantQuietly(current.paymentNo());
            if (recovered != null) {
                created = recovered;
            } else {
                markChannelUnknown(current.id(), now);
                throw new PaymentExceptions.PaymentChannelUnavailableException(
                        "支付渠道暂不可用，请稍后重试");
            }
        }
        if (created == null || created.channelPaymentNo() == null
                || created.channelPaymentNo().isBlank()) {
            markChannelUnknown(current.id(), now);
            throw new PaymentExceptions.PaymentChannelUnavailableException(
                    "支付渠道未返回渠道支付单号");
        }
        if (!current.paymentNo().equals(created.merchantPaymentNo())) {
            markChannelUnknown(current.id(), now);
            throw new PaymentExceptions.PaymentChannelUnavailableException(
                    "支付渠道返回的商户支付单号不一致");
        }
        Payment saved = saveChannelIntent(current, created, now);
        if ("PAID".equals(created.status()) || "FAILED".equals(created.status())) {
            return applyChannelPaymentState(saved.paymentNo(), created);
        }
        return saved;
    }

    private Payment saveChannelIntent(Payment payment, ChannelPayment created, LocalDateTime now) {
        LocalDateTime expireAt = created.expireAt() != null
                ? created.expireAt() : payment.createdAt().plusMinutes(timeoutMinutes);
        String channelStatus = created.status() == null ? "INITIATED" : created.status();
        return retry.execute("payment.channelIntent.save", () -> {
            payments.updateChannelIntent(payment.id(), created.channelPaymentNo(),
                    created.payUrl(), expireAt, channelStatus, now);
            return payments.findByPaymentNo(payment.paymentNo());
        });
    }

    private void markChannelUnknown(long paymentId, LocalDateTime now) {
        retry.execute("payment.channelUnknown", () -> {
            payments.updateChannelState(paymentId, null, null, "UNKNOWN", now);
            return null;
        });
    }

    private void markChannelRejected(Payment payment, PaymentChannelException error,
                                     LocalDateTime now) {
        retry.execute("payment.channelReject", () -> {
            Order order = orders.lockById(payment.orderId());
            if (order == null) {
                throw new OrderExceptions.OrderNotFoundException("订单不存在");
            }
            Payment locked = payments.lockByPaymentNo(payment.paymentNo());
            if (locked == null) {
                throw new PaymentExceptions.PaymentNotFoundException();
            }
            if (isActive(locked.status())) {
                payments.markFailed(locked.id(), truncate("CHANNEL_REJECTED"), now);
                payments.markChannelRejected(locked.id(), now);
                outbox.append("payment", locked.id(), "payment.failed",
                        "{\"paymentNo\":\"" + locked.paymentNo() + "\",\"orderId\":"
                                + payment.orderId() + "}", now);
                audit.append("SYSTEM", 0, "PAYMENT_CHANNEL_REJECTED", "order",
                        payment.orderId(), "{\"paymentNo\":\"" + locked.paymentNo() + "\"}");
                metrics.counter("payment_channel_rejected_total").increment();
            }
            return null;
        });
    }

    private ChannelPayment queryByMerchantQuietly(String merchantPaymentNo) {
        try {
            return channel.queryPaymentByMerchantNo(merchantPaymentNo);
        } catch (PaymentChannelException error) {
            return null;
        }
    }

    public Payment syncFromChannel(String paymentNo) {
        Payment payment = payments.findByPaymentNo(paymentNo);
        if (payment == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        try {
            Payment result;
            if (payment.channelPaymentNo() == null) {
                if (!isActive(payment.status())) {
                    return payment;
                }
                result = ensureChannelPayment(payment);
            } else {
                ChannelPayment state = channel.queryPayment(payment.channelPaymentNo());
                if (state == null) {
                    state = channel.queryPaymentByMerchantNo(payment.paymentNo());
                }
                if (state == null) {
                    metrics.counter("payment_channel_sync_total", "result", "NOT_FOUND")
                            .increment();
                    return payments.findByPaymentNo(paymentNo);
                }
                result = applyChannelPaymentState(paymentNo, state);
            }
            metrics.counter("payment_channel_sync_total", "result", "SUCCESS").increment();
            return result;
        } catch (PaymentExceptions.PaymentChannelUnavailableException
                 | PaymentExceptions.PaymentConflictException unavailable) {
            metrics.counter("payment_channel_sync_total", "result", "UNAVAILABLE").increment();
            return payments.findByPaymentNo(paymentNo);
        } catch (PaymentChannelException error) {
            metrics.counter("payment_channel_sync_total", "result", error.kind().name())
                    .increment();
            return payments.findByPaymentNo(paymentNo);
        } catch (PaymentExceptions.PaymentNotFoundException missing) {
            throw missing;
        } catch (RuntimeException error) {
            metrics.counter("payment_channel_sync_total", "result", "ERROR").increment();
            return payments.findByPaymentNo(paymentNo);
        }
    }

    public int syncChannelPayments() {
        LocalDateTime now = LocalDateTime.now(clock);
        int processed = 0;
        List<Long> createIds = payments.findChannelCreateCandidateIds(
                now.minusSeconds(3), syncBatchSize);
        for (Long id : createIds) {
            Payment payment = payments.findById(id);
            if (payment == null) {
                continue;
            }
            try {
                syncFromChannel(payment.paymentNo());
                processed++;
            } catch (RuntimeException error) {
                metrics.counter("payment_channel_sync_total", "result", "ERROR").increment();
            }
        }
        List<Long> syncIds = payments.findChannelSyncCandidateIds(
                now.minusNanos(syncPollMs * 1_000_000L), syncBatchSize);
        for (Long id : syncIds) {
            Payment payment = payments.findById(id);
            if (payment == null) {
                continue;
            }
            try {
                syncFromChannel(payment.paymentNo());
                processed++;
            } catch (RuntimeException error) {
                metrics.counter("payment_channel_sync_total", "result", "ERROR").increment();
            }
        }
        return processed;
    }

    private Payment applyChannelPaymentState(String paymentNo, ChannelPayment state) {
        return retry.execute("payment.channelSync.apply", () -> {
            LocalDateTime now = LocalDateTime.now(clock);
            Payment snapshot = payments.findByPaymentNo(paymentNo);
            if (snapshot == null) {
                throw new PaymentExceptions.PaymentNotFoundException();
            }
            String channelStatus = state.status();
            if ("PAID".equals(channelStatus)) {
                Order order = orders.lockById(snapshot.orderId());
                if (order == null) {
                    throw new OrderExceptions.OrderNotFoundException("订单不存在");
                }
                Payment locked = payments.lockByPaymentNo(paymentNo);
                if (locked == null) {
                    throw new PaymentExceptions.PaymentNotFoundException();
                }
                if (locked.status() == PaymentStatus.SUCCEEDED) {
                    if (!Objects.equals(locked.externalTxnId(), state.externalTxnId())) {
                        throw new PaymentExceptions.PaymentConflictException("支付流水不一致");
                    }
                    payments.updateChannelState(locked.id(), state.payUrl(), state.expireAt(),
                            "PAID", now);
                    return payments.findByPaymentNo(paymentNo);
                }
                if (state.externalTxnId() == null || state.externalTxnId().isBlank()) {
                    throw new PaymentExceptions.PaymentConflictException(
                            "渠道支付成功但缺少渠道流水号");
                }
                Applied applied = applySuccess(order, locked, state.externalTxnId(), now);
                return applied.payment();
            }
            if ("FAILED".equals(channelStatus)) {
                Order order = orders.lockById(snapshot.orderId());
                if (order == null) {
                    throw new OrderExceptions.OrderNotFoundException("订单不存在");
                }
                Payment locked = payments.lockByPaymentNo(paymentNo);
                if (locked == null) {
                    throw new PaymentExceptions.PaymentNotFoundException();
                }
                if (isActive(locked.status())) {
                    Applied failed = applyFailure(order, locked,
                            state.failReason() == null ? "CHANNEL_FAILED" : state.failReason(), now);
                    return failed.payment();
                }
                payments.updateChannelState(locked.id(), state.payUrl(), state.expireAt(),
                        "FAILED", now);
                return payments.findByPaymentNo(paymentNo);
            }
            if ("EXPIRED".equals(channelStatus)) {
                Order order = orders.lockById(snapshot.orderId());
                if (order == null) {
                    throw new OrderExceptions.OrderNotFoundException("订单不存在");
                }
                Payment locked = payments.lockByPaymentNo(paymentNo);
                if (locked == null) {
                    throw new PaymentExceptions.PaymentNotFoundException();
                }
                if (isActive(locked.status())) {
                    if (payments.markExpiredByChannel(locked.id(), now) > 0) {
                        metrics.counter("payment_expired_total").increment();
                    }
                } else {
                    payments.updateChannelState(locked.id(), state.payUrl(), state.expireAt(),
                            "EXPIRED", now);
                }
                return payments.findByPaymentNo(paymentNo);
            }
            Order order = orders.lockById(snapshot.orderId());
            if (order == null) {
                throw new OrderExceptions.OrderNotFoundException("订单不存在");
            }
            Payment locked = payments.lockByPaymentNo(paymentNo);
            if (locked == null) {
                throw new PaymentExceptions.PaymentNotFoundException();
            }
            if (isActive(locked.status())) {
                payments.updateChannelState(locked.id(), state.payUrl(), state.expireAt(),
                        channelStatus == null ? "INITIATED" : channelStatus, now);
                if (order.status() != OrderStatus.PENDING_PAYMENT) {
                    if (payments.markClosedIfActive(locked.id(), now) > 0) {
                        metrics.counter("payment_closed_total").increment();
                    }
                } else if (locked.status() == PaymentStatus.PAYING
                        && (channelStatus == null || "INITIATED".equalsIgnoreCase(channelStatus))) {
                    if (payments.revertPayingToInitiated(locked.id(), now) > 0) {
                        metrics.counter("payment_channel_confirm_not_started_total").increment();
                    }
                }
            }
            return payments.findByPaymentNo(paymentNo);
        });
    }

    public CallbackResult applyVerifiedCallback(PaymentCallbackRecord callback) {
        if (callback == null) {
            throw new IllegalArgumentException("回调参数为空");
        }
        CallbackCommand command = new CallbackCommand(callback.paymentNo(),
                callback.externalTxnId(), callback.amountCents() == null ? 0L
                : callback.amountCents(), callback.callbackStatus(), callback.reason());
        validateCallback(command, callback.payloadSha256());
        String status = normalizeCallbackStatus(command.status());
        LocalDateTime now = LocalDateTime.now(clock);
        Payment existingPayment = payments.findByPaymentNo(command.paymentNo());
        if (existingPayment == null) {
            throw new PaymentExceptions.PaymentNotFoundException();
        }
        if (callback.applied()) {
            return new CallbackResult(existingPayment, true, false, null);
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
        if (existingPayment.amountCents() != command.amountCents()) {
            throw new PaymentExceptions.PaymentConflictException("回调金额不一致");
        }
        if (locked.status() == PaymentStatus.SUCCEEDED) {
            if ("FAILED".equals(status)) {
                metrics.counter("payment_callback_duplicate_total").increment();
                return new CallbackResult(locked, true, false, null);
            }
            if (!Objects.equals(locked.externalTxnId(), command.externalTxnId())) {
                throw new PaymentExceptions.PaymentConflictException("支付流水不一致");
            }
            metrics.counter("payment_callback_duplicate_total").increment();
            return new CallbackResult(locked, true, false, null);
        }
        if ("FAILED".equals(status)) {
            if (isActive(locked.status())) {
                Applied failed = applyFailure(order, locked, command.reason(), now);
                return new CallbackResult(failed.payment(), false, false, null);
            }
            metrics.counter("payment_callback_duplicate_total").increment();
            return new CallbackResult(locked, true, false, null);
        }
        Applied applied;
        try {
            applied = applySuccess(order, locked, command.externalTxnId(), now);
        } catch (DuplicateKeyException duplicate) {
            throw new PaymentExceptions.PaymentConflictException("支付流水号重复");
        }
        metrics.counter("payment_callback_total", "result",
                applied.lateRefund() ? "late_refund" : "success").increment();
        return new CallbackResult(applied.payment(), false, applied.lateRefund(),
                applied.refundNo());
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
        int updated;
        try {
            updated = active
                    ? payments.markSucceeded(lockedPayment.id(), externalTxnId, now)
                    : payments.markLateSucceeded(lockedPayment.id(), externalTxnId, now);
        } catch (DuplicateKeyException duplicate) {
            throw new PaymentExceptions.PaymentConflictException("支付流水号重复");
        }
        if (updated == 0) {
            Payment current = payments.findByPaymentNo(lockedPayment.paymentNo());
            if (current != null && current.status() == PaymentStatus.SUCCEEDED
                    && Objects.equals(current.externalTxnId(), externalTxnId)) {
                return new Applied(current, false, null);
            }
            throw new PaymentExceptions.PaymentConflictException("支付单状态异常");
        }
        payments.updateChannelState(lockedPayment.id(), null, null, "PAID", now);
        if (order.status() == OrderStatus.PENDING_PAYMENT) {
            try {
                orders.markPaid(order.id());
            } catch (OrderExceptions.OrderStateConflictException error) {
                throw new PaymentExceptions.PaymentConflictException("订单已被关闭或已支付");
            }
            int closedOthers = payments.closeOtherActiveForOrder(order.id(), lockedPayment.id(),
                    now);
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

    private Applied applyFailure(Order order, Payment lockedPayment, String reason,
                                 LocalDateTime now) {
        int updated = payments.markFailed(lockedPayment.id(), truncate(reason), now);
        if (updated == 0) {
            Payment current = payments.findByPaymentNo(lockedPayment.paymentNo());
            if (current != null && current.status() == PaymentStatus.SUCCEEDED) {
                return new Applied(current, false, null);
            }
            if (current != null && current.status() == PaymentStatus.FAILED) {
                return new Applied(current, false, null);
            }
            throw new PaymentExceptions.PaymentConflictException("支付单状态异常");
        }
        payments.updateChannelState(lockedPayment.id(), null, null, "FAILED", now);
        outbox.append("payment", lockedPayment.id(), "payment.failed",
                "{\"paymentNo\":\"" + lockedPayment.paymentNo() + "\",\"orderId\":"
                        + order.id() + "}", now);
        audit.append("SYSTEM", 0, "PAYMENT_FAILED", "order", order.id(),
                "{\"paymentNo\":\"" + lockedPayment.paymentNo() + "\"}");
        metrics.counter("payment_callback_failed_total").increment();
        return new Applied(payments.findByPaymentNo(lockedPayment.paymentNo()), false, null);
    }

    private Applied compensateLatePayment(Order order, Payment payment, LocalDateTime now) {
        wallet.postPaymentSuccess(payment.userId(), payment.paymentNo(), order.id(),
                payment.amountCents(), "pay:" + payment.paymentNo(), now);
        Refund refund = refunds.requestLateRefund(order, payment, now);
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

    private static String normalizeConfirmResult(String result) {
        if (result == null || result.isBlank()) {
            return "SUCCESS";
        }
        String normalized = result.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"SUCCESS".equals(normalized) && !"FAILED".equals(normalized)) {
            throw new IllegalArgumentException("非法支付结果: " + result);
        }
        return normalized;
    }

    private static String normalizeCallbackStatus(String status) {
        String normalized = status == null ? "" : status.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"SUCCESS".equals(normalized) && !"FAILED".equals(normalized)) {
            throw new IllegalArgumentException("非法回调的状态: " + status);
        }
        return normalized;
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

    private record IntentOutcome(Payment payment, boolean created) {
    }
}
