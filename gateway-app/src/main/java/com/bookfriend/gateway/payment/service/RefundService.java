package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.aop.Idempotent;
import com.bookfriend.gateway.billing.mapper.CreditGrantMapper;
import com.bookfriend.gateway.billing.model.CreditGrantRow;
import com.bookfriend.gateway.billing.service.SubscriptionService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelException;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Clock;
import java.time.Instant;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Refund application for unused credit packs: validates eligibility under row locks, creates an
 * APPLYING refund order, then calls the channel outside the DB transaction (idempotent by refund
 * number); completion arrives via callback or the repair job querying the channel.
 */
@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);
    private static final String TYPE_PACK = "PACK";
    private static final String TYPE_PLAN = "PLAN";
    private static final String DEFAULT_REASON = "未使用额度包退款";

    private final RefundOrderMapper refundOrderMapper;
    private final PaymentOrderMapper orderMapper;
    private final CreditGrantMapper creditGrantMapper;
    private final WalletMapper walletMapper;
    private final PaymentChannelRegistry channelRegistry;
    private final SubscriptionService subscriptionService;
    private final PaymentFulfillmentService fulfillmentService;
    private final GatewayMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public RefundService(
            RefundOrderMapper refundOrderMapper,
            PaymentOrderMapper orderMapper,
            CreditGrantMapper creditGrantMapper,
            WalletMapper walletMapper,
            PaymentChannelRegistry channelRegistry,
            SubscriptionService subscriptionService,
            PaymentFulfillmentService fulfillmentService,
            GatewayMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.refundOrderMapper = refundOrderMapper;
        this.orderMapper = orderMapper;
        this.creditGrantMapper = creditGrantMapper;
        this.walletMapper = walletMapper;
        this.channelRegistry = channelRegistry;
        this.subscriptionService = subscriptionService;
        this.fulfillmentService = fulfillmentService;
        this.metrics = metrics;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    /** Applies a full refund of an unused credit-pack order; safe to retry with the same idempotency key. */
    @Idempotent(scope = "refund", key = "#idempotencyKey")
    public RefundView apply(long userId, String orderNo, Long amountFen, String reason, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少 Idempotency-Key 请求头");
        }
        String cleanReason = reason == null || reason.isBlank() ? DEFAULT_REASON : truncate(reason.trim());
        return doApply(userId, orderNo, amountFen, cleanReason, false);
    }

    /** Ops-initiated refund for any reader's PAID credit-pack order (reason already validated). */
    @Idempotent(scope = "ops_refund", key = "#idempotencyKey", userId = "#operatorId")
    public RefundView applyByOps(
            long operatorId, String orderNo, Long amountFen, String reason, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少 Idempotency-Key 请求头");
        }
        return doApply(operatorId, orderNo, amountFen, truncate(reason), true);
    }

    private RefundView doApply(long callerUserId, String orderNo, Long amountFen, String cleanReason, boolean byOps) {
        RefundOrderRow refund = transactionTemplate.execute(
                status -> createOrLoadApplying(callerUserId, orderNo, amountFen, cleanReason, byOps));
        if (refund == null) {
            throw new IllegalStateException("refund creation returned no row");
        }
        PaymentChannel channel = channelRegistry.current();
        try {
            PaymentChannel.RefundResult result = channel.refund(new PaymentChannel.RefundCommand(
                    refund.getRefundNo(), refund.getOrderNo(), refund.getAmountFen(), refund.getReason()));
            refundOrderMapper.updateChannelRefundNo(refund.getRefundNo(), result.channelRefundNo());
            if ("SUCCESS".equals(result.status())) {
                fulfillmentService.confirmRefundSuccess(refund.getRefundNo(), result.channelRefundNo(), "CHANNEL_SYNC");
            } else if ("FAILED".equals(result.status())) {
                fulfillmentService.markRefundFailed(
                        refund.getRefundNo(), result.channelRefundNo(), "CHANNEL_REFUND_FAILED");
            }
        } catch (PaymentChannelException e) {
            if (e.unavailable()) {
                metrics.refund("CHANNEL_UNAVAILABLE");
                log.warn(
                        "refund channel unavailable; refund stays APPLYING for repair",
                        StructuredArguments.kv("event", "payment_refund_channel_unavailable"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("refundNo", refund.getRefundNo()),
                        StructuredArguments.kv("reason", e.code()));
                throw new ApiException(ErrorCode.PAYMENT_CHANNEL_UNAVAILABLE);
            }
            if ("REFUND_EXCEEDS_PAID_AMOUNT".equals(e.code())) {
                fulfillmentService.markRefundFailed(refund.getRefundNo(), null, "REFUND_EXCEEDS_PAID_AMOUNT");
                throw new ApiException(ErrorCode.REFUND_EXCEEDS_PAID_AMOUNT);
            }
            fulfillmentService.markRefundFailed(refund.getRefundNo(), null, e.code());
            throw new ApiException(ErrorCode.PAYMENT_CHANNEL_ERROR, e.getMessage());
        }
        return view(refundOrderMapper.selectByRefundNo(refund.getRefundNo()));
    }

    public RefundView getRefund(long userId, String refundNo) {
        RefundOrderRow refund = refundOrderMapper.selectByRefundNo(refundNo);
        if (refund == null || refund.getUserId() != userId) {
            throw new ApiException(ErrorCode.REFUND_NOT_FOUND);
        }
        return view(refund);
    }

    /** D3: credits clawed back by this refund = cumulative proportional target delta (ceil). */
    private static long expectedClawback(PaymentOrderRow order, long alreadyRefundedFen, long amountFen) {
        long included = order.getIncludedMicros();
        long orderFen = order.getAmountFen();
        long before = Math.max(0L, alreadyRefundedFen);
        long after = before + amountFen;
        long targetBefore = before == 0 ? 0L : proportionalCeil(included, before, orderFen);
        long targetAfter = after >= orderFen ? included : proportionalCeil(included, after, orderFen);
        return Math.max(0L, Math.min(included, targetAfter) - Math.min(included, targetBefore));
    }

    private static long proportionalCeil(long total, long part, long whole) {
        if (total <= 0 || part <= 0 || whole <= 0) {
            return 0L;
        }
        java.math.BigInteger num = java.math.BigInteger.valueOf(total).multiply(java.math.BigInteger.valueOf(part));
        java.math.BigInteger den = java.math.BigInteger.valueOf(whole);
        return num.add(den.subtract(java.math.BigInteger.ONE)).divide(den).longValue();
    }

    private RefundOrderRow createOrLoadApplying(
            long callerUserId, String orderNo, Long requestedAmountFen, String reason, boolean byOps) {
        PaymentOrderRow order = orderMapper.selectByOrderNoForUpdate(orderNo);
        if (order == null || (!byOps && order.getUserId() != callerUserId)) {
            throw new ApiException(ErrorCode.PAYMENT_ORDER_NOT_FOUND);
        }
        if ("REFUNDED".equals(order.getStatus())) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED, "订单已退款");
        }
        if (!"PAID".equals(order.getStatus()) && !"PARTIAL_REFUNDED".equals(order.getStatus())) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED, "订单当前状态不可退款");
        }
        long alreadyRefunded = refundOrderMapper.sumSuccessByOrder(orderNo);
        long remainingFen = order.getAmountFen() - alreadyRefunded;
        if (remainingFen <= 0) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED, "订单已退款");
        }
        long amountFen = requestedAmountFen == null ? remainingFen : requestedAmountFen;
        if (amountFen <= 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "退款金额必须大于 0");
        }
        if (amountFen > remainingFen) {
            throw new ApiException(ErrorCode.REFUND_EXCEEDS_PAID_AMOUNT);
        }
        if (!TYPE_PACK.equals(order.getProductType()) && !TYPE_PLAN.equals(order.getProductType())) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED, "该订单类型不支持退款");
        }
        if (TYPE_PLAN.equals(order.getProductType()) && !byOps) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED, "订阅套餐不支持自助退款，请联系运营处理");
        }
        if (TYPE_PLAN.equals(order.getProductType()) && (amountFen != order.getAmountFen() || alreadyRefunded > 0)) {
            // D3: a subscription period is indivisible — PLAN/RENEWAL orders are full-refund only.
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED, "订阅套餐订单仅支持全额退款");
        }
        RefundOrderRow active = refundOrderMapper.selectActiveByOrderNo(orderNo);
        if (active != null && "APPLYING".equals(active.getStatus())) {
            // Concurrent duplicate application reuses the in-flight refund instead of double-charging.
            return active;
        }
        // A previous SUCCESS refund is already counted in remainingFen (partial refunds); only the
        // full-refund case is blocked above by remainingFen <= 0.
        CreditGrantRow grant = creditGrantMapper.selectByIdempotencyKeyForUpdate("pay:" + orderNo);
        if (grant == null || grant.getRefundedAt() != null) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED);
        }
        if (grant.getRemainingMicros() != grant.getAmountMicros()) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED_CREDITS_USED);
        }
        boolean subscriptionGrant = "SUBSCRIPTION".equals(grant.getBucket());
        if (subscriptionGrant && !subscriptionService.isCurrentPeriodOrder(order.getUserId(), order.getPaidAt())) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED, "仅支持退款由当前生效订阅周期对应的订单");
        }
        WalletRow wallet = walletMapper.selectForUpdate(order.getUserId());
        if (wallet == null) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED_CREDITS_USED);
        }
        // D3: the wallet must hold the credits this refund will claw back (the cumulative
        // proportional share), not the whole grant, so consecutive partial refunds work.
        long expectedClawback = expectedClawback(order, alreadyRefunded, amountFen);
        if (subscriptionGrant) {
            if (wallet.getSubHeldMicros().isPositive()
                    || wallet.getSubBalanceMicros().amount() < expectedClawback) {
                throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED_CREDITS_USED);
            }
        } else if (wallet.getPackHeldMicros().isPositive()
                || wallet.getPackBalanceMicros().amount() < expectedClawback) {
            throw new ApiException(ErrorCode.REFUND_NOT_ALLOWED_CREDITS_USED);
        }
        // sumActiveByOrder counts APPLYING + SUCCESS; SUCCESS refunds are already deducted from
        // remainingFen, so only the in-flight APPLYING amounts compete with this request.
        long inFlightFen = refundOrderMapper.sumActiveByOrder(orderNo) - alreadyRefunded;
        if (inFlightFen + amountFen > remainingFen) {
            throw new ApiException(ErrorCode.REFUND_EXCEEDS_PAID_AMOUNT);
        }
        Instant now = clock.instant();
        RefundOrderRow refund = new RefundOrderRow();
        refund.setRefundNo("brf_" + Tokens.randomHex(13));
        refund.setOrderNo(orderNo);
        refund.setUserId(order.getUserId());
        refund.setAmountFen(amountFen);
        refund.setReason(reason);
        refund.setStatus("APPLYING");
        refund.setCreatedAt(now);
        refundOrderMapper.insert(refund);
        metrics.refund("APPLIED");
        log.info(
                "refund application accepted",
                StructuredArguments.kv("event", "payment_refund_applied"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("refundNo", refund.getRefundNo()),
                StructuredArguments.kv("orderNo", orderNo),
                StructuredArguments.kv("userId", order.getUserId()),
                StructuredArguments.kv("byOps", byOps),
                StructuredArguments.kv("amountFen", refund.getAmountFen()));
        return refund;
    }

    private static String truncate(String value) {
        return value.length() <= 255 ? value : value.substring(0, 255);
    }

    private static RefundView view(RefundOrderRow refund) {
        return new RefundView(
                refund.getRefundNo(),
                refund.getOrderNo(),
                refund.getAmountFen(),
                refund.getStatus(),
                refund.getFailReason(),
                refund.getCreatedAt(),
                refund.getFinishedAt());
    }

    /** Refund snapshot exposed to the owning reader. */
    public record RefundView(
            String refundNo,
            String orderNo,
            long amountFen,
            String status,
            String failReason,
            Instant createdAt,
            Instant finishedAt) {}
}
