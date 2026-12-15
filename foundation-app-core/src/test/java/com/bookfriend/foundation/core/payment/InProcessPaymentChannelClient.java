package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxWorker;
import com.bookfriend.foundation.payment.channel.ChannelCallbackDeliverySnapshot;
import com.bookfriend.foundation.payment.channel.ChannelPayment;
import com.bookfriend.foundation.payment.channel.ChannelPaymentSnapshot;
import com.bookfriend.foundation.payment.channel.ChannelReconPage;
import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.channel.ChannelRefundSnapshot;
import com.bookfriend.foundation.payment.channel.ConfirmPaymentCommand;
import com.bookfriend.foundation.payment.channel.CreatePaymentCommand;
import com.bookfriend.foundation.payment.channel.CreateRefundCommand;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;

public class InProcessPaymentChannelClient implements PaymentChannelClient {

    public enum RefundBehavior {
        INSTANT_SUCCESS,
        PROCESSING,
        DELAYED_SUCCESS,
        FAILED,
        UNKNOWN_RECOVER_BY_QUERY,
        UNKNOWN_RECOVER_BY_RETRY,
        UNAVAILABLE
    }

    private static final String PAY_URL_BASE = "http://inprocess.mockpay";
    private static final long DEFAULT_REFUND_DELAY_MS = 100L;
    private static final int MAX_RECON_LIMIT = 200;

    private final Clock clock;
    private final PaymentCallbackIntakeService intake;
    private final ObjectProvider<PaymentCallbackInboxWorker> inboxWorkers;
    private final String callbackSecret;
    private final Object lock = new Object();
    private final Map<String, StoredPayment> paymentsByMerchant = new ConcurrentHashMap<>();
    private final Map<String, String> merchantByChannel = new ConcurrentHashMap<>();
    private final Map<String, StoredRefund> refundsByMerchant = new ConcurrentHashMap<>();
    private final Map<String, String> merchantByChannelRefund = new ConcurrentHashMap<>();
    private final Map<String, LocalDateTime> refundCompleteAt = new ConcurrentHashMap<>();
    private final Map<String, List<PendingCallback>> pendingCallbacks = new ConcurrentHashMap<>();
    private final Map<String, PendingCallback> lastDelivered = new ConcurrentHashMap<>();
    private final List<ChannelCallbackDeliverySnapshot> deliveries = new CopyOnWriteArrayList<>();
    private final AtomicLong paymentSequence = new AtomicLong();
    private final AtomicLong refundSequence = new AtomicLong();
    private final AtomicLong callbackSequence = new AtomicLong();

    private volatile boolean paymentCallbacksEnabled = true;
    private volatile int duplicateCallbacks = 0;
    private volatile RefundBehavior refundBehavior = RefundBehavior.INSTANT_SUCCESS;
    private volatile long refundCompletionDelayMs = DEFAULT_REFUND_DELAY_MS;
    private volatile boolean channelUnavailable = false;
    private volatile RuntimeException lastCallbackError;
    private final Set<String> attemptedRefundCreates = ConcurrentHashMap.newKeySet();

    public InProcessPaymentChannelClient(Clock clock, PaymentCallbackIntakeService intake,
                                         ObjectProvider<PaymentCallbackInboxWorker> inboxWorkers,
                                         String callbackSecret) {
        this.clock = clock;
        this.intake = intake;
        this.inboxWorkers = inboxWorkers;
        this.callbackSecret = callbackSecret == null ? "" : callbackSecret;
    }

    @Override
    public ChannelPayment createPayment(CreatePaymentCommand command) {
        requireAvailable();
        if (command == null || command.merchantPaymentNo() == null
                || command.merchantPaymentNo().isBlank() || command.amountCents() <= 0) {
            throw rejected("支付单参数不合法", 400);
        }
        synchronized (lock) {
            StoredPayment existing = paymentsByMerchant.get(command.merchantPaymentNo());
            if (existing != null) {
                ChannelPayment payment = existing.payment();
                if (payment.amountCents() != command.amountCents()
                        || !sameMillis(payment.expireAt(), command.expireAt())) {
                    throw rejected("幂等键冲突：支付单参数不一致", 409);
                }
                return payment;
            }
            String channelPaymentNo = "MPAY-" + compactId();
            LocalDateTime now = now();
            LocalDateTime expireAt = command.expireAt() == null
                    ? now.plusMinutes(15) : truncate(command.expireAt());
            ChannelPayment payment = new ChannelPayment(channelPaymentNo,
                    command.merchantPaymentNo(), command.amountCents(), "INITIATED",
                    PAY_URL_BASE + "/mockpay/cashier/" + channelPaymentNo, expireAt, null, null,
                    null, now, now);
            paymentsByMerchant.put(command.merchantPaymentNo(),
                    new StoredPayment(paymentSequence.incrementAndGet(), payment));
            merchantByChannel.put(channelPaymentNo, command.merchantPaymentNo());
            return payment;
        }
    }

    @Override
    public ChannelPayment confirmPayment(String channelPaymentNo, ConfirmPaymentCommand command) {
        requireAvailable();
        String result = command == null || command.result() == null
                ? "SUCCESS" : command.result().trim().toUpperCase(Locale.ROOT);
        if (!"SUCCESS".equals(result) && !"FAILED".equals(result)) {
            throw rejected("非法支付结果: " + (command == null ? null : command.result()), 400);
        }
        PendingCallback pending = null;
        ChannelPayment updated;
        synchronized (lock) {
            StoredPayment stored = findStoredPaymentByChannel(channelPaymentNo);
            if (stored == null) {
                throw rejected("渠道支付单不存在", 404);
            }
            ChannelPayment current = stored.payment();
            LocalDateTime now = now();
            if ("SUCCESS".equals(result)) {
                if ("PAID".equals(current.status())) {
                    return current;
                }
                String externalTxnId = "MPTXN-" + compactId();
                updated = new ChannelPayment(current.channelPaymentNo(),
                        current.merchantPaymentNo(), current.amountCents(), "PAID",
                        current.payUrl(), current.expireAt(), externalTxnId, now, null,
                        current.createdAt(), now);
                replacePayment(stored, updated);
                pending = newPending("PAYMENT_SUCCEEDED", updated.merchantPaymentNo(),
                        externalTxnId, updated.amountCents(), "SUCCESS", null);
            } else {
                if ("PAID".equals(current.status())) {
                    throw rejected("支付单已支付成功，不能确认失败", 409);
                }
                if ("FAILED".equals(current.status()) || "EXPIRED".equals(current.status())) {
                    return current;
                }
                String externalTxnId = "MPFAIL-" + compactId();
                String reason = normalizeReason(command == null ? null : command.reason(),
                        "PAYMENT_FAILED");
                updated = new ChannelPayment(current.channelPaymentNo(),
                        current.merchantPaymentNo(), current.amountCents(), "FAILED",
                        current.payUrl(), current.expireAt(), externalTxnId, null, reason,
                        current.createdAt(), now);
                replacePayment(stored, updated);
                pending = newPending("PAYMENT_FAILED", updated.merchantPaymentNo(),
                        externalTxnId, updated.amountCents(), "FAILED", reason);
            }
        }
        if (pending != null) {
            enqueueCallback(pending);
        }
        return updated;
    }

    @Override
    public ChannelPayment queryPayment(String channelPaymentNo) {
        requireAvailable();
        StoredPayment stored = findStoredPaymentByChannel(channelPaymentNo);
        return stored == null ? null : stored.payment();
    }

    @Override
    public ChannelPayment queryPaymentByMerchantNo(String merchantPaymentNo) {
        requireAvailable();
        StoredPayment stored = paymentsByMerchant.get(merchantPaymentNo);
        return stored == null ? null : stored.payment();
    }

    @Override
    public ChannelRefund createRefund(CreateRefundCommand command) {
        requireAvailable();
        if (command == null || command.merchantRefundNo() == null
                || command.merchantRefundNo().isBlank()) {
            throw rejected("退款单参数不合法", 400);
        }
        RefundBehavior behavior = refundBehavior;
        if (behavior == RefundBehavior.UNAVAILABLE) {
            throw unavailable("模拟退款渠道不可用");
        }
        synchronized (lock) {
            StoredRefund existing = refundsByMerchant.get(command.merchantRefundNo());
            if (existing != null) {
                verifyRefundReplay(existing.refund(), command);
                return existing.refund();
            }
            StoredPayment storedPayment = findStoredPaymentByChannel(command.channelPaymentNo());
            if (storedPayment == null) {
                throw rejected("支付单不存在", 404);
            }
            if (!"PAID".equals(storedPayment.payment().status())) {
                throw rejected("支付单未支付成功，不能退款", 409);
            }
            long committed = refundsByMerchant.values().stream()
                    .map(StoredRefund::refund)
                    .filter(refund -> refund.channelPaymentNo()
                            .equals(command.channelPaymentNo()))
                    .filter(refund -> !"FAILED".equals(refund.status()))
                    .mapToLong(ChannelRefund::amountCents)
                    .sum();
            if (committed + command.amountCents() > storedPayment.payment().amountCents()) {
                throw rejected("退款金额超过支付金额", 409);
            }
            boolean firstAttempt = attemptedRefundCreates.add(command.merchantRefundNo());
            LocalDateTime now = now();
            String channelRefundNo = "MREF-" + compactId();
            return switch (behavior) {
                case INSTANT_SUCCESS -> storeRefund(channelRefundNo, command, "SUCCEEDED",
                        null, now, now);
                case PROCESSING -> storeRefund(channelRefundNo, command, "PROCESSING", null,
                        null, now);
                case DELAYED_SUCCESS -> {
                    ChannelRefund created = storeRefund(channelRefundNo, command, "PROCESSING",
                            null, null, now);
                    refundCompleteAt.put(command.merchantRefundNo(),
                            now.plusNanos(refundDelayMillis() * 1_000_000L));
                    yield created;
                }
                case FAILED -> storeRefund(channelRefundNo, command, "FAILED",
                        "CHANNEL_REJECTED", now, now);
                case UNKNOWN_RECOVER_BY_QUERY -> {
                    if (firstAttempt) {
                        storeRefund(channelRefundNo, command, "PROCESSING", null, null, now);
                        refundCompleteAt.put(command.merchantRefundNo(),
                                now.plusNanos(refundDelayMillis() * 1_000_000L));
                        throw new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                                "模拟渠道退款响应超时", 0);
                    }
                    yield refundsByMerchant.get(command.merchantRefundNo()).refund();
                }
                case UNKNOWN_RECOVER_BY_RETRY -> {
                    if (firstAttempt) {
                        throw new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                                "模拟渠道退款响应超时", 0);
                    }
                    yield storeRefund(channelRefundNo, command, "SUCCEEDED", null, now, now);
                }
                case UNAVAILABLE -> throw unavailable("模拟退款渠道不可用");
            };
        }
    }

    @Override
    public ChannelRefund queryRefund(String channelRefundNo) {
        requireAvailable();
        if (refundBehavior == RefundBehavior.UNAVAILABLE) {
            throw unavailable("模拟退款渠道不可用");
        }
        String merchantRefundNo = merchantByChannelRefund.get(channelRefundNo);
        if (merchantRefundNo == null) {
            return null;
        }
        return maybeAutoComplete(merchantRefundNo);
    }

    @Override
    public ChannelRefund queryRefundByMerchantNo(String merchantRefundNo) {
        requireAvailable();
        if (refundBehavior == RefundBehavior.UNAVAILABLE) {
            throw unavailable("模拟退款渠道不可用");
        }
        if (!refundsByMerchant.containsKey(merchantRefundNo)) {
            return null;
        }
        return maybeAutoComplete(merchantRefundNo);
    }

    @Override
    public ChannelReconPage<ChannelPaymentSnapshot> reconPayments(long updatedAfterMillis,
                                                                  long afterId, int limit) {
        requireAvailable();
        int safeLimit = normalizeLimit(limit);
        LocalDateTime from = fromMillis(updatedAfterMillis);
        List<StoredPayment> sorted = new ArrayList<>(paymentsByMerchant.values());
        sorted.sort(Comparator.comparingLong(StoredPayment::id));
        List<ChannelPaymentSnapshot> items = new ArrayList<>();
        Long nextAfterId = null;
        for (StoredPayment stored : sorted) {
            ChannelPayment payment = stored.payment();
            if (stored.id() <= afterId) {
                continue;
            }
            if (from != null && (payment.updatedAt() == null
                    || payment.updatedAt().isBefore(from))) {
                continue;
            }
            if (items.size() >= safeLimit) {
                nextAfterId = items.get(items.size() - 1).id();
                break;
            }
            items.add(new ChannelPaymentSnapshot(stored.id(), payment.channelPaymentNo(),
                    payment.merchantPaymentNo(), payment.amountCents(), payment.status(),
                    payment.externalTxnId(), payment.paidAt(), payment.failReason(),
                    payment.createdAt(), payment.updatedAt()));
        }
        return new ChannelReconPage<>(items, nextAfterId);
    }

    @Override
    public ChannelReconPage<ChannelRefundSnapshot> reconRefunds(long updatedAfterMillis,
                                                                long afterId, int limit) {
        requireAvailable();
        int safeLimit = normalizeLimit(limit);
        LocalDateTime from = fromMillis(updatedAfterMillis);
        List<StoredRefund> sorted = new ArrayList<>(refundsByMerchant.values());
        sorted.sort(Comparator.comparingLong(StoredRefund::id));
        List<ChannelRefundSnapshot> items = new ArrayList<>();
        Long nextAfterId = null;
        for (StoredRefund stored : sorted) {
            ChannelRefund refund = stored.refund();
            if (stored.id() <= afterId) {
                continue;
            }
            if (from != null && (refund.updatedAt() == null
                    || refund.updatedAt().isBefore(from))) {
                continue;
            }
            if (items.size() >= safeLimit) {
                nextAfterId = items.get(items.size() - 1).id();
                break;
            }
            items.add(new ChannelRefundSnapshot(stored.id(), refund.channelRefundNo(),
                    refund.merchantRefundNo(), refund.channelPaymentNo(),
                    refund.amountCents(), refund.status(), refund.failReason(),
                    refund.completedAt(), refund.createdAt(), refund.updatedAt()));
        }
        return new ChannelReconPage<>(items, nextAfterId);
    }

    @Override
    public ChannelReconPage<ChannelCallbackDeliverySnapshot> reconCallbacks(
            long updatedAfterMillis, long afterId, int limit) {
        requireAvailable();
        int safeLimit = normalizeLimit(limit);
        LocalDateTime from = fromMillis(updatedAfterMillis);
        List<ChannelCallbackDeliverySnapshot> sorted = new ArrayList<>(deliveries);
        sorted.sort(Comparator.comparingLong(ChannelCallbackDeliverySnapshot::id));
        List<ChannelCallbackDeliverySnapshot> items = new ArrayList<>();
        Long nextAfterId = null;
        for (ChannelCallbackDeliverySnapshot delivery : sorted) {
            if (delivery.id() <= afterId) {
                continue;
            }
            if (from != null && (delivery.createdAt() == null
                    || delivery.createdAt().isBefore(from))) {
                continue;
            }
            if (items.size() >= safeLimit) {
                nextAfterId = items.get(items.size() - 1).id();
                break;
            }
            items.add(delivery);
        }
        return new ChannelReconPage<>(items, nextAfterId);
    }

    public void setPaymentCallbacksEnabled(boolean enabled) {
        this.paymentCallbacksEnabled = enabled;
    }

    public boolean paymentCallbacksEnabled() {
        return paymentCallbacksEnabled;
    }

    public void setDuplicateCallbacks(int duplicates) {
        this.duplicateCallbacks = Math.max(0, duplicates);
    }

    public void setRefundBehavior(RefundBehavior behavior) {
        this.refundBehavior = behavior == null ? RefundBehavior.INSTANT_SUCCESS : behavior;
    }

    public void setRefundCompletionDelayMs(long delayMs) {
        this.refundCompletionDelayMs = Math.max(0L, delayMs);
    }

    public void setChannelUnavailable(boolean unavailable) {
        this.channelUnavailable = unavailable;
    }

    public boolean channelUnavailable() {
        return channelUnavailable;
    }

    public RuntimeException lastCallbackError() {
        return lastCallbackError;
    }

    public ChannelPayment channelPaymentFor(String merchantPaymentNo) {
        StoredPayment stored = paymentsByMerchant.get(merchantPaymentNo);
        return stored == null ? null : stored.payment();
    }

    public ChannelRefund channelRefundFor(String merchantRefundNo) {
        StoredRefund stored = refundsByMerchant.get(merchantRefundNo);
        return stored == null ? null : stored.refund();
    }

    public ChannelPayment simulatePaymentSuccess(String merchantPaymentNo, String externalTxnId) {
        requireAvailable();
        if (externalTxnId == null || externalTxnId.isBlank()) {
            throw new IllegalArgumentException("externalTxnId 不能为空");
        }
        PendingCallback pending;
        ChannelPayment updated;
        synchronized (lock) {
            StoredPayment stored = paymentsByMerchant.get(merchantPaymentNo);
            if (stored == null) {
                throw new IllegalArgumentException("渠道支付单不存在: " + merchantPaymentNo);
            }
            ChannelPayment current = stored.payment();
            if ("PAID".equals(current.status())) {
                if (current.externalTxnId() != null
                        && !current.externalTxnId().equals(externalTxnId)) {
                    throw rejected("支付流水不一致", 409);
                }
                return current;
            }
            LocalDateTime now = now();
            updated = new ChannelPayment(current.channelPaymentNo(),
                    current.merchantPaymentNo(), current.amountCents(), "PAID",
                    current.payUrl(), current.expireAt(), externalTxnId, now, null,
                    current.createdAt(), now);
            replacePayment(stored, updated);
            pending = newPending("PAYMENT_SUCCEEDED", merchantPaymentNo, externalTxnId,
                    updated.amountCents(), "SUCCESS", null);
        }
        enqueueCallback(pending);
        return updated;
    }

    public ChannelPayment simulatePaymentFailure(String merchantPaymentNo, String externalTxnId,
                                                 String reason) {
        requireAvailable();
        if (externalTxnId == null || externalTxnId.isBlank()) {
            throw new IllegalArgumentException("externalTxnId 不能为空");
        }
        PendingCallback pending;
        ChannelPayment updated;
        synchronized (lock) {
            StoredPayment stored = paymentsByMerchant.get(merchantPaymentNo);
            if (stored == null) {
                throw new IllegalArgumentException("渠道支付单不存在: " + merchantPaymentNo);
            }
            ChannelPayment current = stored.payment();
            if ("PAID".equals(current.status())) {
                throw rejected("支付单已支付成功，不能确认失败", 409);
            }
            LocalDateTime now = now();
            String failReason = normalizeReason(reason, "PAYMENT_FAILED");
            updated = new ChannelPayment(current.channelPaymentNo(),
                    current.merchantPaymentNo(), current.amountCents(), "FAILED",
                    current.payUrl(), current.expireAt(), externalTxnId, null, failReason,
                    current.createdAt(), now);
            replacePayment(stored, updated);
            pending = newPending("PAYMENT_FAILED", merchantPaymentNo, externalTxnId,
                    updated.amountCents(), "FAILED", failReason);
        }
        enqueueCallback(pending);
        return updated;
    }

    public ChannelRefund completeRefund(String merchantRefundNo) {
        return finishRefund(merchantRefundNo, true, null);
    }

    public ChannelRefund failRefund(String merchantRefundNo, String reason) {
        return finishRefund(merchantRefundNo, false, reason);
    }

    public boolean deliverPendingPaymentCallback(String paymentNo) {
        List<PendingCallback> queued = removePending(paymentNo);
        if (queued == null || queued.isEmpty()) {
            return false;
        }
        boolean delivered = false;
        for (PendingCallback pending : queued) {
            delivered |= deliver(pending);
        }
        return delivered;
    }

    public int deliverPendingCallbacks() {
        List<PendingCallback> queued = new ArrayList<>();
        synchronized (lock) {
            for (List<PendingCallback> list : pendingCallbacks.values()) {
                queued.addAll(list);
            }
            pendingCallbacks.clear();
        }
        int delivered = 0;
        for (PendingCallback pending : queued) {
            if (deliver(pending)) {
                delivered++;
            }
        }
        return delivered;
    }

    public byte[] lastCallbackPayload(String merchantPaymentNo) {
        PendingCallback pending = lastDelivered.get(merchantPaymentNo);
        if (pending == null) {
            throw new IllegalStateException("尚无已投递回调: " + merchantPaymentNo);
        }
        return pending.payload().clone();
    }

    public boolean redeliverLastCallback(String merchantPaymentNo) {
        PendingCallback pending = lastDelivered.get(merchantPaymentNo);
        if (pending == null) {
            throw new IllegalStateException("尚无已投递回调: " + merchantPaymentNo);
        }
        return deliver(pending);
    }

    public byte[] buildCallbackPayload(String paymentNo, String externalTxnId, long amountCents,
                                       String status, String reason) {
        String normalized = status == null ? "SUCCESS" : status.trim().toUpperCase(Locale.ROOT);
        String eventType = "FAILED".equals(normalized)
                ? "PAYMENT_FAILED" : "PAYMENT_SUCCEEDED";
        return newPending(eventType, paymentNo, externalTxnId, amountCents, normalized, reason)
                .payload().clone();
    }

    public void reset() {
        synchronized (lock) {
            paymentsByMerchant.clear();
            merchantByChannel.clear();
            refundsByMerchant.clear();
            merchantByChannelRefund.clear();
            refundCompleteAt.clear();
            pendingCallbacks.clear();
            lastDelivered.clear();
            deliveries.clear();
            attemptedRefundCreates.clear();
            paymentSequence.set(0L);
            refundSequence.set(0L);
            callbackSequence.set(0L);
            paymentCallbacksEnabled = true;
            duplicateCallbacks = 0;
            refundBehavior = RefundBehavior.INSTANT_SUCCESS;
            refundCompletionDelayMs = DEFAULT_REFUND_DELAY_MS;
            channelUnavailable = false;
            lastCallbackError = null;
        }
    }

    private void enqueueCallback(PendingCallback pending) {
        boolean deliverNow;
        synchronized (lock) {
            deliverNow = paymentCallbacksEnabled;
            if (!deliverNow) {
                pendingCallbacks.computeIfAbsent(pending.merchantPaymentNo(),
                        key -> new CopyOnWriteArrayList<>()).add(pending);
            }
        }
        if (deliverNow) {
            deliver(pending);
        }
    }

    private boolean deliver(PendingCallback pending) {
        byte[] payload = pending.payload();
        if (!dispatchToInbox(pending, payload)) {
            return false;
        }
        for (int copy = 0; copy < duplicateCallbacks; copy++) {
            dispatchToInbox(pending, payload);
        }
        lastDelivered.put(pending.merchantPaymentNo(), pending);
        advanceInbox();
        return true;
    }

    private boolean dispatchToInbox(PendingCallback pending, byte[] payload) {
        String timestamp = String.valueOf(Instant.now(clock).getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = HmacSigner.sign(callbackSecret, "POST",
                PaymentChannelProtocol.CALLBACK_PATH, timestamp, nonce, payload);
        try {
            intake.accept(timestamp, nonce, signature, payload);
        } catch (RuntimeException error) {
            lastCallbackError = error;
            return false;
        }
        LocalDateTime now = now();
        deliveries.add(new ChannelCallbackDeliverySnapshot(callbackSequence.incrementAndGet(),
                pending.eventId(), pending.eventType(), pending.merchantPaymentNo(),
                pending.externalTxnId(), PaymentChannelProtocol.sha256Hex(payload),
                "DELIVERED", 1, now, pending.occurredAt() == null ? now : pending.occurredAt()));
        return true;
    }

    private void advanceInbox() {
        PaymentCallbackInboxWorker worker = inboxWorkers.getIfAvailable();
        if (worker == null) {
            return;
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                if (worker.pollOnce() > 0) {
                    return;
                }
            } catch (RuntimeException ignored) {
                return;
            }
            sleepQuietly(10L);
        }
    }

    private PendingCallback newPending(String eventType, String merchantPaymentNo,
                                       String externalTxnId, long amountCents, String status,
                                       String reason) {
        String eventId = "MPEVT-" + compactId();
        LocalDateTime occurredAt = now();
        PendingCallback draft = new PendingCallback(eventId, eventType, merchantPaymentNo,
                externalTxnId, amountCents, status, reason, occurredAt, null);
        return new PendingCallback(eventId, eventType, merchantPaymentNo, externalTxnId,
                amountCents, status, reason, occurredAt, buildPayload(draft));
    }

    private static byte[] buildPayload(PendingCallback pending) {
        String occurredAt = DateTimeFormatter.ISO_INSTANT.format(
                pending.occurredAt().toInstant(java.time.ZoneOffset.UTC));
        String text = "{\"eventId\":" + quote(pending.eventId())
                + ",\"eventType\":" + quote(pending.eventType())
                + ",\"paymentNo\":" + quote(pending.merchantPaymentNo())
                + ",\"externalTxnId\":" + quote(pending.externalTxnId())
                + ",\"amountCents\":" + pending.amountCents()
                + ",\"status\":" + quote(pending.status())
                + ",\"reason\":" + quote(pending.reason())
                + ",\"occurredAt\":" + quote(occurredAt) + "}";
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private ChannelRefund storeRefund(String channelRefundNo, CreateRefundCommand command,
                                      String status, String failReason, LocalDateTime completedAt,
                                      LocalDateTime now) {
        ChannelRefund refund = new ChannelRefund(channelRefundNo, command.merchantRefundNo(),
                command.channelPaymentNo(), command.amountCents(), status, failReason,
                completedAt, now, now);
        refundsByMerchant.put(command.merchantRefundNo(),
                new StoredRefund(refundSequence.incrementAndGet(), refund));
        merchantByChannelRefund.put(channelRefundNo, command.merchantRefundNo());
        return refund;
    }

    private ChannelRefund maybeAutoComplete(String merchantRefundNo) {
        synchronized (lock) {
            StoredRefund stored = refundsByMerchant.get(merchantRefundNo);
            if (stored == null) {
                return null;
            }
            ChannelRefund refund = stored.refund();
            if (!"PROCESSING".equals(refund.status())) {
                return refund;
            }
            LocalDateTime due = refundCompleteAt.get(merchantRefundNo);
            if (due == null || LocalDateTime.now(clock).isBefore(due)) {
                return refund;
            }
            LocalDateTime now = now();
            ChannelRefund completed = new ChannelRefund(refund.channelRefundNo(),
                    refund.merchantRefundNo(), refund.channelPaymentNo(), refund.amountCents(),
                    "SUCCEEDED", null, now, refund.createdAt(), now);
            refundsByMerchant.put(merchantRefundNo,
                    new StoredRefund(stored.id(), completed));
            refundCompleteAt.remove(merchantRefundNo);
            return completed;
        }
    }

    private ChannelRefund finishRefund(String merchantRefundNo, boolean success, String reason) {
        synchronized (lock) {
            StoredRefund stored = refundsByMerchant.get(merchantRefundNo);
            if (stored == null) {
                throw rejected("退款单不存在", 404);
            }
            ChannelRefund current = stored.refund();
            if ("SUCCEEDED".equals(current.status()) || "FAILED".equals(current.status())) {
                return current;
            }
            LocalDateTime now = now();
            String failReason = success ? null
                    : (reason == null || reason.isBlank() ? "CHANNEL_FAILED" : reason.trim());
            ChannelRefund updated = new ChannelRefund(current.channelRefundNo(),
                    current.merchantRefundNo(), current.channelPaymentNo(),
                    current.amountCents(), success ? "SUCCEEDED" : "FAILED", failReason, now,
                    current.createdAt(), now);
            refundsByMerchant.put(merchantRefundNo, new StoredRefund(stored.id(), updated));
            refundCompleteAt.remove(merchantRefundNo);
            return updated;
        }
    }

    private void verifyRefundReplay(ChannelRefund existing, CreateRefundCommand command) {
        if (!existing.channelPaymentNo().equals(command.channelPaymentNo())
                || existing.amountCents() != command.amountCents()) {
            throw rejected("幂等键冲突：退款单参数不一致", 409);
        }
    }

    private StoredPayment findStoredPaymentByChannel(String channelPaymentNo) {
        String merchantPaymentNo = merchantByChannel.get(channelPaymentNo);
        return merchantPaymentNo == null ? null : paymentsByMerchant.get(merchantPaymentNo);
    }

    private void replacePayment(StoredPayment stored, ChannelPayment updated) {
        paymentsByMerchant.put(updated.merchantPaymentNo(),
                new StoredPayment(stored.id(), updated));
    }

    private List<PendingCallback> removePending(String paymentNo) {
        synchronized (lock) {
            return pendingCallbacks.remove(paymentNo);
        }
    }

    private void requireAvailable() {
        if (channelUnavailable) {
            throw unavailable("支付渠道暂不可用");
        }
    }

    private PaymentChannelException rejected(String message, int httpStatus) {
        return new PaymentChannelException(PaymentChannelException.Kind.REJECTED, message,
                httpStatus);
    }

    private PaymentChannelException unavailable(String message) {
        return new PaymentChannelException(PaymentChannelException.Kind.UNAVAILABLE, message, 0);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS);
    }

    private long refundDelayMillis() {
        return Math.max(0L, refundCompletionDelayMs);
    }

    private static LocalDateTime truncate(LocalDateTime value) {
        return value.truncatedTo(ChronoUnit.MILLIS);
    }

    private static boolean sameMillis(LocalDateTime left, LocalDateTime right) {
        if (left == null || right == null) {
            return left == right;
        }
        return truncate(left).equals(truncate(right));
    }

    private static String normalizeReason(String reason, String fallback) {
        if (reason == null || reason.isBlank()) {
            return fallback;
        }
        String trimmed = reason.trim();
        return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
    }

    private static LocalDateTime fromMillis(long updatedAfterMillis) {
        if (updatedAfterMillis <= 0) {
            return null;
        }
        return Instant.ofEpochMilli(updatedAfterMillis).atZone(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    private static int normalizeLimit(int limit) {
        if (limit <= 0) {
            return 100;
        }
        return Math.min(limit, MAX_RECON_LIMIT);
    }

    private static String compactId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private record StoredPayment(long id, ChannelPayment payment) {
    }

    private record StoredRefund(long id, ChannelRefund refund) {
    }

    private record PendingCallback(String eventId, String eventType, String merchantPaymentNo,
                                   String externalTxnId, long amountCents, String status,
                                   String reason, LocalDateTime occurredAt, byte[] payload) {
    }
}
