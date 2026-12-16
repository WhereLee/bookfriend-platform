package com.bookfriend.foundation.quota.service;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import com.bookfriend.foundation.common.quota.QuotaSettlementGuard;
import com.bookfriend.foundation.common.tx.DeadlockRetryTemplate;
import com.bookfriend.foundation.quota.domain.CreditLimit;
import com.bookfriend.foundation.quota.domain.PricingRule;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.domain.UsageRecord;
import com.bookfriend.foundation.quota.domain.UsageSnapshot;
import com.bookfriend.foundation.quota.persistence.CreditLimitMapper;
import com.bookfriend.foundation.quota.persistence.PricingMapper;
import com.bookfriend.foundation.quota.persistence.QuotaMapper;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

@Service
public class QuotaService implements QuotaSettlementGuard {

    private static final Set<String> JOB_TYPES = Set.of("chat", "knowledge", "profile", "probe", "eval");
    private static final Set<String> OUTCOMES = Set.of("SUCCESS", "CANCELLED", "ERROR");
    private static final String POSTPAID_PREFIX = "postpaid:";

    private final QuotaMapper reservations;
    private final PricingMapper pricing;
    private final PricingCache pricingCache;
    private final WalletService wallet;
    private final AuditService audit;
    private final LegacyHashPolicy legacyHashPolicy;
    private final CreditLimitMapper creditLimits;
    private final DeadlockRetryTemplate retry;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final long reserveEstimate;
    private final long reserveMax;
    private final int reservationTtlMinutes;
    private final int maxLeaseMinutes;
    private final int maxRenewals;
    private final boolean allowPartialFreeze;
    private final long postpaidDefaultLimitCredits;

    public QuotaService(QuotaMapper reservations, PricingMapper pricing, PricingCache pricingCache,
                        WalletService wallet, AuditService audit,
                        LegacyHashPolicy legacyHashPolicy,
                        CreditLimitMapper creditLimits,
                        PlatformTransactionManager transactionManager, Clock clock,
                        MeterRegistry metrics,
                        @Value("${bookfriend.quota.reserve-estimate:500}") long reserveEstimate,
                        @Value("${bookfriend.quota.reserve-max:2000}") long reserveMax,
                        @Value("${bookfriend.quota.reservation-ttl-minutes:30}") int reservationTtlMinutes,
                        @Value("${bookfriend.quota.max-lease-minutes:240}") int maxLeaseMinutes,
                        @Value("${bookfriend.quota.max-renewals:8}") int maxRenewals,
                        @Value("${bookfriend.quota.allow-partial-freeze:false}")
                        boolean allowPartialFreeze,
                        @Value("${bookfriend.quota.postpaid-default-limit-credits:0}")
                        long postpaidDefaultLimitCredits) {
        if (reservationTtlMinutes < 1 || maxLeaseMinutes < reservationTtlMinutes) {
            throw new IllegalStateException(
                    "quota lease minutes must satisfy 1 <= reservation-ttl-minutes <= max-lease-minutes");
        }
        if (maxRenewals < 0) {
            throw new IllegalStateException("bookfriend.quota.max-renewals must be >= 0");
        }
        if (postpaidDefaultLimitCredits < 0) {
            throw new IllegalStateException(
                    "bookfriend.quota.postpaid-default-limit-credits must be >= 0");
        }
        this.reservations = reservations;
        this.pricing = pricing;
        this.pricingCache = pricingCache;
        this.wallet = wallet;
        this.audit = audit;
        this.legacyHashPolicy = legacyHashPolicy;
        this.creditLimits = creditLimits;
        this.retry = new DeadlockRetryTemplate(transactionManager, 3,
                (operation, error) -> metrics.counter("trade_deadlock_retry_total",
                        "operation", operation).increment());
        this.clock = clock;
        this.metrics = metrics;
        this.reserveEstimate = reserveEstimate;
        this.reserveMax = reserveMax;
        this.reservationTtlMinutes = reservationTtlMinutes;
        this.maxLeaseMinutes = maxLeaseMinutes;
        this.maxRenewals = maxRenewals;
        this.allowPartialFreeze = allowPartialFreeze;
        this.postpaidDefaultLimitCredits = postpaidDefaultLimitCredits;
    }

    public Reservation reserve(long userId, String sessionId, String clientMessageId,
                               String jobType, long estimateCredits) {
        return reserve(userId, sessionId, clientMessageId, jobType, estimateCredits,
                null, null, 0, 0);
    }

    public Reservation reserve(long userId, String sessionId, String clientMessageId,
                               String jobType, long estimateCredits, String provider, String model,
                               long promptTokens, long maxOutputTokens) {
        return retry.execute("quota.reserve", () -> doReserve(userId, sessionId, clientMessageId,
                jobType, estimateCredits, provider, model, promptTokens, maxOutputTokens));
    }

    private Reservation doReserve(long userId, String sessionId, String clientMessageId,
                                  String jobType, long estimateCredits, String provider,
                                  String model, long promptTokens, long maxOutputTokens) {
        if (clientMessageId == null || clientMessageId.isBlank() || clientMessageId.length() > 128) {
            throw new QuotaExceptions.QuotaValidationException("缺少或非法的 clientMessageId");
        }
        if (sessionId == null || sessionId.isBlank() || sessionId.length() > 64) {
            throw new QuotaExceptions.QuotaValidationException("缺少或非法的 sessionId");
        }
        if (!JOB_TYPES.contains(jobType)) {
            throw new QuotaExceptions.QuotaValidationException("非法 job_type");
        }
        String key = "reserve:" + userId + ":" + sessionId + ":" + clientMessageId;
        String requestHash = reserveFingerprint(sessionId, clientMessageId, jobType,
                estimateCredits, provider, model, promptTokens, maxOutputTokens);
        LocalDateTime now = LocalDateTime.now(clock);
        Reservation existing = reservations.findByKey(key);
        if (existing != null) {
            verifyReservationReplay(existing, requestHash, now);
            return existing;
        }
        wallet.ensureAccount(userId, now);
        wallet.lockAccount(userId);
        Reservation raced = reservations.findForShareByKey(key);
        if (raced != null) {
            verifyReservationReplay(raced, requestHash, now);
            return raced;
        }
        collectOutstandingUnbilled(userId, now, true);
        WalletAccount account = wallet.lockAccount(userId);
        if (account == null) {
            throw new WalletExceptions.InsufficientCreditsException("账户 credits 不足，无法预留");
        }
        PricingEstimate estimate = estimateFor(provider, model, promptTokens, maxOutputTokens,
                estimateCredits);
        long amount = allowPartialFreeze
                ? Math.min(estimate.credits(), account.availableCredits())
                : estimate.credits();
        if (!allowPartialFreeze && account.availableCredits() < estimate.credits()) {
            throw new WalletExceptions.InsufficientCreditsException("账户 credits 不足，无法全额冻结预留");
        }
        if (amount <= 0) {
            throw new WalletExceptions.InsufficientCreditsException("账户 credits 不足，无法预留");
        }
        wallet.freezeForReservation(userId, key, amount, now);
        String reservationNo = "RSV-" + UUID.randomUUID();
        LocalDateTime maxLeaseAt = now.plusMinutes(maxLeaseMinutes);
        LocalDateTime expiresAt = now.plusMinutes(reservationTtlMinutes);
        if (expiresAt.isAfter(maxLeaseAt)) {
            expiresAt = maxLeaseAt;
        }
        PricingRule estimateRule = estimate.rule();
        try {
            reservations.insert(reservationNo, userId, sessionId, clientMessageId, jobType,
                    amount, key, requestHash,
                    estimateRule == null ? null : estimateRule.id(),
                    estimateRule == null ? null : estimateRule.inputCreditsPerK(),
                    estimateRule == null ? null : estimateRule.outputCreditsPerK(),
                    estimateRule == null ? null : estimateRule.reasoningCreditsPerK(),
                    estimateRule == null ? null : estimateRule.cachedCreditsPerK(),
                    maxLeaseAt, expiresAt, now);
        } catch (DuplicateKeyException error) {
            Reservation winner = reservations.findForShareByKey(key);
            if (winner != null) {
                verifyReservationReplay(winner, requestHash, now);
                return winner;
            }
            throw error;
        }
        metrics.counter("quota_reserved_total").increment();
        return reservations.findByNo(reservationNo);
    }

    public SettleResult settle(long userId, UsageCommand command) {
        return retry.execute("quota.settle", () -> doSettle(userId, command));
    }

    private SettleResult doSettle(long userId, UsageCommand command) {
        validate(command);
        String source = UsageAttribution.optionalSource(command.source());
        String sourceRequestId = UsageAttribution.optionalRequestId(command.sourceRequestId());
        LocalDateTime now = LocalDateTime.now(clock);
        String key = "usage:" + command.reservationNo();
        String requestHash = usageFingerprint(command);
        UsageRecord existing = reservations.findUsageByKey(key);
        if (existing != null) {
            return replayUsage(existing, requestHash, now);
        }
        if (command.reservationNo().startsWith(POSTPAID_PREFIX)) {
            wallet.ensureAccount(userId, now);
            wallet.lockAccount(userId);
            UsageRecord current = reservations.findUsageForShareByKey(key);
            if (current != null) {
                return replayUsage(current, requestHash, now);
            }
            PricingCharge pricingCharge = actualCredits(command, now);
            long actual = pricingCharge.credits();
            PricingRule pricingRule = pricingCharge.rule();
            long creditLimit = creditLimitFor(userId);
            long outstanding = reservations.sumUnbilledByUser(userId);
            if (actual > 0 && (creditLimit <= 0 || outstanding + actual > creditLimit)) {
                metrics.counter("quota_credit_limit_rejected_total").increment();
                throw new QuotaExceptions.CreditLimitExceededException(
                        "授信额度不足：未结清 " + outstanding + " credits，本次 " + actual
                                + " credits，授信上限 " + creditLimit + " credits");
            }
            String usageJson = usageJson(command);
            boolean charged = wallet.postpaidCharge(userId,
                    command.reservationNo().substring(POSTPAID_PREFIX.length()), actual, now);
            long billed = charged ? actual : 0;
            long unbilled = actual - billed;
            try {
                insertUsage(userId, command, key, billed, unbilled, requestHash, pricingRule,
                        source, sourceRequestId, now);
            } catch (DuplicateKeyException duplicate) {
                UsageRecord winner = reservations.findUsageForShareByKey(key);
                if (winner != null) {
                    return replayUsage(winner, requestHash, now);
                }
                throw duplicate;
            }
            if (unbilled > 0) {
                metrics.counter("quota_unbilled_total").increment(unbilled);
            }
            return new SettleResult(command.reservationNo(), "POSTPAID", billed, unbilled, charged);
        }
        Reservation snapshot = reservations.findByNo(command.reservationNo());
        if (snapshot == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        wallet.ensureAccount(snapshot.userId(), now);
        wallet.lockAccount(snapshot.userId());
        Reservation reservation = reservations.lockByNo(command.reservationNo());
        if (reservation == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        UsageRecord concurrent = reservations.findUsageForShareByKey(key);
        if (concurrent != null) {
            return replayUsage(concurrent, requestHash, now);
        }
        PricingCharge pricingCharge = pricingChargeForReservation(command, reservation, now);
        long actual = pricingCharge.credits();
        PricingRule pricingRule = pricingCharge.rule();
        String usageJson = usageJson(command);
        if (!"RESERVED".equals(reservation.status())) {
            long charged = wallet.chargeAvailable(reservation.userId(),
                    "late:" + command.reservationNo(), actual, now);
            long billed = charged;
            long unbilled = actual - billed;
            if (reservations.addLateUsage(command.reservationNo(), billed, unbilled, usageJson,
                    now) == 0) {
                throw new QuotaExceptions.QuotaConflictException("预留状态已变化");
            }
            insertUsage(reservation.userId(), command, key, billed, unbilled, requestHash,
                    pricingRule, source, sourceRequestId, now);
            metrics.counter("quota_late_usage_total").increment();
            if (charged > 0) {
                metrics.counter("quota_overage_charged_total").increment(charged);
            }
            if (unbilled > 0) {
                metrics.counter("quota_unbilled_total").increment(unbilled);
            }
            return new SettleResult(command.reservationNo(), reservation.status(), billed,
                    unbilled, charged > 0);
        }
        long settledFrozen = Math.min(actual, reservation.reservedCredits());
        long overage = actual - settledFrozen;
        wallet.settleReservation(reservation.userId(), command.reservationNo(),
                reservation.reservedCredits(), settledFrozen, now);
        long chargedOverage = overage > 0
                ? wallet.chargeAvailable(reservation.userId(),
                        "overage:" + command.reservationNo(), overage, now)
                : 0;
        long unbilled = overage - chargedOverage;
        long billed = settledFrozen + chargedOverage;
        if (reservations.markSettled(command.reservationNo(), billed, unbilled, usageJson, now) == 0) {
            throw new QuotaExceptions.QuotaConflictException("预留状态已变化");
        }
        insertUsage(reservation.userId(), command, key, billed, unbilled, requestHash,
                pricingRule, source, sourceRequestId, now);
        metrics.counter("quota_settled_total").increment();
        if (chargedOverage > 0) {
            metrics.counter("quota_overage_charged_total").increment(chargedOverage);
        }
        if (unbilled > 0) {
            metrics.counter("quota_unbilled_total").increment(unbilled);
        }
        return new SettleResult(command.reservationNo(), "SETTLED", billed, unbilled, true);
    }

    public Reservation renewLease(String reservationNo) {
        return retry.execute("quota.renewLease", () -> doRenewLease(reservationNo));
    }

    private Reservation doRenewLease(String reservationNo) {
        LocalDateTime now = LocalDateTime.now(clock);
        Reservation snapshot = reservations.findByNo(reservationNo);
        if (snapshot == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        wallet.ensureAccount(snapshot.userId(), now);
        wallet.lockAccount(snapshot.userId());
        Reservation reservation = reservations.lockByNo(reservationNo);
        if (reservation == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        if (!"RESERVED".equals(reservation.status())) {
            throw new QuotaExceptions.QuotaConflictException(
                    "预留状态不可续期: " + reservation.status());
        }
        if (!now.isBefore(reservation.maxLeaseAt())
                || reservation.renewCount() >= maxRenewals) {
            throw new QuotaExceptions.QuotaConflictException("预留租约已达最大续期上限");
        }
        LocalDateTime candidate = now.plusMinutes(reservationTtlMinutes);
        LocalDateTime baseExpiry = reservation.expiresAt() != null
                && reservation.expiresAt().isAfter(candidate)
                ? reservation.expiresAt() : candidate;
        LocalDateTime expiresAt = baseExpiry.isAfter(reservation.maxLeaseAt())
                ? reservation.maxLeaseAt() : baseExpiry;
        if (reservations.renewLease(reservationNo, expiresAt, now, maxRenewals) == 0) {
            throw new QuotaExceptions.QuotaConflictException("预留状态已变化");
        }
        metrics.counter("quota_lease_renewed_total").increment();
        return reservations.findByNo(reservationNo);
    }

    public Reservation release(String reservationNo) {
        return retry.execute("quota.release", () -> doRelease(reservationNo));
    }

    private Reservation doRelease(String reservationNo) {
        LocalDateTime now = LocalDateTime.now(clock);
        Reservation snapshot = reservations.findByNo(reservationNo);
        if (snapshot == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        wallet.ensureAccount(snapshot.userId(), now);
        wallet.lockAccount(snapshot.userId());
        Reservation reservation = reservations.lockByNo(reservationNo);
        if (reservation == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        if (!"RESERVED".equals(reservation.status())) {
            return reservation;
        }
        if (reservations.markReleased(reservationNo, "RELEASED", now) > 0) {
            wallet.releaseReservation(reservation.userId(), reservationNo,
                    reservation.reservedCredits(), now);
            metrics.counter("quota_released_total").increment();
        }
        return reservations.findByNo(reservationNo);
    }

    public FinalizeUnusedResult finalizeUnused(FinalizeUnusedCommand command) {
        return retry.execute("quota.finalizeUnused", () -> doFinalizeUnused(command));
    }

    private FinalizeUnusedResult doFinalizeUnused(FinalizeUnusedCommand command) {
        if (command.reservationNo() == null || command.reservationNo().isBlank()) {
            throw new QuotaExceptions.QuotaValidationException("缺少 reservation_no");
        }
        String source = UsageAttribution.requiredSource(command.source());
        String sourceRequestId = UsageAttribution.requiredRequestId(command.sourceRequestId());
        String reason = UsageAttribution.optionalReason(command.reason());
        LocalDateTime now = LocalDateTime.now(clock);
        String reservationNo = command.reservationNo().trim();
        Reservation snapshot = reservations.findByNo(reservationNo);
        if (snapshot == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        wallet.ensureAccount(snapshot.userId(), now);
        wallet.lockAccount(snapshot.userId());
        Reservation reservation = reservations.lockByNo(reservationNo);
        if (reservation == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        String usageKey = "usage:" + reservationNo;
        UsageSnapshot existing = reservations.findUsageSnapshotForShareByKey(usageKey);
        if (existing != null) {
            return replayFinalize(reservation, existing);
        }
        String finalStatus;
        boolean releasedFrozen = false;
        if ("RESERVED".equals(reservation.status())) {
            if (reservations.markReleased(reservationNo, "RELEASED", now) == 0) {
                throw new QuotaExceptions.QuotaConflictException("预留状态已变化");
            }
            wallet.releaseReservation(reservation.userId(), reservationNo,
                    reservation.reservedCredits(), now);
            finalStatus = "RELEASED";
            releasedFrozen = true;
        } else if ("EXPIRED".equals(reservation.status())
                || "RELEASED".equals(reservation.status())) {
            finalStatus = reservation.status();
        } else {
            throw new QuotaExceptions.QuotaConflictException(
                    "当前预留状态不可零用量收口: " + reservation.status());
        }
        UsageCommand zeroCommand = new UsageCommand(reservationNo, "CANCELLED", 0, 0, 0, 0, 0,
                0, 0, 0, reservation.jobType(), now, null, null, source, sourceRequestId);
        String requestHash = usageFingerprint(zeroCommand);
        try {
            insertUsageRow(reservation.userId(), zeroCommand, usageKey, 0, 0, requestHash,
                    reservation.pricingRuleId(), reservation.inputCreditsPerK(),
                    reservation.outputCreditsPerK(), reservation.reasoningCreditsPerK(),
                    reservation.cachedCreditsPerK(), source, sourceRequestId, now);
        } catch (DuplicateKeyException duplicate) {
            UsageSnapshot raced = reservations.findUsageSnapshotForShareByKey(usageKey);
            if (raced != null) {
                return replayFinalize(reservation, raced);
            }
            throw duplicate;
        }
        if (releasedFrozen) {
            metrics.counter("quota_released_total").increment();
        }
        metrics.counter("quota_zero_usage_finalized_total").increment();
        audit.append(source, 0, "QUOTA_ZERO_USAGE_FINALIZED", "user", reservation.userId(),
                finalizeAuditJson(reservationNo, finalStatus, source, sourceRequestId, reason));
        return new FinalizeUnusedResult(reservationNo, finalStatus, "CANCELLED", 0, 0, false,
                false);
    }

    private static FinalizeUnusedResult replayFinalize(Reservation reservation,
                                                        UsageSnapshot usage) {
        if (!usage.zeroUsageCancelled()) {
            throw new QuotaExceptions.QuotaConflictException(
                    "该预留已有非零或非 CANCELLED 用量记录，不可按零用量收口");
        }
        return new FinalizeUnusedResult(reservation.reservationNo(), reservation.status(),
                usage.outcome(), usage.actualCredits(), usage.unbilledCredits(), false, true);
    }

    private static String finalizeAuditJson(String reservationNo, String status, String source,
                                            String sourceRequestId, String reason) {
        return "{\"reservationNo\":" + json(reservationNo) + ",\"status\":" + json(status)
                + ",\"outcome\":\"CANCELLED\",\"actualCredits\":0,\"unbilledCredits\":0"
                + ",\"source\":" + json(source) + ",\"sourceRequestId\":"
                + json(sourceRequestId) + ",\"reason\":" + json(reason) + "}";
    }

    public int expireExpired(LocalDateTime now) {
        return retry.execute("quota.expireExpired", () -> doExpireExpired(now));
    }

    private int doExpireExpired(LocalDateTime now) {
        List<Reservation> expired = reservations.findExpired(now, 100);
        int count = 0;
        for (Reservation candidate : expired) {
            wallet.ensureAccount(candidate.userId(), now);
            wallet.lockAccount(candidate.userId());
            Reservation reservation = reservations.lockByNo(candidate.reservationNo());
            if (reservation == null) {
                continue;
            }
            if (reservations.markExpiredIfDue(reservation.reservationNo(), now) > 0) {
                wallet.releaseReservation(reservation.userId(), reservation.reservationNo(),
                        reservation.reservedCredits(), now);
                metrics.counter("quota_expired_total").increment();
                count++;
            }
        }
        return count;
    }

    @Scheduled(fixedDelayString = "${bookfriend.quota.expiry-poll-ms:60000}")
    public void expiryPoll() {
        expireExpired(LocalDateTime.now(clock));
    }

    private UnbilledCollection collectOutstandingUnbilled(long userId, LocalDateTime now,
                                                          boolean strict) {
        wallet.ensureAccount(userId, now);
        WalletAccount account = wallet.lockAccount(userId);
        List<Reservation> pending = reservations.lockUnbilledByUser(userId);
        List<UsageRecord> postpaidPending = reservations.lockPostpaidUnbilledByUser(userId);
        long total = pending.stream().mapToLong(Reservation::unbilledCredits).sum()
                + postpaidPending.stream().mapToLong(UsageRecord::unbilledCredits).sum();
        if (total <= 0) {
            return new UnbilledCollection(0, 0, 0, 0);
        }
        long available = account == null ? 0 : account.availableCredits();
        if (strict && available < total) {
            throw new QuotaExceptions.UnbilledOutstandingException(
                    "存在未结清的超额用量 " + total + " credits（可用 " + available
                            + " credits），请先充值或还款");
        }
        long budget = available;
        long collected = 0;
        int itemCount = 0;
        for (Reservation reservation : pending) {
            long amount = reservation.unbilledCredits();
            if (amount <= 0 || budget <= 0) {
                if (budget <= 0) {
                    break;
                }
                continue;
            }
            long take = strict ? amount : Math.min(amount, budget);
            long charged = wallet.chargeAvailable(userId,
                    unbilledKey(reservation.reservationNo()), take, now);
            if (charged != take) {
                throw new WalletExceptions.WalletInconsistencyException("未结清超额用量扣款异常");
            }
            if (reservations.collectUnbilled(reservation.reservationNo(), take, now) != 1
                    || reservations.collectUsageUnbilled(reservation.reservationNo(), take) != 1) {
                throw new WalletExceptions.WalletInconsistencyException("超额用量清账记录不一致");
            }
            budget -= take;
            collected += take;
            itemCount++;
        }
        for (UsageRecord usage : postpaidPending) {
            long amount = usage.unbilledCredits();
            if (amount <= 0 || budget <= 0) {
                if (budget <= 0) {
                    break;
                }
                continue;
            }
            long take = strict ? amount : Math.min(amount, budget);
            long charged = wallet.chargeAvailable(userId,
                    unbilledKey(usage.reservationNo()), take, now);
            if (charged != take) {
                throw new WalletExceptions.WalletInconsistencyException("未结清超额用量扣款异常");
            }
            if (reservations.collectUsageUnbilled(usage.reservationNo(), take) != 1) {
                throw new WalletExceptions.WalletInconsistencyException("超额用量清账记录不一致");
            }
            budget -= take;
            collected += take;
            itemCount++;
        }
        if (collected > 0) {
            metrics.counter("quota_unbilled_collected_total").increment(collected);
        }
        return new UnbilledCollection(collected, total, total - collected, itemCount);
    }

    private static String unbilledKey(String reservationNo) {
        return "unbilled:" + reservationNo + ":" + UUID.randomUUID();
    }

    @Override
    public boolean hasOpenReservations(long userId) {
        for (Reservation reservation : reservations.lockOpenByUser(userId)) {
            if ("RESERVED".equals(reservation.status())) {
                return true;
            }
            if (reservations.findUsageForShareByKey("usage:" + reservation.reservationNo()) == null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean hasOutstandingUnbilled(long userId) {
        return reservations.sumUnbilledByUser(userId) > 0;
    }

    @Override
    public long outstandingUnbilledCredits(long userId) {
        return reservations.sumUnbilledByUser(userId);
    }

    @Override
    public long collectUnbilledBestEffort(long userId) {
        return collectOutstandingUnbilled(userId, LocalDateTime.now(clock), false)
                .collectedCredits();
    }

    public UnbilledCollection repayUnbilled(long userId) {
        return retry.execute("quota.repayUnbilled",
                () -> collectOutstandingUnbilled(userId, LocalDateTime.now(clock), true));
    }

    public long creditLimitFor(long userId) {
        CreditLimit limit = creditLimits.find(userId);
        return limit == null ? postpaidDefaultLimitCredits : limit.creditLimitCredits();
    }

    public Reservation get(String reservationNo) {
        return reservations.findByNo(reservationNo);
    }

    private static String reserveFingerprint(String sessionId, String clientMessageId,
                                            String jobType, long estimateCredits, String provider,
                                            String model, long promptTokens, long maxOutputTokens) {
        return RequestFingerprint.of("reserve", sessionId, clientMessageId, jobType,
                estimateCredits, trimOrNull(provider), trimOrNull(model), promptTokens,
                maxOutputTokens);
    }

    private static String usageFingerprint(UsageCommand command) {
        return RequestFingerprint.of("usage", command.reservationNo(), command.outcome(),
                command.promptTokens(), command.completionTokens(), command.reasoningTokens(),
                command.cachedTokens(), command.cacheMissTokens(), command.llmCalls(),
                command.toolCalls(), command.webCalls(), command.jobType(),
                trimOrNull(command.provider()), trimOrNull(command.model()));
    }

    private static String trimOrNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void verifyReservationReplay(Reservation existing, String requestHash,
                                         LocalDateTime now) {
        if (existing.requestHash() != null) {
            if (!existing.requestHash().equals(requestHash)) {
                throw new QuotaExceptions.QuotaConflictException("幂等键请求参数不一致");
            }
            return;
        }
        if (!legacyHashPolicy.allowsNullHash(now)) {
            throw new QuotaExceptions.QuotaConflictException(
                    "旧幂等记录已超过兼容截止时间，请更换幂等键");
        }
        metrics.counter("idempotency_legacy_null_replay_total", "resource", "reservation")
                .increment();
    }

    private SettleResult replayUsage(UsageRecord usage, String requestHash, LocalDateTime now) {
        if (usage.requestHash() != null) {
            if (!usage.requestHash().equals(requestHash)) {
                throw new QuotaExceptions.QuotaConflictException("幂等键请求参数不一致");
            }
        } else {
            if (!legacyHashPolicy.allowsNullHash(now)) {
                throw new QuotaExceptions.QuotaConflictException(
                        "旧幂等记录已超过兼容截止时间，请更换幂等键");
            }
            metrics.counter("idempotency_legacy_null_replay_total", "resource", "usage")
                    .increment();
        }
        if (usage.reservationNo().startsWith(POSTPAID_PREFIX)) {
            boolean charged = usage.unbilledCredits() == 0;
            return new SettleResult(usage.reservationNo(), "POSTPAID", usage.actualCredits(),
                    usage.unbilledCredits(), charged);
        }
        Reservation reservation = reservations.findForShareByNo(usage.reservationNo());
        if (reservation == null) {
            return new SettleResult(usage.reservationNo(), "UNKNOWN", usage.actualCredits(),
                    usage.unbilledCredits(), usage.unbilledCredits() == 0);
        }
        return new SettleResult(usage.reservationNo(), reservation.status(),
                reservation.actualCredits(), reservation.unbilledCredits(), true);
    }

    private void insertUsage(long userId, UsageCommand command, String key, long actual,
                             long unbilled, String requestHash, PricingRule rule,
                             String source, String sourceRequestId, LocalDateTime now) {
        insertUsageRow(userId, command, key, actual, unbilled, requestHash,
                rule == null ? null : rule.id(),
                rule == null ? null : rule.inputCreditsPerK(),
                rule == null ? null : rule.outputCreditsPerK(),
                rule == null ? null : rule.reasoningCreditsPerK(),
                rule == null ? null : rule.cachedCreditsPerK(),
                source, sourceRequestId, now);
    }

    private void insertUsageRow(long userId, UsageCommand command, String key, long actual,
                                long unbilled, String requestHash, Long pricingRuleId,
                                Long inputCreditsPerK, Long outputCreditsPerK,
                                Long reasoningCreditsPerK, Long cachedCreditsPerK,
                                String source, String sourceRequestId, LocalDateTime now) {
        reservations.insertUsage(command.reservationNo(), userId, command.outcome(),
                command.promptTokens(), command.completionTokens(), command.reasoningTokens(),
                command.cachedTokens(), command.cacheMissTokens(), command.llmCalls(),
                command.toolCalls(), command.webCalls(), command.jobType(), actual, unbilled,
                command.occurredAt() == null ? now : command.occurredAt(), key, requestHash,
                pricingRuleId, inputCreditsPerK, outputCreditsPerK, reasoningCreditsPerK,
                cachedCreditsPerK, source, sourceRequestId, now);
    }

    private record PricingEstimate(long credits, PricingRule rule) {
    }

    private record PricingCharge(long credits, PricingRule rule) {
    }

    private PricingCharge pricingChargeForReservation(UsageCommand command, Reservation reservation,
                                                       LocalDateTime now) {
        if (reservation.pricingRuleId() != null
                && reservation.inputCreditsPerK() != null
                && reservation.outputCreditsPerK() != null
                && reservation.reasoningCreditsPerK() != null
                && reservation.cachedCreditsPerK() != null) {
            PricingRule locked = new PricingRule(reservation.pricingRuleId(), "", "",
                    reservation.inputCreditsPerK(), reservation.outputCreditsPerK(),
                    reservation.reasoningCreditsPerK(), reservation.cachedCreditsPerK());
            return charge(command, locked);
        }
        metrics.counter("quota_pricing_fallback_total").increment();
        return actualCredits(command, now);
    }

    private PricingCharge actualCredits(UsageCommand command, LocalDateTime now) {
        PricingRule rule = pricingCache.findDefault(pricing, now);
        if (hasModelInfo(command)) {
            PricingRule modelRule = pricingCache.findForModel(pricing, command.provider(),
                    command.model(), now);
            if (modelRule != null) {
                rule = modelRule;
            }
        }
        if (rule == null) {
            return new PricingCharge(0, null);
        }
        return charge(command, rule);
    }

    private PricingCharge charge(UsageCommand command, PricingRule rule) {
        long numerator = command.promptTokens() * rule.inputCreditsPerK()
                + command.completionTokens() * rule.outputCreditsPerK()
                + command.reasoningTokens() * rule.reasoningCreditsPerK()
                + command.cachedTokens() * rule.cachedCreditsPerK();
        return new PricingCharge((numerator + 999) / 1000, rule);
    }

    private PricingEstimate estimateFor(String provider, String model, long promptTokens,
                                        long maxOutputTokens, long estimateCredits) {
        boolean hasTokens = promptTokens > 0 || maxOutputTokens > 0;
        if (hasTokens) {
            LocalDateTime pricingNow = LocalDateTime.now(clock);
            PricingRule rule = pricingCache.findDefault(pricing, pricingNow);
            if (provider != null && !provider.isBlank() && model != null && !model.isBlank()) {
                PricingRule modelRule = pricingCache.findForModel(pricing, provider, model,
                        pricingNow);
                if (modelRule != null) {
                    rule = modelRule;
                }
            }
            if (rule != null) {
                long numerator = promptTokens * rule.inputCreditsPerK()
                        + maxOutputTokens * (rule.outputCreditsPerK() + rule.reasoningCreditsPerK());
                return new PricingEstimate(Math.min((numerator + 999) / 1000, reserveMax),
                        rule);
            }
            return new PricingEstimate(reserveEstimate, null);
        }
        if (estimateCredits > 0) {
            return new PricingEstimate(Math.min(estimateCredits, reserveMax), null);
        }
        return new PricingEstimate(reserveEstimate, null);
    }

    private static boolean hasModelInfo(UsageCommand command) {
        return command.provider() != null && !command.provider().isBlank()
                && command.model() != null && !command.model().isBlank();
    }

    private static String json(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder escaped = new StringBuilder("\"");
        for (char character : value.toCharArray()) {
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }

    private static String usageJson(UsageCommand command) {
        return "{\"outcome\":\"" + command.outcome() + "\",\"prompt_tokens\":"
                + command.promptTokens() + ",\"completion_tokens\":" + command.completionTokens()
                + ",\"reasoning_tokens\":" + command.reasoningTokens() + ",\"cached_tokens\":"
                + command.cachedTokens() + ",\"cache_miss_tokens\":" + command.cacheMissTokens()
                + ",\"llm_calls\":" + command.llmCalls() + ",\"tool_calls\":" + command.toolCalls()
                + ",\"web_calls\":" + command.webCalls() + ",\"job_type\":\"" + command.jobType()
                + "\"}";
    }

    private static void validate(UsageCommand command) {
        if (command.reservationNo() == null || command.reservationNo().isBlank()) {
            throw new QuotaExceptions.QuotaValidationException("缺少 reservation_no");
        }
        if (!OUTCOMES.contains(command.outcome())) {
            throw new QuotaExceptions.QuotaValidationException("非法 outcome");
        }
        if (!JOB_TYPES.contains(command.jobType())) {
            throw new QuotaExceptions.QuotaValidationException("非法 job_type");
        }
        if (command.promptTokens() < 0 || command.completionTokens() < 0
                || command.reasoningTokens() < 0 || command.cachedTokens() < 0
                || command.cacheMissTokens() < 0 || command.llmCalls() < 0
                || command.toolCalls() < 0 || command.webCalls() < 0) {
            throw new QuotaExceptions.QuotaValidationException("usage 计数必须为非负数");
        }
        if (command.provider() != null && command.provider().length() > 64
                || command.model() != null && command.model().length() > 64) {
            throw new QuotaExceptions.QuotaValidationException("provider/model 长度不能超过 64");
        }
    }

    public record UsageCommand(String reservationNo, String outcome, long promptTokens,
                               long completionTokens, long reasoningTokens, long cachedTokens,
                               long cacheMissTokens, int llmCalls, int toolCalls, int webCalls,
                               String jobType, LocalDateTime occurredAt, String provider,
                               String model, String source, String sourceRequestId) {

        public UsageCommand(String reservationNo, String outcome, long promptTokens,
                            long completionTokens, long reasoningTokens, long cachedTokens,
                            long cacheMissTokens, int llmCalls, int toolCalls, int webCalls,
                            String jobType, LocalDateTime occurredAt, String provider,
                            String model) {
            this(reservationNo, outcome, promptTokens, completionTokens, reasoningTokens,
                    cachedTokens, cacheMissTokens, llmCalls, toolCalls, webCalls, jobType,
                    occurredAt, provider, model, null, null);
        }
    }

    public record FinalizeUnusedCommand(String reservationNo, String source,
                                        String sourceRequestId, String reason) {
    }

    public record FinalizeUnusedResult(String reservationNo, String status, String outcome,
                                       long actualCredits, long unbilledCredits, boolean charged,
                                       boolean idempotent) {
    }

    public record SettleResult(String reservationNo, String status, long actualCredits,
                               long unbilledCredits, boolean charged) {
    }

    public record UnbilledCollection(long collectedCredits, long outstandingBeforeCredits,
                                     long remainingCredits, int itemCount) {
    }
}
