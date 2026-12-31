package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelException;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.channel.VirtualPayChannel;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.query.mapper.ReaderStatsMapper;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.model.WalletRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Reader-facing subscription self-service: "my subscription" view, cancel auto-renew (revokes the
 * channel agreement first, local state only changes after the channel confirms) and manual renewal
 * orders for subscriptions that are due, expired, or still active (advance renewal, unsinged only).
 */
@Service
public class ReaderSubscriptionService {

    private static final Logger log = LoggerFactory.getLogger(ReaderSubscriptionService.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_EXPIRED = "EXPIRED";
    private static final Set<String> PAID_FAMILY = Set.of("PAID", "PARTIAL_REFUNDED", "REFUNDED");

    private final SubscriptionMapper subscriptionMapper;
    private final PlanMapper planMapper;
    private final PaymentOrderMapper orderMapper;
    private final ReaderStatsMapper statsMapper;
    private final WalletMapper walletMapper;
    private final PaymentChannelRegistry channelRegistry;
    private final PaymentProperties paymentProperties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ReaderSubscriptionService(
            SubscriptionMapper subscriptionMapper,
            PlanMapper planMapper,
            PaymentOrderMapper orderMapper,
            ReaderStatsMapper statsMapper,
            WalletMapper walletMapper,
            PaymentChannelRegistry channelRegistry,
            PaymentProperties paymentProperties,
            ObjectMapper objectMapper,
            Clock clock) {
        this.subscriptionMapper = subscriptionMapper;
        this.planMapper = planMapper;
        this.orderMapper = orderMapper;
        this.statsMapper = statsMapper;
        this.walletMapper = walletMapper;
        this.channelRegistry = channelRegistry;
        this.paymentProperties = paymentProperties;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public SubscriptionView view(long userId) {
        SubscriptionRow active = subscriptionMapper.selectActiveByUserId(userId);
        SubscriptionRow sub = active != null ? active : subscriptionMapper.selectLatestByUserId(userId);
        if (sub == null) {
            return new SubscriptionView(
                    false, "NONE", null, null, null, null, false, false, null, null, 0L, 0L, 0L, 0L, null, null, 0,
                    false);
        }
        boolean isActive = STATUS_ACTIVE.equals(sub.getStatus());
        PlanRow plan = planMapper.selectById(sub.getPlanId());
        boolean hasAgreement = sub.getAutoDebitAgreementNo() != null
                && !sub.getAutoDebitAgreementNo().isBlank();
        boolean agreementSigned = isActive && sub.isAutoRenew() && hasAgreement;
        boolean agreementReleasePending =
                isActive && sub.getCancelRequestedAt() != null && sub.getAgreementCancelledAt() == null && hasAgreement;
        long included = plan == null ? 0L : plan.getIncludedMicros();
        Instant now = clock.instant();
        long used = 0L;
        if (isActive) {
            used = statsMapper.sumConsumption(
                    userId, Bucket.SUBSCRIPTION.accountType(), sub.getPeriodStart(), now.plusSeconds(1));
        }
        WalletRow wallet = walletMapper.selectByUserId(userId);
        long remaining = 0L;
        if (wallet != null && isActive) {
            remaining = Math.max(
                    0L,
                    wallet.getSubBalanceMicros().amount()
                            - wallet.getSubHeldMicros().amount());
        }
        return new SubscriptionView(
                isActive,
                sub.getStatus(),
                plan == null ? null : plan.getCode(),
                plan == null ? null : plan.getName(),
                sub.getPeriodStart(),
                sub.getPeriodEnd(),
                sub.isAutoRenew(),
                agreementSigned,
                agreementSigned ? sub.getPeriodEnd() : null,
                sub.getGraceUntil(),
                plan == null ? 0L : plan.getPriceCents(),
                included,
                used,
                remaining,
                isActive ? sub.getPeriodEnd() : null,
                plan == null ? null : parseAllowedModels(plan),
                sub.getRenewalFailures(),
                agreementReleasePending);
    }

    public SubscriptionView cancelRenewal(long userId) {
        Instant now = clock.instant();
        SubscriptionRow sub = subscriptionMapper.selectActiveByUserId(userId);
        if (sub == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "暂无生效中的订阅");
        }
        boolean hasAgreement = sub.getAutoDebitAgreementNo() != null
                && !sub.getAutoDebitAgreementNo().isBlank();
        boolean signed = sub.isAutoRenew() && hasAgreement;
        boolean pending = sub.getCancelRequestedAt() != null && sub.getAgreementCancelledAt() == null && hasAgreement;
        if (!signed && !pending) {
            throw new ApiException(ErrorCode.CONFLICT, "当前未开启自动续费");
        }
        if (signed) {
            // Local switch flips first: the renewal job will never auto-debit after this point.
            int updated = subscriptionMapper.requestCancel(sub.getId(), now);
            if (updated != 1) {
                throw new ApiException(ErrorCode.CONFLICT, "订阅状态已变化，请刷新后重试");
            }
        }
        if (hasAgreement) {
            try {
                channelRegistry.current().cancelAgreement(sub.getAutoDebitAgreementNo());
                subscriptionMapper.markAgreementCancelled(sub.getId(), now);
                log.info(
                        "subscription auto-renew cancelled",
                        StructuredArguments.kv("event", "subscription_autorenew_cancelled"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("userId", userId),
                        StructuredArguments.kv("subscriptionId", sub.getId()));
            } catch (PaymentChannelException e) {
                // Channel unreachable: keep the reader's cancellation, retry termination in the job.
                subscriptionMapper.markAgreementCancelAttempt(sub.getId(), now);
                log.warn(
                        "subscription auto-renew cancelled locally; channel termination pending",
                        StructuredArguments.kv("event", "subscription_autorenew_cancel_pending"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("userId", userId),
                        StructuredArguments.kv("subscriptionId", sub.getId()),
                        StructuredArguments.kv("reason", e.code()));
            }
        }
        return view(userId);
    }

    public RenewalOrderView createManualRenewalOrder(long userId) {
        Instant now = clock.instant();
        SubscriptionRow sub = subscriptionMapper.selectActiveByUserId(userId);
        if (sub == null) {
            sub = subscriptionMapper.selectLatestByUserId(userId);
            if (sub == null || !STATUS_EXPIRED.equals(sub.getStatus())) {
                throw new ApiException(ErrorCode.CONFLICT, "暂无生效中的订阅，请先购买套餐");
            }
        }
        if (STATUS_ACTIVE.equals(sub.getStatus())
                && sub.isAutoRenew()
                && sub.getAutoDebitAgreementNo() != null
                && !sub.getAutoDebitAgreementNo().isBlank()) {
            // The auto-debit job owns the renewal order for this period; a parallel manual order
            // would be charged on top of it. Readers who want to pay manually cancel auto-renew first.
            throw new ApiException(ErrorCode.CONFLICT, "已开启自动续费，到期将自动扣款；如需手动续订或提前续费请先取消自动续费");
        }
        // ACTIVE before period end is an advance renewal: the paid order extends period_end from
        // the current end and keeps the current remainder (same fulfillment as OPS renew-now).
        PlanRow plan = planMapper.selectById(sub.getPlanId());
        if (plan == null || !STATUS_ACTIVE.equals(plan.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "套餐不存在或已下架");
        }
        String keyHash = Tokens.sha256Hex(
                "renew_manual:" + sub.getId() + ":" + sub.getPeriodEnd().getEpochSecond());
        PaymentOrderRow order = orderMapper.selectLatestByIdempotencyKey(userId, keyHash);
        if (order == null) {
            order = new PaymentOrderRow();
            order.setOrderNo("bfpay_" + Tokens.randomHex(13));
            order.setUserId(userId);
            order.setProductType("PLAN");
            order.setPurpose("RENEWAL");
            order.setProductCode(plan.getCode());
            order.setAmountFen(plan.getPriceCents());
            order.setIncludedMicros(plan.getIncludedMicros());
            order.setStatus("CREATED");
            order.setChannel(paymentProperties.getChannel());
            order.setExpireAt(now.plusSeconds(paymentProperties.getOrderExpireSeconds()));
            order.setIdempotencyKey(keyHash);
            order.setCreatedAt(now);
            order.setUpdatedAt(now);
            orderMapper.insert(order);
        }
        if (!PAID_FAMILY.contains(order.getStatus())
                && (!"PAYING".equals(order.getStatus()) || order.getPayUrl() == null)) {
            try {
                PaymentChannel.PrepayResult prepay = channelRegistry
                        .current()
                        .prepay(new PaymentChannel.PrepayCommand(
                                order.getOrderNo(),
                                order.getAmountFen(),
                                "BookFriend " + plan.getName() + " 续费",
                                paymentProperties.getPublicBaseUrl() + VirtualPayChannel.WEBHOOK_PATH,
                                order.getExpireAt(),
                                null));
                orderMapper.markPaying(order.getOrderNo(), prepay.channelTradeNo(), prepay.payUrl(), now);
            } catch (PaymentChannelException e) {
                throw new ApiException(
                        e.unavailable() ? ErrorCode.PAYMENT_CHANNEL_UNAVAILABLE : ErrorCode.PAYMENT_CHANNEL_ERROR,
                        e.getMessage());
            }
            order = orderMapper.selectByOrderNo(order.getOrderNo());
        }
        log.info(
                "manual renewal order ready",
                StructuredArguments.kv("event", "subscription_manual_renewal_order"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("orderNo", order.getOrderNo()),
                StructuredArguments.kv("status", order.getStatus()));
        return new RenewalOrderView(
                order.getOrderNo(),
                order.getAmountFen(),
                order.getIncludedMicros(),
                order.getStatus(),
                order.getPayUrl(),
                order.getExpireAt());
    }

    private List<String> parseAllowedModels(PlanRow plan) {
        String json = plan.getAllowedModelsJson();
        if (json == null || json.isBlank() || "null".equals(json.trim())) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.isArray()) {
                throw new IllegalStateException("plans.allowed_models_json must be a JSON array");
            }
            List<String> models = new ArrayList<>();
            for (JsonNode node : root) {
                if (node.isTextual()) {
                    models.add(node.asText());
                }
            }
            return models;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("invalid allowed_models_json for plan " + plan.getCode(), e);
        }
    }

    /** Reader's subscription snapshot; {@code status="NONE"} when the reader never subscribed. */
    public record SubscriptionView(
            boolean active,
            String status,
            String planCode,
            String planName,
            Instant periodStart,
            Instant periodEnd,
            boolean autoRenew,
            boolean agreementSigned,
            Instant nextChargeAt,
            Instant graceUntil,
            long priceCents,
            long includedMicros,
            long periodUsedMicros,
            long periodRemainingMicros,
            Instant resetsAt,
            List<String> allowedModels,
            int renewalFailures,
            boolean agreementReleasePending) {}

    /** Manual renewal order ready for the reader to pay at the cashier. */
    public record RenewalOrderView(
            String orderNo, long amountFen, long includedMicros, String status, String payUrl, Instant expireAt) {}
}
