package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.aop.Idempotent;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelException;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.channel.VirtualPayChannel;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.service.PaymentFulfillmentService;
import com.bookfriend.gateway.port.OpsScopeGuard;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.service.WalletService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Subscription renewal lifecycle: upcoming reminders, paid auto-debit renewals with retries inside
 * the grace window, manual-renewal grace for unsigned subscriptions, expiry (balance cleared) and
 * the ops "renew now" demo trigger. Renewals never happen for free: every period advance is backed
 * by a paid {@code RENEWAL} payment order.
 */
@Service
public class SubscriptionRenewalService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionRenewalService.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_EXPIRED = "EXPIRED";
    private static final Set<String> PAID_FAMILY = Set.of("PAID", "PARTIAL_REFUNDED", "REFUNDED");
    private static final int BATCH = 100;
    private static final long RELEASE_BACKOFF_BASE_MINUTES = 5;
    private static final long RELEASE_BACKOFF_MAX_MINUTES = 360;
    private static final int RELEASE_ALERT_AFTER_ATTEMPTS = 5;

    private final SubscriptionMapper subscriptionMapper;
    private final PlanMapper planMapper;
    private final PaymentOrderMapper orderMapper;
    private final SubscriptionService subscriptionService;
    private final PaymentChannelRegistry channelRegistry;
    private final PaymentFulfillmentService fulfillmentService;
    private final WalletService walletService;
    private final NotificationService notificationService;
    private final PaymentProperties paymentProperties;
    private final GatewayProperties gatewayProperties;
    private final GatewayMetrics metrics;
    private final OpsScopeGuard opsScope;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public SubscriptionRenewalService(
            SubscriptionMapper subscriptionMapper,
            PlanMapper planMapper,
            PaymentOrderMapper orderMapper,
            SubscriptionService subscriptionService,
            PaymentChannelRegistry channelRegistry,
            PaymentFulfillmentService fulfillmentService,
            WalletService walletService,
            NotificationService notificationService,
            PaymentProperties paymentProperties,
            GatewayProperties gatewayProperties,
            GatewayMetrics metrics,
            OpsScopeGuard opsScope,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.subscriptionMapper = subscriptionMapper;
        this.planMapper = planMapper;
        this.orderMapper = orderMapper;
        this.subscriptionService = subscriptionService;
        this.channelRegistry = channelRegistry;
        this.fulfillmentService = fulfillmentService;
        this.walletService = walletService;
        this.notificationService = notificationService;
        this.paymentProperties = paymentProperties;
        this.gatewayProperties = gatewayProperties;
        this.metrics = metrics;
        this.opsScope = opsScope;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Sends one {@code RENEWAL_UPCOMING} inbox reminder per subscription period inside the window. */
    public int sendUpcomingReminders() {
        Instant now = clock.instant();
        int days = renewal().getReminderDays();
        List<SubscriptionRow> upcoming =
                subscriptionMapper.selectUpcomingForReminders(now, now.plus(days, ChronoUnit.DAYS), BATCH);
        int sent = 0;
        for (SubscriptionRow sub : upcoming) {
            // Quote the plan the next debit will actually charge (pending change included).
            PlanRow plan = subscriptionService.effectiveRenewalPlan(sub);
            if (plan == null) {
                continue;
            }
            boolean autoDebit = sub.isAutoRenew()
                    && sub.getCancelRequestedAt() == null
                    && sub.getAutoDebitAgreementNo() != null
                    && !sub.getAutoDebitAgreementNo().isBlank();
            if (notificationService.renewalUpcoming(
                    sub.getId(),
                    sub.getUserId(),
                    plan.getName(),
                    plan.getPriceCents(),
                    sub.getPeriodStart(),
                    sub.getPeriodEnd(),
                    autoDebit)) {
                sent++;
            }
        }
        return sent;
    }

    /**
     * Retries channel agreement termination for readers who cancelled auto-renew while the channel
     * was unavailable. Local cancellation already holds (auto_renew=0); this is channel cleanup.
     */
    public int processPendingAgreementReleases() {
        Instant now = clock.instant();
        List<SubscriptionRow> pending = subscriptionMapper.selectPendingAgreementReleases(BATCH);
        int released = 0;
        for (SubscriptionRow sub : pending) {
            // Exponential backoff between attempts: 5m, 10m, 20m, ... capped at 6h. The reader's
            // cancellation already holds locally; this only paces channel cleanup and its alerts.
            if (sub.getAgreementCancelLastAttemptAt() != null && sub.getAgreementCancelAttempts() > 0) {
                long backoffMinutes = releaseBackoffMinutes(sub.getAgreementCancelAttempts());
                if (now.isBefore(sub.getAgreementCancelLastAttemptAt().plus(backoffMinutes, ChronoUnit.MINUTES))) {
                    continue;
                }
            }
            try {
                channelRegistry.current().cancelAgreement(sub.getAutoDebitAgreementNo());
                subscriptionMapper.markAgreementCancelled(sub.getId(), now);
                released++;
                metrics.subscriptionAgreementRelease("RELEASED");
                log.info(
                        "pending agreement release confirmed by channel",
                        StructuredArguments.kv("event", "subscription_agreement_released"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("subscriptionId", sub.getId()),
                        StructuredArguments.kv("userId", sub.getUserId()),
                        StructuredArguments.kv("attempts", sub.getAgreementCancelAttempts() + 1));
            } catch (PaymentChannelException e) {
                subscriptionMapper.markAgreementCancelAttempt(sub.getId(), now);
                int attempts = sub.getAgreementCancelAttempts() + 1;
                if (attempts >= RELEASE_ALERT_AFTER_ATTEMPTS) {
                    metrics.subscriptionAgreementRelease("ALERT");
                    log.error(
                            "pending agreement release keeps failing; stuck after {} attempts",
                            attempts,
                            StructuredArguments.kv("event", "subscription_agreement_release_stuck"),
                            StructuredArguments.kv("outcome", "alert"),
                            StructuredArguments.kv("subscriptionId", sub.getId()),
                            StructuredArguments.kv("userId", sub.getUserId()),
                            StructuredArguments.kv("reason", e.code()));
                } else {
                    metrics.subscriptionAgreementRelease("FAILED");
                    log.warn(
                            "pending agreement release failed; will retry with backoff",
                            StructuredArguments.kv("event", "subscription_agreement_release_failed"),
                            StructuredArguments.kv("outcome", "degraded"),
                            StructuredArguments.kv("subscriptionId", sub.getId()),
                            StructuredArguments.kv("userId", sub.getUserId()),
                            StructuredArguments.kv("attempts", attempts),
                            StructuredArguments.kv("reason", e.code()));
                }
            } catch (RuntimeException e) {
                subscriptionMapper.markAgreementCancelAttempt(sub.getId(), now);
                metrics.subscriptionAgreementRelease("ERROR");
                log.error(
                        "pending agreement release errored; will retry",
                        StructuredArguments.kv("event", "subscription_agreement_release_error"),
                        StructuredArguments.kv("outcome", "failed"),
                        StructuredArguments.kv("subscriptionId", sub.getId()),
                        e);
            }
        }
        return released;
    }

    /** Backoff before the next channel release attempt for a subscription with {@code attempts} failures. */
    static long releaseBackoffMinutes(int attempts) {
        if (attempts <= 0) {
            return 0;
        }
        long minutes = RELEASE_BACKOFF_BASE_MINUTES << Math.min(attempts - 1, 10);
        return Math.min(minutes, RELEASE_BACKOFF_MAX_MINUTES);
    }

    /** Processes every ACTIVE subscription whose period ended: debit, grace, retry or expire. */
    public int processDue() {
        Instant now = clock.instant();
        processPendingAgreementReleases();
        List<SubscriptionRow> due = subscriptionMapper.selectDueActive(now, BATCH);
        int changed = 0;
        for (SubscriptionRow sub : due) {
            try {
                Decision decision = transactionTemplate.execute(status -> prepare(sub.getId(), clock.instant()));
                if (decision == null) {
                    continue;
                }
                switch (decision.action()) {
                    case EXPIRE -> {
                        if (expireSubscription(decision.subscriptionId(), "grace_ended")) {
                            changed++;
                        }
                    }
                    case ENTER_GRACE -> changed++;
                    case RENEWED -> changed++;
                    case ATTEMPT -> {
                        if (attemptAutoDebit(decision)) {
                            changed++;
                        }
                    }
                    case WAIT, SKIP -> {}
                }
            } catch (RuntimeException e) {
                metrics.subscriptionRenewal("ERROR");
                log.error(
                        "subscription renewal processing failed",
                        StructuredArguments.kv("event", "subscription_renewal_error"),
                        StructuredArguments.kv("outcome", "failed"),
                        StructuredArguments.kv("subscriptionId", sub.getId()),
                        e);
            }
        }
        return changed;
    }

    /** Ops demo / support trigger: charges a signed auto-renew subscription now and extends it. */
    @AuditLog(action = "SUBSCRIPTION_RENEW_NOW", targetType = "USER", targetId = "#p1")
    public String renewNowByOps(long operatorId, long userId) {
        return doRenewNowByOps(operatorId, userId);
    }

    /**
     * OPS-NEW-2: endpoint-level idempotency for ops renew-now — a retried Idempotency-Key replays
     * the stored result instead of debiting the reader's agreement twice.
     */
    @AuditLog(action = "SUBSCRIPTION_RENEW_NOW", targetType = "USER", targetId = "#p1")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('OPS')")
    @Idempotent(scope = "ops_renew", key = "#idempotencyKey", userId = "#operatorId")
    public String renewNowByOpsIdempotent(long operatorId, long userId, String idempotencyKey) {
        return doRenewNowByOps(operatorId, userId);
    }

    private String doRenewNowByOps(long operatorId, long userId) {
        opsScope.requireAny("FINANCE", "ADMIN");
        Instant now = clock.instant();
        OpsDebit opsDebit = transactionTemplate.execute(status -> {
            SubscriptionRow subscription = subscriptionMapper.selectActiveByUserIdForUpdate(userId);
            if (subscription == null) {
                throw new ApiException(ErrorCode.CONFLICT, "该用户没有生效中的订阅，无法续费");
            }
            String agreementNo = subscription.getAutoDebitAgreementNo();
            if (!subscription.isAutoRenew() || agreementNo == null || agreementNo.isBlank()) {
                throw new ApiException(ErrorCode.CONFLICT, "该订阅未签约自动续费，无法代扣续费");
            }
            PlanRow plan = subscriptionService.effectiveRenewalPlan(subscription);
            if (plan == null) {
                throw new ApiException(ErrorCode.CONFLICT, "套餐不存在");
            }
            // PAY-8: share the auto-debit key so ops renew-now and the renewal job can never
            // create two RENEWAL orders for the same period.
            String keyHash = Tokens.sha256Hex("renew:" + subscription.getId() + ":"
                    + subscription.getPeriodEnd().getEpochSecond());
            PaymentOrderRow order = orderMapper.selectLatestByIdempotencyKey(userId, keyHash);
            if (order == null) {
                order = insertRenewalOrder(subscription, plan, keyHash, now);
            }
            if (PAID_FAMILY.contains(order.getStatus())) {
                subscriptionService.renewByPaidOrder(
                        userId,
                        plan.getCode(),
                        order.getIncludedMicros(),
                        order.getOrderNo(),
                        order.getId(),
                        order.getCreatedAt());
                return null;
            }
            return new OpsDebit(order.getOrderNo(), order.getAmountFen(), plan.getName(), agreementNo);
        });
        if (opsDebit == null) {
            return "ALREADY_RENEWED";
        }
        PaymentChannel.DebitResult result =
                debit(opsDebit.orderNo(), opsDebit.agreementNo(), opsDebit.amountFen(), opsDebit.planName());
        if (!"PAID".equalsIgnoreCase(result.status())) {
            throw new ApiException(ErrorCode.PAYMENT_CHANNEL_ERROR, "代扣未成功，渠道状态 " + result.status());
        }
        orderMapper.markPaying(opsDebit.orderNo(), result.channelTradeNo(), null, clock.instant());
        boolean renewed = fulfillmentService.onTradePaidFromQuery(
                opsDebit.orderNo(), result.channelTradeNo(), opsDebit.amountFen(), null, "OPS_RENEW", null);
        if (renewed) {
            metrics.subscriptionRenewal("OPS_RENEWED");
            log.info(
                    "subscription renewed by ops",
                    StructuredArguments.kv("event", "subscription_renewed"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("orderNo", opsDebit.orderNo()),
                    StructuredArguments.kv("operatorId", operatorId));
        }
        return renewed ? "RENEWED" : "ALREADY_RENEWED";
    }

    private boolean attemptAutoDebit(Decision decision) {
        PaymentChannel.DebitResult result;
        try {
            result = debit(decision.orderNo(), decision.agreementNo(), decision.amountFen(), decision.planName());
        } catch (PaymentChannelException e) {
            recordFailure(decision, e.code());
            return false;
        } catch (ApiException e) {
            recordFailure(decision, e.errorCode().code());
            return false;
        }
        if (!"PAID".equalsIgnoreCase(result.status())) {
            recordFailure(decision, "DEBIT_STATUS_" + result.status());
            return false;
        }
        // Persist the channel's success before fulfilment: if fulfilment is interrupted the order is
        // PAYING (channel trade known), so the payment repair job settles it by query. Leaving it
        // CREATED would rely on a second debit attempt, which a cancelled agreement would reject.
        orderMapper.markPaying(decision.orderNo(), result.channelTradeNo(), null, clock.instant());
        boolean renewed = fulfillmentService.onTradePaidFromQuery(
                decision.orderNo(), result.channelTradeNo(), decision.amountFen(), null, "AUTO_DEBIT", null);
        if (renewed) {
            metrics.subscriptionRenewal("RENEWED");
            log.info(
                    "subscription auto-renewed by debit",
                    StructuredArguments.kv("event", "subscription_renewal_succeeded"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("userId", decision.userId()),
                    StructuredArguments.kv("subscriptionId", decision.subscriptionId()),
                    StructuredArguments.kv("orderNo", decision.orderNo()),
                    StructuredArguments.kv("channelTradeNo", result.channelTradeNo()));
        }
        return renewed;
    }

    private PaymentChannel.DebitResult debit(String orderNo, String agreementNo, long amountFen, String planName) {
        PaymentChannel channel = channelRegistry.current();
        return channel.autoDebit(new PaymentChannel.DebitCommand(
                orderNo,
                agreementNo,
                amountFen,
                "BookFriend " + planName + " 续费",
                paymentProperties.getPublicBaseUrl() + VirtualPayChannel.WEBHOOK_PATH));
    }

    /** Decides and applies state transitions for one due subscription inside the caller transaction. */
    private Decision prepare(long subscriptionId, Instant now) {
        SubscriptionRow sub = subscriptionMapper.selectByIdForUpdate(subscriptionId);
        if (sub == null
                || !STATUS_ACTIVE.equals(sub.getStatus())
                || sub.getPeriodEnd().isAfter(now)) {
            return null;
        }
        PlanRow plan = subscriptionService.effectiveRenewalPlan(sub);
        if (plan == null) {
            return new Decision(Action.EXPIRE, sub);
        }
        // OPS-1: a historical plan that was deactivated after this subscription started still
        // renews existing subscribers on its frozen definition; it only stops NEW subscriptions.
        Duration grace = Duration.ofHours(renewal().getGraceHours());
        Instant graceUntil = sub.getGraceUntil() != null ? sub.getGraceUntil() : now.plus(grace);
        if (sub.getGraceUntil() != null && !now.isBefore(sub.getGraceUntil())) {
            return new Decision(Action.EXPIRE, sub);
        }
        // A reader who requested cancellation must never be auto-debited, even while the channel
        // agreement termination is still pending.
        boolean autoDebit = sub.isAutoRenew()
                && sub.getCancelRequestedAt() == null
                && sub.getAutoDebitAgreementNo() != null
                && !sub.getAutoDebitAgreementNo().isBlank();
        if (!autoDebit) {
            if (sub.getGraceUntil() == null) {
                subscriptionMapper.enterGrace(subscriptionId, graceUntil, now);
                metrics.subscriptionGraceEntered();
                notificationService.renewalGraceEntered(
                        subscriptionId, sub.getUserId(), plan.getName(), sub.getPeriodStart(), graceUntil);
                log.warn(
                        "subscription entered grace without auto-renew",
                        StructuredArguments.kv("event", "subscription_grace_entered"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("subscriptionId", subscriptionId),
                        StructuredArguments.kv("userId", sub.getUserId()),
                        StructuredArguments.kv("graceUntil", graceUntil.toString()));
                return new Decision(Action.ENTER_GRACE, sub);
            }
            return new Decision(Action.WAIT, sub);
        }
        if (!retryDue(sub, now)) {
            if (sub.getGraceUntil() == null) {
                subscriptionMapper.enterGrace(subscriptionId, graceUntil, now);
                metrics.subscriptionGraceEntered();
            }
            return new Decision(Action.WAIT, sub);
        }
        String keyHash = Tokens.sha256Hex(
                "renew:" + subscriptionId + ":" + sub.getPeriodEnd().getEpochSecond());
        PaymentOrderRow order = orderMapper.selectLatestByIdempotencyKey(sub.getUserId(), keyHash);
        if (order == null) {
            order = insertRenewalOrder(sub, plan, keyHash, now);
        }
        if (PAID_FAMILY.contains(order.getStatus())) {
            boolean renewed = subscriptionService.renewByPaidOrder(
                    sub.getUserId(),
                    plan.getCode(),
                    order.getIncludedMicros(),
                    order.getOrderNo(),
                    order.getId(),
                    order.getCreatedAt());
            return new Decision(renewed ? Action.RENEWED : Action.SKIP, sub);
        }
        return new Decision(
                Action.ATTEMPT,
                sub,
                plan.getCode(),
                plan.getName(),
                order.getAmountFen(),
                sub.getAutoDebitAgreementNo(),
                order.getOrderNo(),
                graceUntil);
    }

    private PaymentOrderRow insertRenewalOrder(
            SubscriptionRow subscription, PlanRow plan, String keyHash, Instant now) {
        PaymentOrderRow order = new PaymentOrderRow();
        order.setOrderNo("bfpay_" + Tokens.randomHex(13));
        order.setUserId(subscription.getUserId());
        order.setProductType("PLAN");
        order.setPurpose("RENEWAL");
        order.setProductCode(plan.getCode());
        order.setAmountFen(plan.getPriceCents());
        order.setIncludedMicros(plan.getIncludedMicros());
        order.setStatus("CREATED");
        order.setChannel(paymentProperties.getChannel());
        order.setExpireAt(now.plus(renewal().getGraceHours(), ChronoUnit.HOURS));
        order.setIdempotencyKey(keyHash);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);
        orderMapper.insert(order);
        return order;
    }

    private void recordFailure(Decision decision, String reason) {
        Instant now = clock.instant();
        transactionTemplate.executeWithoutResult(status -> {
            SubscriptionRow sub = subscriptionMapper.selectByIdForUpdate(decision.subscriptionId());
            if (sub == null || !STATUS_ACTIVE.equals(sub.getStatus())) {
                return;
            }
            int marked = subscriptionMapper.markRenewalFailure(
                    decision.subscriptionId(), decision.graceUntil(), now, now.minusSeconds(60));
            if (marked != 1) {
                // PAY-14: another instance already recorded this failed attempt; do not double count.
                return;
            }
            int failures = sub.getRenewalFailures() + 1;
            notificationService.renewalFailed(
                    decision.subscriptionId(),
                    sub.getUserId(),
                    decision.planName(),
                    decision.amountFen(),
                    sub.getPeriodStart(),
                    failures,
                    reason,
                    decision.graceUntil());
            metrics.subscriptionRenewal("FAILED");
            log.warn(
                    "subscription renewal debit failed",
                    StructuredArguments.kv("event", "subscription_renewal_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("subscriptionId", decision.subscriptionId()),
                    StructuredArguments.kv("userId", sub.getUserId()),
                    StructuredArguments.kv("orderNo", decision.orderNo()),
                    StructuredArguments.kv("failures", failures),
                    StructuredArguments.kv("reason", reason),
                    StructuredArguments.kv("graceUntil", decision.graceUntil().toString()));
        });
    }

    private boolean expireSubscription(long subscriptionId, String reason) {
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            Instant now = clock.instant();
            SubscriptionRow sub = subscriptionMapper.selectByIdForUpdate(subscriptionId);
            if (sub == null
                    || !STATUS_ACTIVE.equals(sub.getStatus())
                    || sub.getPeriodEnd().isAfter(now)) {
                return false;
            }
            if (walletService.hasActiveHold(sub.getUserId())) {
                // In-flight requests must settle (or release) before the period remainder is cleared;
                // the next run retries once the wallet is no longer frozen.
                log.info(
                        "subscription expiry deferred by active hold",
                        StructuredArguments.kv("event", "subscription_expiry_deferred"),
                        StructuredArguments.kv("outcome", "deferred"),
                        StructuredArguments.kv("subscriptionId", subscriptionId),
                        StructuredArguments.kv("userId", sub.getUserId()),
                        StructuredArguments.kv("reason", reason));
                return false;
            }
            if (subscriptionMapper.expire(subscriptionId, now) != 1) {
                return false;
            }
            orderMapper.closeOpenRenewals(sub.getUserId(), now);
            Micros expired = walletService.expireBucketRemainder(sub.getUserId(), Bucket.SUBSCRIPTION);
            PlanRow plan = planMapper.selectById(sub.getPlanId());
            String planName = plan == null ? "套餐" : plan.getName();
            notificationService.subscriptionExpired(
                    subscriptionId, sub.getUserId(), planName, sub.getPeriodStart(), now);
            metrics.subscriptionRenewal("EXPIRED");
            log.warn(
                    "subscription expired after grace window",
                    StructuredArguments.kv("event", "subscription_expired"),
                    StructuredArguments.kv("outcome", "expired"),
                    StructuredArguments.kv("subscriptionId", subscriptionId),
                    StructuredArguments.kv("userId", sub.getUserId()),
                    StructuredArguments.kv("reason", reason),
                    StructuredArguments.kv("expiredMicros", expired.amount()));
            return true;
        }));
    }

    /**
     * The first attempt is due once the period ended; each later attempt waits its configured gap
     * (hours since the previous failed attempt) and no attempt happens after the schedule is
     * exhausted. Measuring gaps from the previous attempt keeps a restarted instance from burning
     * the remaining retries back-to-back.
     */
    private boolean retryDue(SubscriptionRow sub, Instant now) {
        int failures = sub.getRenewalFailures();
        List<Integer> offsets = sortedRetryOffsets();
        if (failures == 0) {
            return true;
        }
        if (failures > offsets.size()) {
            return false;
        }
        Instant lastAttempt =
                sub.getRenewalLastAttemptAt() != null ? sub.getRenewalLastAttemptAt() : sub.getPeriodEnd();
        Instant nextAttemptAt = lastAttempt.plus(Duration.ofHours(offsets.get(failures - 1)));
        return !now.isBefore(nextAttemptAt);
    }

    private List<Integer> sortedRetryOffsets() {
        List<Integer> offsets = new ArrayList<>(renewal().getRetryOffsetsHours());
        offsets.sort(Integer::compareTo);
        return offsets;
    }

    private com.bookfriend.gateway.config.Renewal renewal() {
        return gatewayProperties.getBilling().getRenewal();
    }

    private enum Action {
        SKIP,
        EXPIRE,
        ENTER_GRACE,
        WAIT,
        ATTEMPT,
        RENEWED
    }

    private record Decision(
            Action action,
            SubscriptionRow subscription,
            String planCode,
            String planName,
            long amountFen,
            String agreementNo,
            String orderNo,
            Instant graceUntil) {

        Decision(Action action, SubscriptionRow subscription) {
            this(action, subscription, null, null, 0L, null, null, null);
        }

        long subscriptionId() {
            return subscription.getId();
        }

        long userId() {
            return subscription.getUserId();
        }
    }

    private record OpsDebit(String orderNo, long amountFen, String planName, String agreementNo) {}
}
