package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.billing.mapper.CreditGrantMapper;
import com.bookfriend.gateway.billing.model.CreditGrantRow;
import com.bookfriend.gateway.billing.service.SubscriptionService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.outbox.OutboxAppender;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.mapper.PaymentCallbackMapper;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentCallbackRow;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import com.bookfriend.gateway.port.ReconciliationSink;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Single idempotent fulfilment entry shared by callbacks and query-based repair: marks the order
 * PAID, grants credits through the ledger, writes the outbox event and records refund outcomes.
 * Every mutation is guarded by locked rows and conditional updates; duplicates are no-ops.
 */
@Service
public class PaymentFulfillmentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentFulfillmentService.class);
    private static final Set<String> PAID_FAMILY = Set.of("PAID", "PARTIAL_REFUNDED", "REFUNDED");
    private static final String TYPE_PACK = "PACK";
    private static final String RESULT_PROCESSED = "PROCESSED";
    private static final long FEN_TO_MICROS = 10_000L;

    private final PaymentOrderMapper orderMapper;
    private final RefundOrderMapper refundOrderMapper;
    private final PaymentCallbackMapper callbackMapper;
    private final CreditGrantMapper creditGrantMapper;
    private final OutboxAppender outboxAppender;
    private final ReconciliationSink reconciliationSink;
    private final SubscriptionService subscriptionService;
    private final NotificationService notificationService;
    private final WalletService walletService;
    private final WalletMapper walletMapper;
    private final PaymentProperties properties;
    private final GatewayMetrics metrics;
    private final ObjectMapper objectMapper;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public PaymentFulfillmentService(
            PaymentOrderMapper orderMapper,
            RefundOrderMapper refundOrderMapper,
            PaymentCallbackMapper callbackMapper,
            CreditGrantMapper creditGrantMapper,
            OutboxAppender outboxAppender,
            ReconciliationSink reconciliationSink,
            SubscriptionService subscriptionService,
            NotificationService notificationService,
            WalletService walletService,
            WalletMapper walletMapper,
            PaymentProperties properties,
            GatewayMetrics metrics,
            ObjectMapper objectMapper,
            BusinessCalendar calendar,
            Clock clock) {
        this.orderMapper = orderMapper;
        this.refundOrderMapper = refundOrderMapper;
        this.callbackMapper = callbackMapper;
        this.creditGrantMapper = creditGrantMapper;
        this.outboxAppender = outboxAppender;
        this.reconciliationSink = reconciliationSink;
        this.subscriptionService = subscriptionService;
        this.notificationService = notificationService;
        this.walletService = walletService;
        this.walletMapper = walletMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.calendar = calendar;
        this.clock = clock;
    }

    /** Processes one verified callback inside a single transaction; returns the processing outcome. */
    @Transactional(rollbackFor = Exception.class)
    public CallbackOutcome processVerifiedCallback(
            PaymentChannel.CallbackEvent event, String payloadHash, String payloadJson) {
        String channel = properties.getChannel();
        return switch (event.eventType()) {
            case PaymentChannel.CallbackEvent.TRADE_PAID ->
                handleTradePaidCallback(channel, event, payloadHash, payloadJson);
            case PaymentChannel.CallbackEvent.TRADE_CLOSED ->
                handleTradeClosedCallback(channel, event, payloadHash, payloadJson);
            case PaymentChannel.CallbackEvent.REFUND_SUCCESS ->
                handleRefundSuccessCallback(channel, event, payloadHash, payloadJson);
            case PaymentChannel.CallbackEvent.REFUND_FAILED ->
                handleRefundFailedCallback(channel, event, payloadHash, payloadJson);
            default ->
                throw new CallbackRejectedException("REJECTED_UNKNOWN_EVENT", ErrorCode.INVALID_REQUEST, "未知回调事件类型");
        };
    }

    private CallbackOutcome handleTradePaidCallback(
            String channel, PaymentChannel.CallbackEvent event, String payloadHash, String payloadJson) {
        PaymentOrderRow order = orderMapper.selectByOrderNoForUpdate(event.outTradeNo());
        if (order == null) {
            throw new CallbackRejectedException("REJECTED_ORDER_NOT_FOUND", ErrorCode.PAYMENT_ORDER_NOT_FOUND, "订单不存在");
        }
        if (event.amountFen() != order.getAmountFen()) {
            throw new CallbackRejectedException(
                    "REJECTED_AMOUNT_MISMATCH", ErrorCode.PAYMENT_AMOUNT_MISMATCH, "回调金额与订单不一致");
        }
        if (order.getChannelTradeNo() != null
                && !order.getChannelTradeNo().isBlank()
                && event.tradeNo() != null
                && !order.getChannelTradeNo().equals(event.tradeNo())) {
            // PAY-10: the order is already bound to a different channel trade — record the mismatch
            // as a PAYMENT diff for ops instead of silently overwriting the binding.
            recordTradeMismatch(order, event);
            throw new CallbackRejectedException(
                    "REJECTED_TRADE_MISMATCH", ErrorCode.PAYMENT_AMOUNT_MISMATCH, "回调交易号与订单不一致");
        }
        if (!recordCallback(channel, event, payloadHash, payloadJson)) {
            return CallbackOutcome.IDEMPOTENT;
        }
        boolean fulfilled =
                applyTradePaid(order, event.tradeNo(), event.amountFen(), null, "CALLBACK", event.agreementNo());
        return fulfilled ? CallbackOutcome.PROCESSED : CallbackOutcome.IDEMPOTENT;
    }

    private CallbackOutcome handleTradeClosedCallback(
            String channel, PaymentChannel.CallbackEvent event, String payloadHash, String payloadJson) {
        PaymentOrderRow order = orderMapper.selectByOrderNoForUpdate(event.outTradeNo());
        if (order == null) {
            throw new CallbackRejectedException("REJECTED_ORDER_NOT_FOUND", ErrorCode.PAYMENT_ORDER_NOT_FOUND, "订单不存在");
        }
        // PAY-10: TRADE_CLOSED must agree on the amount when the channel sends one.
        if (event.amountFen() > 0 && event.amountFen() != order.getAmountFen()) {
            throw new CallbackRejectedException(
                    "REJECTED_AMOUNT_MISMATCH", ErrorCode.PAYMENT_AMOUNT_MISMATCH, "关单回调金额与订单不一致");
        }
        if (!recordCallback(channel, event, payloadHash, payloadJson)) {
            return CallbackOutcome.IDEMPOTENT;
        }
        if ("CREATED".equals(order.getStatus()) || "PAYING".equals(order.getStatus())) {
            orderMapper.markClosed(order.getOrderNo(), clock.instant());
            metrics.paymentOrder("CLOSED");
            log.info(
                    "payment order closed by callback",
                    StructuredArguments.kv("event", "payment_order_closed"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("orderNo", order.getOrderNo()));
        }
        return CallbackOutcome.PROCESSED;
    }

    private CallbackOutcome handleRefundSuccessCallback(
            String channel, PaymentChannel.CallbackEvent event, String payloadHash, String payloadJson) {
        RefundOrderRow refund = requireRefundForCallback(event);
        if (event.refundAmountFen() == null || event.refundAmountFen() != refund.getAmountFen()) {
            throw new CallbackRejectedException(
                    "REJECTED_REFUND_AMOUNT_MISMATCH", ErrorCode.PAYMENT_AMOUNT_MISMATCH, "退款回调金额不一致");
        }
        if (!recordCallback(channel, event, payloadHash, payloadJson)) {
            return CallbackOutcome.IDEMPOTENT;
        }
        boolean applied = applyRefundSuccess(refund, event.refundNo(), "CALLBACK");
        return applied ? CallbackOutcome.PROCESSED : CallbackOutcome.IDEMPOTENT;
    }

    private CallbackOutcome handleRefundFailedCallback(
            String channel, PaymentChannel.CallbackEvent event, String payloadHash, String payloadJson) {
        RefundOrderRow refund = requireRefundForCallback(event);
        if (!recordCallback(channel, event, payloadHash, payloadJson)) {
            return CallbackOutcome.IDEMPOTENT;
        }
        if ("APPLYING".equals(refund.getStatus())) {
            refundOrderMapper.markFailed(
                    refund.getRefundNo(), event.refundNo(), "CHANNEL_REFUND_FAILED", clock.instant());
            metrics.refund("FAILED");
        }
        return CallbackOutcome.PROCESSED;
    }

    private RefundOrderRow requireRefundForCallback(PaymentChannel.CallbackEvent event) {
        if (event.outRefundNo() == null || event.outRefundNo().isBlank()) {
            throw new CallbackRejectedException("REJECTED_REFUND_NOT_FOUND", ErrorCode.REFUND_NOT_FOUND, "缺少退款单号");
        }
        RefundOrderRow refund = refundOrderMapper.selectByRefundNoForUpdate(event.outRefundNo());
        if (refund == null || !refund.getOrderNo().equals(event.outTradeNo())) {
            throw new CallbackRejectedException("REJECTED_REFUND_NOT_FOUND", ErrorCode.REFUND_NOT_FOUND, "退款单不存在");
        }
        return refund;
    }

    /**
     * Records the callback row keyed by {@code UNIQUE(channel, notify_id)}; returns {@code false}
     * when this notify id was already processed (idempotent replay), throws when it was rejected.
     */
    private boolean recordCallback(
            String channel, PaymentChannel.CallbackEvent event, String payloadHash, String payloadJson) {
        PaymentCallbackRow existing = callbackMapper.selectByNotifyId(channel, event.notifyId());
        if (existing != null) {
            if (RESULT_PROCESSED.equals(existing.getResult())) {
                return false;
            }
            // PAY-10: a genuinely verified callback may supersede an earlier rejected record for the
            // same notify id (e.g. a forged bad-signature request that squatted the id first).
            if (callbackMapper.promoteRejected(channel, event.notifyId(), payloadHash, payloadJson, clock.instant())
                    == 1) {
                return true;
            }
            throw new CallbackRejectedException(
                    existing.getResult(), mapRejectedResult(existing.getResult()), "该回调此前已被拒绝");
        }
        try {
            callbackMapper.insert(
                    channel,
                    event.eventType(),
                    event.notifyId(),
                    event.tradeNo() == null ? "" : event.tradeNo(),
                    true,
                    payloadHash,
                    payloadJson,
                    RESULT_PROCESSED,
                    clock.instant());
            return true;
        } catch (DuplicateKeyException race) {
            PaymentCallbackRow raced = callbackMapper.selectByNotifyId(channel, event.notifyId());
            if (raced != null && RESULT_PROCESSED.equals(raced.getResult())) {
                return false;
            }
            throw new CallbackRejectedException(
                    raced == null ? "REJECTED_DUPLICATE_NOTIFY" : raced.getResult(),
                    ErrorCode.IDEMPOTENCY_IN_PROGRESS,
                    "重复回调");
        }
    }

    /**
     * Query/repair entry for a PAID trade discovered by {@code channel.query} or the daily bill;
     * same idempotent core. {@code agreementNo} carries the cashier signing result when the channel
     * reports it, so a repaired first purchase keeps auto-renew instead of silently disabling it.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean onTradePaidFromQuery(
            String orderNo, String channelTradeNo, long amountFen, Instant paidAt, String source, String agreementNo) {
        PaymentOrderRow order = orderMapper.selectByOrderNoForUpdate(orderNo);
        if (order == null) {
            throw new ApiException(ErrorCode.PAYMENT_ORDER_NOT_FOUND);
        }
        if (amountFen != order.getAmountFen()) {
            throw new CallbackRejectedException(
                    "REJECTED_AMOUNT_MISMATCH", ErrorCode.PAYMENT_AMOUNT_MISMATCH, "查单金额与订单不一致");
        }
        return applyTradePaid(order, channelTradeNo, amountFen, paidAt, source, agreementNo);
    }

    /** PAY-10: records a trade-number mismatch as an OPEN PAYMENT reconciliation diff (deduped). */
    private void recordTradeMismatch(PaymentOrderRow order, PaymentChannel.CallbackEvent event) {
        Instant now = clock.instant();
        long runId = reconciliationSink.ensureRun("PAYMENT", calendar.bizDate(now), now);
        String dedupeKey = "trade_mismatch:" + order.getOrderNo();
        if (dedupeKey.length() > 64) {
            dedupeKey = dedupeKey.substring(0, 64);
        }
        if (reconciliationSink.countByDedupe(runId, dedupeKey) > 0) {
            return;
        }
        try {
            reconciliationSink.insertItem(new ReconciliationSink.NewReconItem(
                    runId,
                    "PAYMENT",
                    null,
                    order.getOrderNo(),
                    0L,
                    0L,
                    0L,
                    "TRADE_NO_MISMATCH",
                    "OPEN",
                    "callback tradeNo=" + event.tradeNo() + " != bound " + order.getChannelTradeNo(),
                    now,
                    dedupeKey));
        } catch (DuplicateKeyException ignored) {
            // concurrent callback already recorded the same mismatch
        }
    }

    /** Marks the order PAID and grants credits; returns false when the order was already PAID-family. */
    private boolean applyTradePaid(
            PaymentOrderRow order,
            String channelTradeNo,
            long amountFen,
            Instant paidAt,
            String source,
            String agreementNo) {
        if (PAID_FAMILY.contains(order.getStatus())) {
            return false;
        }
        Instant now = clock.instant();
        Instant effectivePaidAt = paidAt == null ? now : paidAt;
        String closedRaceNote = null;
        if ("CLOSED".equals(order.getStatus())) {
            closedRaceNote = "关闭竞态：本地已关单但渠道已支付，已补单入账";
            log.warn(
                    "close race: channel paid an order already closed locally; fulfilling",
                    StructuredArguments.kv("event", "payment_close_race_paid"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("orderNo", order.getOrderNo()),
                    StructuredArguments.kv("userId", order.getUserId()),
                    StructuredArguments.kv("source", source));
        }
        int updated = orderMapper.markPaid(order.getOrderNo(), channelTradeNo, effectivePaidAt, now);
        if (updated != 1) {
            PaymentOrderRow current = orderMapper.selectByOrderNo(order.getOrderNo());
            if (current != null && PAID_FAMILY.contains(current.getStatus())) {
                return false;
            }
            throw new CallbackRejectedException("REJECTED_STATE_CONFLICT", ErrorCode.CONFLICT, "订单状态冲突");
        }
        // PAY-9: write the PAYMENT_OK inbox message in the same transaction as fulfilment so the
        // reader is notified even when the MQ relay is disabled (dedupe key makes the MQ consumer
        // path a harmless no-op).
        notificationService.paymentSucceeded(
                order.getOrderNo(),
                order.getUserId(),
                order.getAmountFen(),
                order.getIncludedMicros(),
                order.getProductCode());
        if (TYPE_PACK.equals(order.getProductType())) {
            subscriptionService.grantPackForOrder(
                    order.getUserId(), order.getIncludedMicros(), order.getOrderNo(), order.getId());
        } else if ("RENEWAL".equals(order.getPurpose())) {
            subscriptionService.renewByPaidOrder(
                    order.getUserId(),
                    order.getProductCode(),
                    order.getIncludedMicros(),
                    order.getOrderNo(),
                    order.getId(),
                    order.getCreatedAt());
        } else {
            subscriptionService.activatePaidPlan(
                    order.getUserId(),
                    order.getProductCode(),
                    order.getIncludedMicros(),
                    order.getOrderNo(),
                    order.getId(),
                    agreementNo);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderNo", order.getOrderNo());
        payload.put("userId", order.getUserId());
        payload.put("productType", order.getProductType());
        payload.put("productCode", order.getProductCode());
        payload.put("amountFen", amountFen);
        payload.put("includedMicros", order.getIncludedMicros());
        payload.put("purpose", order.getPurpose());
        payload.put("source", source);
        payload.put("closedRace", closedRaceNote != null);
        writeOutbox("PAYMENT_SUCCEEDED", order.getOrderNo(), payload, now);
        metrics.paymentOrder("PAID");
        log.info(
                "payment order paid and fulfilled",
                StructuredArguments.kv("event", "payment_order_paid"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("orderNo", order.getOrderNo()),
                StructuredArguments.kv("userId", order.getUserId()),
                StructuredArguments.kv("amountFen", amountFen),
                StructuredArguments.kv("includedMicros", order.getIncludedMicros()),
                StructuredArguments.kv("source", source));
        return true;
    }

    /** Completes an APPLYING refund after channel success (callback or query); idempotent. */
    @Transactional(rollbackFor = Exception.class)
    public boolean confirmRefundSuccess(String refundNo, String channelRefundNo, String source) {
        RefundOrderRow refund = refundOrderMapper.selectByRefundNoForUpdate(refundNo);
        if (refund == null) {
            throw new CallbackRejectedException("REJECTED_REFUND_NOT_FOUND", ErrorCode.REFUND_NOT_FOUND, "退款单不存在");
        }
        if ("SUCCESS".equals(refund.getStatus())) {
            return false;
        }
        if (!"APPLYING".equals(refund.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "退款单状态不可完成");
        }
        return applyRefundSuccess(refund, channelRefundNo, source);
    }

    private boolean applyRefundSuccess(RefundOrderRow refund, String channelRefundNo, String source) {
        Instant now = clock.instant();
        int updated = refundOrderMapper.markSuccess(refund.getRefundNo(), channelRefundNo, now);
        if (updated != 1) {
            RefundOrderRow current = refundOrderMapper.selectByRefundNo(refund.getRefundNo());
            if (current != null && "SUCCESS".equals(current.getStatus())) {
                return false;
            }
            throw new CallbackRejectedException("REJECTED_REFUND_STATE", ErrorCode.CONFLICT, "退款单状态冲突");
        }
        PaymentOrderRow order = orderMapper.selectByOrderNoForUpdate(refund.getOrderNo());
        if (order == null) {
            throw new CallbackRejectedException("REJECTED_ORDER_NOT_FOUND", ErrorCode.PAYMENT_ORDER_NOT_FOUND, "订单不存在");
        }
        CreditGrantRow grant = creditGrantMapper.selectByIdempotencyKeyForUpdate("pay:" + order.getOrderNo());
        WalletRow wallet = walletMapper.selectForUpdate(order.getUserId());
        boolean clawedBack = false;
        // D3: refunds may be partial; the order is REFUNDED only when the cumulative SUCCESS
        // refunds reach the paid amount, otherwise PARTIAL_REFUNDED. Credits are clawed back by
        // the cumulative proportion refunded (ceil), so several partial refunds never over- or
        // under-claw the original grant.
        long successSum = refundOrderMapper.sumSuccessByOrder(order.getOrderNo());
        boolean fullyRefunded = successSum >= order.getAmountFen();
        if (grant != null && grant.getRefundedAt() == null) {
            long refundMicros = clawbackForRefund(order, refund, successSum, fullyRefunded);
            boolean subscriptionGrant = "SUBSCRIPTION".equals(grant.getBucket());
            boolean periodStillCurrent = !subscriptionGrant
                    || subscriptionService.isCurrentPeriodOrder(order.getUserId(), order.getPaidAt());
            long available = wallet == null
                    ? 0L
                    : subscriptionGrant
                            ? wallet.getSubBalanceMicros().amount()
                                    - wallet.getSubHeldMicros().amount()
                            : wallet.getPackBalanceMicros().amount()
                                    - wallet.getPackHeldMicros().amount();
            boolean unusedGrant = grant.getRemainingMicros() == grant.getAmountMicros();
            if (refundMicros > 0 && wallet != null && unusedGrant && periodStillCurrent && available >= refundMicros) {
                if (subscriptionGrant) {
                    walletService.refundSubscriptionCredit(
                            order.getUserId(), Micros.of(refundMicros), order.getOrderNo(), refund.getRefundNo());
                } else {
                    walletService.refundPackCredit(
                            order.getUserId(), Micros.of(refundMicros), order.getOrderNo(), refund.getRefundNo());
                }
                if (fullyRefunded) {
                    creditGrantMapper.markRefunded(grant.getId(), refund.getRefundNo(), now);
                    if (subscriptionGrant) {
                        subscriptionService.expirePeriodFundedBy(order.getUserId(), order.getPaidAt(), now);
                    }
                }
                clawedBack = true;
            } else if (refundMicros > 0) {
                recordRefundShortfall(order, refund, refundMicros);
            }
        }
        if ("PAID".equals(order.getStatus()) || "PARTIAL_REFUNDED".equals(order.getStatus())) {
            orderMapper.markRefunded(order.getOrderNo(), fullyRefunded ? "REFUNDED" : "PARTIAL_REFUNDED", now);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderNo", order.getOrderNo());
        payload.put("refundNo", refund.getRefundNo());
        payload.put("userId", order.getUserId());
        payload.put("amountFen", refund.getAmountFen());
        payload.put("includedMicros", order.getIncludedMicros());
        payload.put("source", source);
        writeOutbox("PAYMENT_REFUNDED", order.getOrderNo(), payload, now);
        notificationService.refundSettled(
                refund.getRefundNo(), order.getUserId(), order.getOrderNo(), refund.getAmountFen());
        metrics.refund("SUCCESS");
        log.info(
                "payment refund succeeded",
                StructuredArguments.kv("event", "payment_refund_succeeded"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("refundNo", refund.getRefundNo()),
                StructuredArguments.kv("orderNo", order.getOrderNo()),
                StructuredArguments.kv("amountFen", refund.getAmountFen()),
                StructuredArguments.kv("creditsClawedBack", clawedBack),
                StructuredArguments.kv("source", source));
        return true;
    }

    /**
     * D3: credits to claw back for this refund = cumulative proportional target after this refund
     * minus the target already clawed by earlier refunds (ceil to the micro, never above the grant).
     */
    private static long clawbackForRefund(
            PaymentOrderRow order, RefundOrderRow refund, long successSum, boolean fullyRefunded) {
        long included = order.getIncludedMicros();
        long orderFen = order.getAmountFen();
        long before = Math.max(0L, successSum - refund.getAmountFen());
        long targetBefore = before == 0 ? 0L : proportionalCeil(included, before, orderFen);
        long targetAfter = fullyRefunded ? included : proportionalCeil(included, successSum, orderFen);
        long cappedAfter = Math.min(included, targetAfter);
        return Math.max(0L, cappedAfter - Math.min(included, targetBefore));
    }

    private static long proportionalCeil(long total, long part, long whole) {
        if (total <= 0 || part <= 0 || whole <= 0) {
            return 0L;
        }
        java.math.BigInteger num = java.math.BigInteger.valueOf(total).multiply(java.math.BigInteger.valueOf(part));
        java.math.BigInteger den = java.math.BigInteger.valueOf(whole);
        return num.add(den.subtract(java.math.BigInteger.ONE)).divide(den).longValue();
    }

    /** Marks an APPLYING refund FAILED (channel failure callback or query). */
    @Transactional(rollbackFor = Exception.class)
    public boolean markRefundFailed(String refundNo, String channelRefundNo, String reason) {
        RefundOrderRow refund = refundOrderMapper.selectByRefundNoForUpdate(refundNo);
        if (refund == null) {
            throw new ApiException(ErrorCode.REFUND_NOT_FOUND);
        }
        if (!"APPLYING".equals(refund.getStatus())) {
            return false;
        }
        int updated = refundOrderMapper.markFailed(refundNo, channelRefundNo, reason, clock.instant());
        if (updated == 1) {
            metrics.refund("FAILED");
            log.warn(
                    "payment refund failed",
                    StructuredArguments.kv("event", "payment_refund_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("refundNo", refundNo),
                    StructuredArguments.kv("reason", reason));
            return true;
        }
        return false;
    }

    /** Records a reconciliation diff when a refund succeeded at the channel but credits were not unused. */
    private void recordRefundShortfall(PaymentOrderRow order, RefundOrderRow refund, long refundMicros) {
        Instant now = clock.instant();
        LocalDate bizDate = calendar.bizDate(now);
        long runId = reconciliationSink.ensureRun("PAYMENT", bizDate, now);
        reconciliationSink.insertItem(new ReconciliationSink.NewReconItem(
                runId,
                "PAYMENT",
                null,
                order.getOrderNo(),
                refundMicros,
                0L,
                refundMicros,
                "REFUND_CREDITS_SHORTFALL",
                "OPEN",
                "refundNo=" + refund.getRefundNo() + "; credits were used/held at refund confirmation",
                now,
                "refund_shortfall:" + refund.getRefundNo()));
        metrics.reconDiffOpen("PAYMENT", "REFUND_CREDITS_SHORTFALL");
        log.error(
                "refund succeeded at channel but credits could not be clawed back",
                StructuredArguments.kv("event", "recon_diff_created"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("orderNo", order.getOrderNo()),
                StructuredArguments.kv("refundNo", refund.getRefundNo()));
    }

    private void writeOutbox(String eventType, String orderNo, Map<String, Object> payload, Instant now) {
        payload.put("eventType", eventType);
        try {
            outboxAppender.append(eventType, "PAYMENT_ORDER", orderNo, objectMapper.writeValueAsString(payload), now);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize outbox payload", e);
        }
    }

    private static ErrorCode mapRejectedResult(String result) {
        return switch (result) {
            case "REJECTED_ORDER_NOT_FOUND" -> ErrorCode.PAYMENT_ORDER_NOT_FOUND;
            case "REJECTED_AMOUNT_MISMATCH", "REJECTED_REFUND_AMOUNT_MISMATCH" -> ErrorCode.PAYMENT_AMOUNT_MISMATCH;
            case "REJECTED_REFUND_NOT_FOUND" -> ErrorCode.REFUND_NOT_FOUND;
            default -> ErrorCode.CONFLICT;
        };
    }

    /** Result of processing a verified callback. */
    public enum CallbackOutcome {
        PROCESSED,
        IDEMPOTENT
    }
}
