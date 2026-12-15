package com.bookfriend.foundation.quota.service;

import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import com.bookfriend.foundation.quota.domain.PricingRule;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.domain.UsageRecord;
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
import org.springframework.transaction.annotation.Transactional;

@Service
public class QuotaService {

    private static final Set<String> JOB_TYPES = Set.of("chat", "knowledge", "profile", "probe", "eval");
    private static final Set<String> OUTCOMES = Set.of("SUCCESS", "CANCELLED", "ERROR");
    private static final String POSTPAID_PREFIX = "postpaid:";

    private final QuotaMapper reservations;
    private final PricingMapper pricing;
    private final PricingCache pricingCache;
    private final WalletService wallet;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final long reserveEstimate;
    private final long reserveMax;
    private final int reservationTtlMinutes;

    public QuotaService(QuotaMapper reservations, PricingMapper pricing, PricingCache pricingCache,
                        WalletService wallet, Clock clock, MeterRegistry metrics,
                        @Value("${bookfriend.quota.reserve-estimate:500}") long reserveEstimate,
                        @Value("${bookfriend.quota.reserve-max:2000}") long reserveMax,
                        @Value("${bookfriend.quota.reservation-ttl-minutes:30}") int reservationTtlMinutes) {
        this.reservations = reservations;
        this.pricing = pricing;
        this.pricingCache = pricingCache;
        this.wallet = wallet;
        this.clock = clock;
        this.metrics = metrics;
        this.reserveEstimate = reserveEstimate;
        this.reserveMax = reserveMax;
        this.reservationTtlMinutes = reservationTtlMinutes;
    }

    @Transactional
    public Reservation reserve(long userId, String sessionId, String clientMessageId,
                               String jobType, long estimateCredits) {
        return reserve(userId, sessionId, clientMessageId, jobType, estimateCredits,
                null, null, 0, 0);
    }

    @Transactional
    public Reservation reserve(long userId, String sessionId, String clientMessageId,
                               String jobType, long estimateCredits, String provider, String model,
                               long promptTokens, long maxOutputTokens) {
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
        Reservation existing = reservations.findByKey(key);
        if (existing != null) {
            verifyReservationReplay(existing, requestHash);
            return existing;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        WalletAccount account = wallet.ensureAccount(userId, now);
        PricingEstimate estimate = estimateFor(provider, model, promptTokens, maxOutputTokens,
                estimateCredits);
        long amount = Math.min(estimate.credits(), account.availableCredits());
        if (amount <= 0) {
            throw new WalletExceptions.InsufficientCreditsException("账户 credits 不足，无法预留");
        }
        wallet.freezeForReservation(userId, key, amount, now);
        String reservationNo = "RSV-" + UUID.randomUUID();
        try {
            reservations.insert(reservationNo, userId, sessionId, clientMessageId, jobType,
                    amount, key, requestHash, estimate.pricingRuleId(),
                    now.plusMinutes(reservationTtlMinutes), now);
        } catch (DuplicateKeyException error) {
            Reservation raced = reservations.findForShareByKey(key);
            if (raced != null) {
                verifyReservationReplay(raced, requestHash);
                return raced;
            }
            throw error;
        }
        metrics.counter("quota_reserved_total").increment();
        return reservations.findByNo(reservationNo);
    }

    @Transactional
    public SettleResult settle(long userId, UsageCommand command) {
        validate(command);
        LocalDateTime now = LocalDateTime.now(clock);
        String key = "usage:" + command.reservationNo();
        String requestHash = usageFingerprint(command);
        UsageRecord existing = reservations.findUsageByKey(key);
        if (existing != null) {
            return replayUsage(existing, requestHash);
        }
        PricingCharge pricing = actualCredits(command, now);
        long actual = pricing.credits();
        PricingRule pricingRule = pricing.rule();
        String usageJson = usageJson(command);
        if (command.reservationNo().startsWith(POSTPAID_PREFIX)) {
            boolean charged = wallet.postpaidCharge(userId,
                    command.reservationNo().substring(POSTPAID_PREFIX.length()), actual, now);
            long billed = charged ? actual : 0;
            long unbilled = actual - billed;
            try {
                insertUsage(command, key, billed, unbilled, requestHash, pricingRule, now);
            } catch (DuplicateKeyException duplicate) {
                UsageRecord winner = reservations.findUsageForShareByKey(key);
                if (winner != null) {
                    return replayUsage(winner, requestHash);
                }
                throw duplicate;
            }
            return new SettleResult(command.reservationNo(), "POSTPAID", billed, unbilled,
                    charged);
        }
        Reservation reservation = reservations.lockByNo(command.reservationNo());
        if (reservation == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        UsageRecord concurrent = reservations.findUsageForShareByKey(key);
        if (concurrent != null) {
            return replayUsage(concurrent, requestHash);
        }
        if (!"RESERVED".equals(reservation.status())) {
            long charged = wallet.chargeAvailable(reservation.userId(),
                    "late:" + command.reservationNo(), actual, now);
            long billed = charged;
            long unbilled = actual - billed;
            if (reservations.addLateUnbilled(command.reservationNo(), unbilled, usageJson, now) == 0) {
                throw new QuotaExceptions.QuotaConflictException("预留状态已变化");
            }
            insertUsage(command, key, billed, unbilled, requestHash, pricingRule, now);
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
        insertUsage(command, key, billed, unbilled, requestHash, pricingRule, now);
        metrics.counter("quota_settled_total").increment();
        if (chargedOverage > 0) {
            metrics.counter("quota_overage_charged_total").increment(chargedOverage);
        }
        if (unbilled > 0) {
            metrics.counter("quota_unbilled_total").increment(unbilled);
        }
        return new SettleResult(command.reservationNo(), "SETTLED", billed, unbilled, true);
    }

    @Transactional
    public Reservation renewLease(String reservationNo) {
        Reservation reservation = reservations.lockByNo(reservationNo);
        if (reservation == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        if (!"RESERVED".equals(reservation.status())) {
            return reservation;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime candidate = now.plusMinutes(reservationTtlMinutes);
        LocalDateTime expiresAt = reservation.expiresAt() != null
                && reservation.expiresAt().isAfter(candidate)
                ? reservation.expiresAt() : candidate;
        if (reservations.extendExpiry(reservationNo, expiresAt, now) == 0) {
            throw new QuotaExceptions.QuotaConflictException("预留状态已变化");
        }
        metrics.counter("quota_lease_renewed_total").increment();
        return reservations.findByNo(reservationNo);
    }

    @Transactional
    public Reservation release(String reservationNo) {
        Reservation reservation = reservations.lockByNo(reservationNo);
        if (reservation == null) {
            throw new QuotaExceptions.ReservationNotFoundException("预留不存在");
        }
        if (!"RESERVED".equals(reservation.status())) {
            return reservation;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (reservations.markReleased(reservationNo, "RELEASED", now) > 0) {
            wallet.releaseReservation(reservation.userId(), reservationNo,
                    reservation.reservedCredits(), now);
            metrics.counter("quota_released_total").increment();
        }
        return reservations.findByNo(reservationNo);
    }

    @Transactional
    public int expireExpired(LocalDateTime now) {
        List<Reservation> expired = reservations.findExpired(now, 100);
        int count = 0;
        for (Reservation candidate : expired) {
            Reservation reservation = reservations.lockByNo(candidate.reservationNo());
            if (reservation != null && "RESERVED".equals(reservation.status())
                    && reservations.markReleased(reservation.reservationNo(), "EXPIRED", now) > 0) {
                wallet.releaseReservation(reservation.userId(), reservation.reservationNo(),
                        reservation.reservedCredits(), now);
                metrics.counter("quota_expired_total").increment();
                count++;
            }
        }
        return count;
    }

    @Transactional
    @Scheduled(fixedDelayString = "${bookfriend.quota.expiry-poll-ms:60000}")
    public void expiryPoll() {
        expireExpired(LocalDateTime.now(clock));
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

    private static void verifyReservationReplay(Reservation existing, String requestHash) {
        if (existing.requestHash() != null && !existing.requestHash().equals(requestHash)) {
            throw new QuotaExceptions.QuotaConflictException("幂等键请求参数不一致");
        }
    }

    private SettleResult replayUsage(UsageRecord usage, String requestHash) {
        if (usage.requestHash() != null && !usage.requestHash().equals(requestHash)) {
            throw new QuotaExceptions.QuotaConflictException("幂等键请求参数不一致");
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

    private void insertUsage(UsageCommand command, String key, long actual, long unbilled,
                             String requestHash, PricingRule rule, LocalDateTime now) {
        reservations.insertUsage(command.reservationNo(), command.outcome(),
                command.promptTokens(), command.completionTokens(), command.reasoningTokens(),
                command.cachedTokens(), command.cacheMissTokens(), command.llmCalls(),
                command.toolCalls(), command.webCalls(), command.jobType(), actual, unbilled,
                command.occurredAt() == null ? now : command.occurredAt(), key, requestHash,
                rule == null ? null : rule.id(),
                rule == null ? null : rule.inputCreditsPerK(),
                rule == null ? null : rule.outputCreditsPerK(),
                rule == null ? null : rule.reasoningCreditsPerK(),
                rule == null ? null : rule.cachedCreditsPerK(), now);
    }

    private record PricingEstimate(long credits, Long pricingRuleId) {
    }

    private record PricingCharge(long credits, PricingRule rule) {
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
                        rule.id());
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
                               String model) {
    }

    public record SettleResult(String reservationNo, String status, long actualCredits,
                               long unbilledCredits, boolean charged) {
    }
}
