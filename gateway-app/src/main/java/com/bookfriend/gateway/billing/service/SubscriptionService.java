package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.CreditGrantMapper;
import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.CreditGrantRow;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.reconciliation.service.ReconciliationDiffService;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.service.WalletService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Subscriptions and credit grants. Every grant is idempotent through the unique
 * {@code credit_grants.idempotency_key} and is booked through {@link WalletService} (balanced ledger).
 * Renewals only ever happen against a paid {@code RENEWAL} order; there is no free period rollover.
 */
@Service
public class SubscriptionService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_EXPIRED = "EXPIRED";
    private static final String SOURCE_SUBSCRIPTION = "SUBSCRIPTION";
    private static final String SOURCE_PACK = "PACK";

    private final SubscriptionMapper subscriptionMapper;
    private final PlanMapper planMapper;
    private final CreditPackMapper creditPackMapper;
    private final CreditGrantMapper creditGrantMapper;
    private final WalletService walletService;
    private final NotificationService notificationService;
    private final ReconciliationDiffService reconciliationDiffService;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public SubscriptionService(
            SubscriptionMapper subscriptionMapper,
            PlanMapper planMapper,
            CreditPackMapper creditPackMapper,
            CreditGrantMapper creditGrantMapper,
            WalletService walletService,
            NotificationService notificationService,
            ReconciliationDiffService reconciliationDiffService,
            GatewayMetrics metrics,
            Clock clock) {
        this.subscriptionMapper = subscriptionMapper;
        this.planMapper = planMapper;
        this.creditPackMapper = creditPackMapper;
        this.creditGrantMapper = creditGrantMapper;
        this.walletService = walletService;
        this.notificationService = notificationService;
        this.reconciliationDiffService = reconciliationDiffService;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Subscribes a reader without an auto-renew agreement (seed / direct activation paths). */
    @Transactional(rollbackFor = Exception.class)
    public SubscriptionRow subscribe(long userId, String planCode) {
        return subscribe(userId, planCode, null);
    }

    /**
     * Subscribes a reader and grants the first period's included credits. A non-null agreement
     * number (signed on the cashier page) switches auto-renew on; otherwise it stays off.
     */
    @Transactional(rollbackFor = Exception.class)
    public SubscriptionRow subscribe(long userId, String planCode, String agreementNo) {
        PlanRow plan = requirePlan(planCode);
        Instant now = clock.instant();
        if (subscriptionMapper.selectActiveByUserId(userId, clock.instant()) != null) {
            throw new ApiException(ErrorCode.CONFLICT, "已有生效中的订阅");
        }
        SubscriptionRow subscription = new SubscriptionRow();
        subscription.setUserId(userId);
        subscription.setPlanId(plan.getId());
        subscription.setStatus(STATUS_ACTIVE);
        subscription.setPeriodStart(now);
        subscription.setPeriodEnd(now.plus(plan.getPeriodDays(), ChronoUnit.DAYS));
        subscription.setAutoRenew(agreementNo != null && !agreementNo.isBlank());
        subscription.setAutoDebitAgreementNo(agreementNo == null || agreementNo.isBlank() ? null : agreementNo);
        subscription.setCreatedAt(now);
        subscription.setUpdatedAt(now);
        subscriptionMapper.insert(subscription);
        grantPeriodIfAbsent(subscription, plan, now);
        return subscription;
    }

    /**
     * Grants a credit pack idempotently (key is unique per purchase/order). Returns {@code false}
     * when the same idempotency key was already granted.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean grantPack(long userId, String packCode, String idempotencyKey, Long paymentOrderId) {
        CreditPackRow pack = creditPackMapper.selectByCode(packCode);
        if (pack == null || !STATUS_ACTIVE.equals(pack.getStatus())) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "额度包不存在或已下架");
        }
        Instant now = clock.instant();
        boolean inserted = insertGrantRow(
                userId,
                SOURCE_PACK,
                Bucket.PACK.name(),
                pack.getIncludedMicros(),
                null,
                null,
                idempotencyKey,
                paymentOrderId,
                now);
        if (!inserted) {
            return false;
        }
        walletService.applyGrant(userId, Bucket.PACK, Micros.of(pack.getIncludedMicros()), "PACK_GRANT", packCode);
        return true;
    }

    /**
     * Fulfils a paid PACK order using the order snapshot amount: inserts the PACK grant under
     * idempotency key {@code pay:{orderNo}} and credits the pack bucket via the ledger.
     */
    @Transactional(rollbackFor = Exception.class)
    public void grantPackForOrder(long userId, long includedMicros, String orderNo, long paymentOrderId) {
        Instant now = clock.instant();
        boolean inserted = insertGrantRow(
                userId,
                SOURCE_PACK,
                Bucket.PACK.name(),
                includedMicros,
                null,
                null,
                "pay:" + orderNo,
                paymentOrderId,
                now);
        if (inserted) {
            walletService.applyGrant(userId, Bucket.PACK, Micros.of(includedMicros), "PACK_GRANT", orderNo);
        }
    }

    /**
     * Fulfils a paid PLAN purchase: activates a subscription when the reader has none active, then
     * grants the order snapshot credits under idempotency key {@code pay:{orderNo}}. When the payment
     * callback carried an auto-renew agreement number, it is bound to the new subscription.
     */
    @Transactional(rollbackFor = Exception.class)
    public void activatePaidPlan(
            long userId,
            String planCode,
            long includedMicros,
            String orderNo,
            long paymentOrderId,
            String agreementNo) {
        PlanRow plan = planMapper.selectByCode(planCode);
        Instant now = clock.instant();
        if (plan != null
                && STATUS_ACTIVE.equals(plan.getStatus())
                && subscriptionMapper.selectActiveByUserId(userId, clock.instant()) == null) {
            SubscriptionRow subscription = new SubscriptionRow();
            subscription.setUserId(userId);
            subscription.setPlanId(plan.getId());
            subscription.setStatus(STATUS_ACTIVE);
            subscription.setPeriodStart(now);
            subscription.setPeriodEnd(now.plus(plan.getPeriodDays(), ChronoUnit.DAYS));
            boolean signed = agreementNo != null && !agreementNo.isBlank();
            subscription.setAutoRenew(signed);
            subscription.setAutoDebitAgreementNo(signed ? agreementNo : null);
            subscription.setCreatedAt(now);
            subscription.setUpdatedAt(now);
            subscriptionMapper.insert(subscription);
        }
        boolean inserted = insertGrantRow(
                userId,
                SOURCE_SUBSCRIPTION,
                Bucket.SUBSCRIPTION.name(),
                includedMicros,
                now,
                null,
                "pay:" + orderNo,
                paymentOrderId,
                now);
        if (inserted) {
            walletService.applyGrant(
                    userId, Bucket.SUBSCRIPTION, Micros.of(includedMicros), "SUBSCRIPTION_GRANT", planCode);
        }
    }

    /**
     * Plan the next renewal charges and activates: the pending target plan when it is still on
     * sale, otherwise the current plan. Used by the renewal job and ops renew-now so pricing,
     * order product code and fulfilment all name the same plan.
     */
    /** True when {@code paidAt} falls inside the user's currently ACTIVE subscription period. */
    public boolean isCurrentPeriodOrder(long userId, Instant paidAt) {
        SubscriptionRow active = subscriptionMapper.selectActiveByUserId(userId, clock.instant());
        if (active == null || paidAt == null) {
            return false;
        }
        return !paidAt.isBefore(active.getPeriodStart()) && paidAt.isBefore(active.getPeriodEnd());
    }

    /**
     * Voids the current ACTIVE period after its funding order was refunded. Only expires when the
     * order still funds the active period; returns whether the subscription was expired.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean expirePeriodFundedBy(long userId, Instant orderPaidAt, Instant now) {
        SubscriptionRow active = subscriptionMapper.selectActiveByUserIdForUpdate(userId);
        if (active == null || orderPaidAt == null) {
            return false;
        }
        if (orderPaidAt.isBefore(active.getPeriodStart()) || !orderPaidAt.isBefore(active.getPeriodEnd())) {
            return false;
        }
        return subscriptionMapper.expire(active.getId(), now) == 1;
    }

    public PlanRow effectiveRenewalPlan(SubscriptionRow subscription) {
        if (subscription.getPendingPlanId() != null) {
            PlanRow pending = planMapper.selectById(subscription.getPendingPlanId());
            if (pending != null
                    && STATUS_ACTIVE.equals(pending.getStatus())
                    && !pending.getId().equals(subscription.getPlanId())) {
                return pending;
            }
        }
        return planMapper.selectById(subscription.getPlanId());
    }

    /**
     * Fulfils a paid {@code RENEWAL} order for the reader's current (active, grace or expired)
     * subscription: expires the ended period's unheld remainder, grants the next period under
     * {@code pay:{orderNo}} and moves the subscription period. Idempotent per renewal order.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean renewByPaidOrder(
            long userId, String planCode, long includedMicros, String orderNo, long paymentOrderId) {
        return renewByPaidOrder(userId, planCode, includedMicros, orderNo, paymentOrderId, null);
    }

    /**
     * PAY-4: {@code orderCreatedAt} lets us tell an auto-debit order created before the reader
     * cancelled (must warn + build diff) from a manual/ops renewal created after the cancel.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean renewByPaidOrder(
            long userId,
            String planCode,
            long includedMicros,
            String orderNo,
            long paymentOrderId,
            Instant orderCreatedAt) {
        Instant now = clock.instant();
        String grantKey = "pay:" + orderNo;
        CreditGrantRow existing = creditGrantMapper.selectByIdempotencyKeyForUpdate(grantKey);
        if (existing != null) {
            return false;
        }
        SubscriptionRow subscription = subscriptionMapper.selectActiveByUserIdForUpdate(userId);
        if (subscription == null) {
            SubscriptionRow latest = subscriptionMapper.selectLatestByUserIdForUpdate(userId);
            if (latest == null || !STATUS_EXPIRED.equals(latest.getStatus())) {
                throw new ApiException(ErrorCode.CONFLICT, "续费订单没有可续期的订阅");
            }
            subscription = latest;
        }
        // A pending plan change is applied by the next renewal: the paid order names the target
        // plan (it was priced when the order was created). Honour it even if the target was taken
        // off sale afterwards — the reader already paid for it and the change was accepted earlier.
        PlanRow currentPlan = planMapper.selectById(subscription.getPlanId());
        PlanRow pendingPlan =
                subscription.getPendingPlanId() == null ? null : planMapper.selectById(subscription.getPendingPlanId());
        boolean changeApplies = pendingPlan != null
                && pendingPlan.getCode().equals(planCode)
                && !pendingPlan.getId().equals(subscription.getPlanId());
        PlanRow plan = changeApplies ? pendingPlan : currentPlan;
        // OPS-1: an existing subscriber renews on the frozen definition even after the plan was
        // deactivated (only new sales are blocked); a pending plan change is still honoured.
        if (plan == null) {
            throw new ApiException(ErrorCode.CONFLICT, "套餐不存在");
        }
        if (!plan.getCode().equals(planCode)) {
            throw new ApiException(ErrorCode.CONFLICT, "续费套餐与当前订阅不一致");
        }
        boolean expired = STATUS_EXPIRED.equals(subscription.getStatus());
        // Renewal paid after the reader already cancelled auto-renew: still honored (money taken,
        // service delivered) but never silent — an explicit notice points to the ops refund path.
        boolean afterCancel = subscription.getCancelRequestedAt() != null
                && !subscription.isAutoRenew()
                && orderCreatedAt != null
                && orderCreatedAt.isBefore(subscription.getCancelRequestedAt());
        boolean periodEnded = expired || !subscription.getPeriodEnd().isAfter(now);
        Instant newPeriodStart =
                expired || !subscription.getPeriodEnd().isAfter(now) ? now : subscription.getPeriodEnd();
        Instant newPeriodEnd = newPeriodStart.plus(plan.getPeriodDays(), ChronoUnit.DAYS);
        Micros expiredMicros = Micros.ZERO;
        if (periodEnded && !expired) {
            expiredMicros = walletService.expireBucketRemainder(userId, Bucket.SUBSCRIPTION);
        }
        boolean inserted = insertGrantRow(
                userId,
                SOURCE_SUBSCRIPTION,
                Bucket.SUBSCRIPTION.name(),
                includedMicros,
                newPeriodStart,
                newPeriodEnd,
                grantKey,
                paymentOrderId,
                now);
        if (!inserted) {
            return false;
        }
        walletService.applyGrant(
                userId, Bucket.SUBSCRIPTION, Micros.of(includedMicros), "SUBSCRIPTION_GRANT", planCode);
        int updated = expired
                ? subscriptionMapper.reactivate(subscription.getId(), plan.getId(), newPeriodStart, newPeriodEnd, now)
                : subscriptionMapper.advancePeriod(
                        subscription.getId(), plan.getId(), newPeriodStart, newPeriodEnd, now);
        if (updated != 1) {
            throw new IllegalStateException("subscription renewal affected " + updated);
        }
        metrics.subscriptionPeriodAdvanced();
        if (changeApplies) {
            log.info(
                    "subscription plan change applied at renewal",
                    StructuredArguments.kv("event", "subscription_plan_changed"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("subscriptionId", subscription.getId()),
                    StructuredArguments.kv("fromPlanId", subscription.getPlanId()),
                    StructuredArguments.kv("toPlanId", plan.getId()),
                    StructuredArguments.kv("orderNo", orderNo));
        }
        if (afterCancel) {
            notificationService.renewedAfterCancel(subscription.getId(), userId, plan.getName(), orderNo, newPeriodEnd);
            // Automatic fallback: open a PAYMENT reconciliation diff so ops refunds the unused period.
            reconciliationDiffService.recordRenewalAfterCancel(
                    orderNo, userId, plan.getPriceCents(), "plan=" + plan.getCode());
            log.warn(
                    "subscription renewed after cancellation request",
                    StructuredArguments.kv("event", "subscription_renewed_after_cancel"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("subscriptionId", subscription.getId()),
                    StructuredArguments.kv("orderNo", orderNo));
        }
        log.info(
                "subscription renewed by paid order",
                StructuredArguments.kv("event", "subscription_renewed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("subscriptionId", subscription.getId()),
                StructuredArguments.kv("orderNo", orderNo),
                StructuredArguments.kv("periodStart", newPeriodStart.toString()),
                StructuredArguments.kv("periodEnd", newPeriodEnd.toString()),
                StructuredArguments.kv("expiredMicros", expiredMicros.amount()),
                StructuredArguments.kv("grantedMicros", includedMicros));
        return true;
    }

    private boolean grantPeriodIfAbsent(SubscriptionRow subscription, PlanRow plan, Instant periodStart) {
        Instant now = clock.instant();
        String idempotencyKey = "sub:" + subscription.getId() + ":"
                + periodStart.truncatedTo(ChronoUnit.SECONDS).getEpochSecond();
        boolean inserted = insertGrantRow(
                subscription.getUserId(),
                SOURCE_SUBSCRIPTION,
                Bucket.SUBSCRIPTION.name(),
                plan.getIncludedMicros(),
                periodStart,
                subscription.getPeriodEnd(),
                idempotencyKey,
                null,
                now);
        if (!inserted) {
            return false;
        }
        walletService.applyGrant(
                subscription.getUserId(),
                Bucket.SUBSCRIPTION,
                Micros.of(plan.getIncludedMicros()),
                "SUBSCRIPTION_GRANT",
                plan.getCode());
        return true;
    }

    private boolean insertGrantRow(
            long userId,
            String source,
            String bucket,
            long amountMicros,
            Instant periodStart,
            Instant expiresAt,
            String idempotencyKey,
            Long paymentOrderId,
            Instant now) {
        try {
            creditGrantMapper.insert(
                    userId,
                    source,
                    bucket,
                    amountMicros,
                    amountMicros,
                    periodStart,
                    expiresAt,
                    idempotencyKey,
                    paymentOrderId,
                    now);
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    private PlanRow requirePlan(String planCode) {
        PlanRow plan = planMapper.selectByCode(planCode);
        if (plan == null || !STATUS_ACTIVE.equals(plan.getStatus())) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "套餐不存在或已下架");
        }
        return plan;
    }
}
