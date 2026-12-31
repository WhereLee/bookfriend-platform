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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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
    private final SubscriptionService subscriptionService;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ReaderSubscriptionService(
            SubscriptionMapper subscriptionMapper,
            PlanMapper planMapper,
            PaymentOrderMapper orderMapper,
            ReaderStatsMapper statsMapper,
            WalletMapper walletMapper,
            PaymentChannelRegistry channelRegistry,
            PaymentProperties paymentProperties,
            SubscriptionService subscriptionService,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.subscriptionMapper = subscriptionMapper;
        this.planMapper = planMapper;
        this.orderMapper = orderMapper;
        this.statsMapper = statsMapper;
        this.walletMapper = walletMapper;
        this.channelRegistry = channelRegistry;
        this.paymentProperties = paymentProperties;
        this.subscriptionService = subscriptionService;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    public SubscriptionView view(long userId) {
        SubscriptionRow active = subscriptionMapper.selectActiveByUserId(userId);
        SubscriptionRow sub = active != null ? active : subscriptionMapper.selectLatestByUserId(userId);
        if (sub == null) {
            return new SubscriptionView(
                    false, "NONE", null, null, null, null, false, false, null, null, 0L, 0L, 0L, 0L, null, null, 0,
                    false, null);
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
        PendingPlanChange pendingChange = null;
        if (isActive && sub.getPendingPlanId() != null) {
            PlanRow target = planMapper.selectById(sub.getPendingPlanId());
            if (target != null) {
                pendingChange = new PendingPlanChange(
                        target.getCode(),
                        target.getName(),
                        target.getPriceCents(),
                        target.getIncludedMicros(),
                        target.getPeriodDays(),
                        sub.getPendingPlanRequestedAt());
            }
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
                agreementReleasePending,
                pendingChange);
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

    /**
     * Requests a plan change taking effect at the next period rollover (D2: no proration, no refund
     * of the difference, current period benefits and balance untouched). The next renewal — manual
     * or auto-debit — charges and activates the target plan. Blocked while an unpaid renewal order
     * exists, because that order was already priced for the previous target.
     */
    @Transactional(rollbackFor = Exception.class)
    public SubscriptionView changePlan(long userId, String rawPlanCode) {
        String planCode = rawPlanCode == null ? "" : rawPlanCode.trim();
        if (planCode.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请选择目标套餐");
        }
        Instant now = clock.instant();
        SubscriptionRow sub = subscriptionMapper.selectActiveByUserIdForUpdate(userId);
        if (sub == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "暂无生效中的订阅");
        }
        PlanRow target = planMapper.selectByCode(planCode);
        if (target == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "套餐不存在");
        }
        if (!STATUS_ACTIVE.equals(target.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "套餐已下架，无法变更为该套餐");
        }
        if (target.getId().equals(sub.getPlanId())) {
            throw new ApiException(ErrorCode.CONFLICT, "已是当前套餐，无需变更");
        }
        requireNoOpenRenewalOrder(userId, now, "变更套餐");
        if (subscriptionMapper.requestPlanChange(sub.getId(), target.getId(), now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "订阅状态已变化，请刷新后重试");
        }
        log.info(
                "reader requested plan change",
                StructuredArguments.kv("event", "subscription_plan_change_requested"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("subscriptionId", sub.getId()),
                StructuredArguments.kv("fromPlanId", sub.getPlanId()),
                StructuredArguments.kv("toPlanId", target.getId()),
                StructuredArguments.kv("effectiveAt", sub.getPeriodEnd().toString()));
        return view(userId);
    }

    /** Withdraws the pending plan change; the current plan simply renews as before. */
    @Transactional(rollbackFor = Exception.class)
    public SubscriptionView cancelPlanChange(long userId) {
        Instant now = clock.instant();
        SubscriptionRow sub = subscriptionMapper.selectActiveByUserIdForUpdate(userId);
        if (sub == null || sub.getPendingPlanId() == null) {
            throw new ApiException(ErrorCode.CONFLICT, "没有待生效的套餐变更");
        }
        requireNoOpenRenewalOrder(userId, now, "撤销套餐变更");
        subscriptionMapper.clearPlanChange(sub.getId(), now);
        log.info(
                "reader withdrew plan change",
                StructuredArguments.kv("event", "subscription_plan_change_withdrawn"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("subscriptionId", sub.getId()));
        return view(userId);
    }

    private void requireNoOpenRenewalOrder(long userId, Instant now, String action) {
        if (orderMapper.selectOpenRenewal(userId, now) != null) {
            throw new ApiException(ErrorCode.CONFLICT, "有一笔未完成的续费订单，请先完成支付或等待订单过期后再" + action);
        }
    }

    public RenewalOrderView createManualRenewalOrder(long userId) {
        Instant now = clock.instant();
        // The order row is created under the subscription row lock so a concurrent plan change
        // (which takes the same lock and refuses while an unpaid renewal order exists) cannot make
        // the priced plan and the fulfilled plan disagree. Prepay runs after that transaction.
        ManualRenewalOrder prepared = transactionTemplate.execute(status -> prepareManualRenewalOrder(userId, now));
        if (prepared == null) {
            throw new ApiException(ErrorCode.CONFLICT, "暂无生效中的订阅，请先购买套餐");
        }
        PaymentOrderRow order = prepared.order();
        PlanRow plan = prepared.plan();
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
                StructuredArguments.kv("planCode", plan.getCode()),
                StructuredArguments.kv("status", order.getStatus()));
        return new RenewalOrderView(
                order.getOrderNo(),
                order.getAmountFen(),
                order.getIncludedMicros(),
                order.getStatus(),
                order.getPayUrl(),
                order.getExpireAt());
    }

    private ManualRenewalOrder prepareManualRenewalOrder(long userId, Instant now) {
        SubscriptionRow sub = subscriptionMapper.selectActiveByUserIdForUpdate(userId);
        if (sub == null) {
            sub = subscriptionMapper.selectLatestByUserIdForUpdate(userId);
            if (sub == null || !STATUS_EXPIRED.equals(sub.getStatus())) {
                return null;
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
        // With a pending plan change the order is priced for — and fulfilled as — the target plan.
        PlanRow plan = subscriptionService.effectiveRenewalPlan(sub);
        if (plan == null || !STATUS_ACTIVE.equals(plan.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "套餐不存在或已下架");
        }
        String keyHash = Tokens.sha256Hex(
                "renew_manual:" + sub.getId() + ":" + sub.getPeriodEnd().getEpochSecond() + ":" + plan.getCode());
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
        return new ManualRenewalOrder(order, plan);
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
            boolean agreementReleasePending,
            PendingPlanChange pendingChange) {}

    /** Next-period plan change requested by the reader; applied by the next renewal. */
    public record PendingPlanChange(
            String planCode,
            String planName,
            long priceCents,
            long includedMicros,
            int periodDays,
            Instant requestedAt) {}

    private record ManualRenewalOrder(PaymentOrderRow order, PlanRow plan) {}

    /** Manual renewal order ready for the reader to pay at the cashier. */
    public record RenewalOrderView(
            String orderNo, long amountFen, long includedMicros, String status, String payUrl, Instant expireAt) {}
}
