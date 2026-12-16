package com.bookfriend.foundation.quota.service;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.quota.domain.CreditLimit;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.domain.UnbilledAdjustment;
import com.bookfriend.foundation.quota.domain.UnbilledItem;
import com.bookfriend.foundation.quota.domain.UnbilledStats;
import com.bookfriend.foundation.quota.domain.UnbilledUserSummary;
import com.bookfriend.foundation.quota.domain.UsageRecord;
import com.bookfriend.foundation.quota.persistence.CreditLimitMapper;
import com.bookfriend.foundation.quota.persistence.QuotaMapper;
import com.bookfriend.foundation.quota.persistence.UnbilledAdjustmentMapper;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class QuotaExposureService {

    private static final int MAX_LIST_SIZE = 100;
    private static final Pattern BATCH_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private final QuotaMapper quota;
    private final CreditLimitMapper creditLimits;
    private final UnbilledAdjustmentMapper adjustments;
    private final QuotaService quotaService;
    private final WalletService wallet;
    private final AuditService audit;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final long defaultLimitCredits;
    private final long maxLimitCredits;
    private final AtomicLong unbilledUsers = new AtomicLong();
    private final AtomicLong unbilledOldestAge = new AtomicLong();
    private final AtomicLong unbilledCredits = new AtomicLong();

    public QuotaExposureService(QuotaMapper quota, CreditLimitMapper creditLimits,
                                UnbilledAdjustmentMapper adjustments, QuotaService quotaService,
                                WalletService wallet, AuditService audit, Clock clock,
                                MeterRegistry metrics,
                                @Value("${bookfriend.quota.postpaid-default-limit-credits:0}")
                                long defaultLimitCredits,
                                @Value("${bookfriend.quota.credit-limit-max:1000000000}")
                                long maxLimitCredits) {
        if (defaultLimitCredits < 0 || maxLimitCredits < defaultLimitCredits) {
            throw new IllegalStateException(
                    "credit limits must satisfy 0 <= postpaid-default-limit-credits <= credit-limit-max");
        }
        this.quota = quota;
        this.creditLimits = creditLimits;
        this.adjustments = adjustments;
        this.quotaService = quotaService;
        this.wallet = wallet;
        this.audit = audit;
        this.clock = clock;
        this.metrics = metrics;
        this.defaultLimitCredits = defaultLimitCredits;
        this.maxLimitCredits = maxLimitCredits;
        Gauge.builder("quota_unbilled_users", unbilledUsers, AtomicLong::get).register(metrics);
        Gauge.builder("quota_unbilled_oldest_age", unbilledOldestAge, AtomicLong::get)
                .register(metrics);
        Gauge.builder("quota_unbilled_outstanding_credits", unbilledCredits, AtomicLong::get)
                .register(metrics);
    }

    public UnbilledView unbilled(long userId) {
        requireUser(userId);
        List<UnbilledItem> items = quota.listUnbilledItems(userId);
        long reservationCredits = items.stream()
                .filter(item -> "RESERVATION".equals(item.kind()))
                .mapToLong(UnbilledItem::unbilledCredits).sum();
        long postpaidCredits = items.stream()
                .filter(item -> "POSTPAID".equals(item.kind()))
                .mapToLong(UnbilledItem::unbilledCredits).sum();
        LocalDateTime oldest = items.stream().map(UnbilledItem::createdAt)
                .filter(value -> value != null).min(LocalDateTime::compareTo).orElse(null);
        return new UnbilledView(userId, reservationCredits + postpaidCredits, reservationCredits,
                postpaidCredits, items.size(), oldest, creditLimitFor(userId),
                defaultLimitCredits, items.stream().map(UnbilledItemView::from).toList());
    }

    @Transactional
    public RepayResult repay(long userId) {
        requireUser(userId);
        QuotaService.UnbilledCollection collection = quotaService.repayUnbilled(userId);
        if (collection.collectedCredits() > 0) {
            metrics.counter("quota_unbilled_repaid_total").increment(collection.collectedCredits());
        }
        refreshUnbilledMetrics();
        WalletAccount account = wallet.account(userId);
        return new RepayResult(collection.collectedCredits(),
                account == null ? 0 : account.availableCredits(), unbilled(userId));
    }

    public UnbilledOverview overview(int limit) {
        requireLimit(limit);
        UnbilledStats stats = quota.unbilledStats();
        List<UnbilledUserView> users = quota.listUnbilledUsers(defaultLimitCredits, limit).stream()
                .map(UnbilledUserView::from).toList();
        return new UnbilledOverview(stats.userCount(), stats.totalOutstandingCredits(),
                stats.oldestCreatedAt(), defaultLimitCredits, users);
    }

    @Transactional
    public AdjustmentView adjustUnbilled(long operatorId, String batchKey, long userId,
                                         Long amountCredits, String reason) {
        requireUser(userId);
        String key = batchKey == null ? "" : batchKey.trim();
        if (!BATCH_KEY.matcher(key).matches()) {
            throw new QuotaExceptions.QuotaValidationException("batchKey 需为 1-64 位字母/数字/._:-");
        }
        String normalizedReason = reason == null ? "" : reason.trim();
        if (normalizedReason.isEmpty() || normalizedReason.length() > 500) {
            throw new QuotaExceptions.QuotaValidationException("reason 必填且不超过 500 字符");
        }
        if (amountCredits != null && amountCredits <= 0) {
            throw new QuotaExceptions.QuotaValidationException("amountCredits 必须为正数");
        }
        UnbilledAdjustment existing = adjustments.findByBatchKey(key);
        if (existing != null) {
            return replay(existing, userId, amountCredits, normalizedReason);
        }
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.ensureAccount(userId, now);
        wallet.lockAccount(userId);
        existing = adjustments.findByBatchKey(key);
        if (existing != null) {
            return replay(existing, userId, amountCredits, normalizedReason);
        }
        List<Reservation> reservations = quota.lockUnbilledByUser(userId);
        List<UsageRecord> postpaid = quota.lockPostpaidUnbilledByUser(userId);
        long total = reservations.stream().mapToLong(Reservation::unbilledCredits).sum()
                + postpaid.stream().mapToLong(UsageRecord::unbilledCredits).sum();
        if (total <= 0) {
            throw new QuotaExceptions.QuotaValidationException("没有未结清的超额用量可核销");
        }
        long requested = amountCredits == null ? total : amountCredits;
        if (requested > total) {
            throw new QuotaExceptions.QuotaValidationException(
                    "核销金额 " + requested + " 超过未结清金额 " + total);
        }
        List<PlanItem> plan = buildPlan(reservations, postpaid, requested);
        String detailJson = planJson(plan);
        try {
            adjustments.insert(key, userId, requested, normalizedReason, operatorId, detailJson,
                    now);
        } catch (DuplicateKeyException race) {
            UnbilledAdjustment winner = adjustments.findByBatchKey(key);
            if (winner != null) {
                return replay(winner, userId, amountCredits, normalizedReason);
            }
            throw new QuotaExceptions.QuotaConflictException("批次号冲突，请重试");
        }
        long batchId = adjustments.lastInsertId();
        for (PlanItem item : plan) {
            if (item.reservation()) {
                if (quota.writeOffReservationUnbilled(item.reservationNo(), item.amountCredits(),
                        now) != 1
                        || quota.writeOffUsageUnbilled(item.reservationNo(),
                        item.amountCredits()) != 1) {
                    throw new WalletExceptions.WalletInconsistencyException(
                            "未结清用量核销记录不一致");
                }
            } else if (quota.writeOffUsageUnbilled(item.reservationNo(),
                    item.amountCredits()) != 1) {
                throw new WalletExceptions.WalletInconsistencyException(
                        "未结清用量核销记录不一致");
            }
        }
        audit.append("ADMIN", operatorId, "UNBILLED_ADJUSTMENT", "user", userId,
                "{\"batchId\":" + batchId + ",\"batchKey\":" + json(key)
                        + ",\"amountCredits\":" + requested + ",\"reason\":"
                        + json(normalizedReason) + "}");
        metrics.counter("quota_unbilled_written_off_total").increment(requested);
        metrics.counter("quota_unbilled_adjustments_total").increment();
        refreshUnbilledMetrics();
        return new AdjustmentView(batchId, key, userId, requested, normalizedReason, operatorId,
                now, true);
    }

    public CreditLimitView limitFor(long userId) {
        requireUser(userId);
        CreditLimit limit = creditLimits.find(userId);
        if (limit == null) {
            return new CreditLimitView(userId, defaultLimitCredits, defaultLimitCredits, true,
                    null, null);
        }
        return new CreditLimitView(userId, limit.creditLimitCredits(), defaultLimitCredits, false,
                limit.updatedAt(), limit.updatedBy());
    }

    public CreditLimitList listLimits(int limit) {
        requireLimit(limit);
        return new CreditLimitList(defaultLimitCredits, creditLimits.list(limit).stream()
                .map(limitRow -> new CreditLimitView(limitRow.userId(),
                        limitRow.creditLimitCredits(), defaultLimitCredits, false,
                        limitRow.updatedAt(), limitRow.updatedBy()))
                .toList());
    }

    @Transactional
    public CreditLimitView setLimit(long operatorId, long userId, long creditLimitCredits,
                                    String reason) {
        requireUser(userId);
        if (creditLimitCredits < 0 || creditLimitCredits > maxLimitCredits) {
            throw new QuotaExceptions.QuotaValidationException(
                    "creditLimitCredits 需在 0-" + maxLimitCredits + " 之间");
        }
        String normalizedReason = reason == null ? "" : reason.trim();
        if (normalizedReason.length() > 200) {
            throw new QuotaExceptions.QuotaValidationException("reason 不超过 200 字符");
        }
        long before = creditLimitFor(userId);
        LocalDateTime now = LocalDateTime.now(clock);
        creditLimits.upsert(userId, creditLimitCredits, now, operatorId);
        audit.append("ADMIN", operatorId, "CREDIT_LIMIT_SET", "user", userId,
                "{\"before\":" + before + ",\"after\":" + creditLimitCredits + ",\"reason\":"
                        + json(normalizedReason) + "}");
        metrics.counter("quota_credit_limit_set_total").increment();
        return new CreditLimitView(userId, creditLimitCredits, defaultLimitCredits, false, now,
                operatorId);
    }

    @Scheduled(fixedDelayString = "${bookfriend.quota.unbilled-metrics-ms:60000}")
    public void refreshUnbilledMetrics() {
        UnbilledStats stats = quota.unbilledStats();
        long users = stats.userCount();
        long credits = stats.totalOutstandingCredits();
        long age = 0;
        if (stats.oldestCreatedAt() != null) {
            age = Math.max(0, Duration.between(stats.oldestCreatedAt(),
                    LocalDateTime.now(clock)).getSeconds());
        }
        unbilledUsers.set(users);
        unbilledCredits.set(credits);
        unbilledOldestAge.set(age);
    }

    private long creditLimitFor(long userId) {
        return quotaService.creditLimitFor(userId);
    }

    private AdjustmentView replay(UnbilledAdjustment existing, long userId, Long amountCredits,
                                  String reason) {
        if (existing.userId() != userId || !existing.reason().equals(reason)
                || (amountCredits != null && existing.amountCredits() != amountCredits)) {
            throw new QuotaExceptions.QuotaConflictException("幂等批次号已用于不同请求");
        }
        return new AdjustmentView(existing.id(), existing.batchKey(), existing.userId(),
                existing.amountCredits(), existing.reason(), existing.operatorId(),
                existing.createdAt(), false);
    }

    private static List<PlanItem> buildPlan(List<Reservation> reservations,
                                            List<UsageRecord> postpaid, long requested) {
        List<PlanItem> plan = new ArrayList<>();
        long remaining = requested;
        for (Reservation reservation : reservations) {
            if (remaining <= 0) {
                break;
            }
            long take = Math.min(remaining, reservation.unbilledCredits());
            if (take > 0) {
                plan.add(new PlanItem(true, reservation.reservationNo(), take));
                remaining -= take;
            }
        }
        for (UsageRecord usage : postpaid) {
            if (remaining <= 0) {
                break;
            }
            long take = Math.min(remaining, usage.unbilledCredits());
            if (take > 0) {
                plan.add(new PlanItem(false, usage.reservationNo(), take));
                remaining -= take;
            }
        }
        if (remaining > 0) {
            throw new QuotaExceptions.QuotaConflictException("未结清用量在核销期间发生变化");
        }
        return plan;
    }

    private static String planJson(List<PlanItem> plan) {
        StringBuilder json = new StringBuilder("{\"items\":[");
        for (int index = 0; index < plan.size(); index++) {
            PlanItem item = plan.get(index);
            if (index > 0) {
                json.append(',');
            }
            json.append("{\"kind\":\"").append(item.reservation() ? "RESERVATION" : "POSTPAID")
                    .append("\",\"reservationNo\":").append(json(item.reservationNo()))
                    .append(",\"amountCredits\":").append(item.amountCredits()).append('}');
        }
        return json.append("]}").toString();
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

    private static void requireUser(long userId) {
        if (userId <= 0) {
            throw new QuotaExceptions.QuotaValidationException("userId 不合法");
        }
    }

    private static void requireLimit(int limit) {
        if (limit < 1 || limit > MAX_LIST_SIZE) {
            throw new QuotaExceptions.QuotaValidationException("limit 需在 1-100 之间");
        }
    }

    private record PlanItem(boolean reservation, String reservationNo, long amountCredits) {
    }

    public record UnbilledItemView(String kind, String reservationNo, long outstandingCredits,
                                   LocalDateTime createdAt) {
        static UnbilledItemView from(UnbilledItem item) {
            return new UnbilledItemView(item.kind(), item.reservationNo(),
                    item.unbilledCredits(), item.createdAt());
        }
    }

    public record UnbilledView(long userId, long outstandingCredits, long reservationCredits,
                               long postpaidCredits, int itemCount,
                               LocalDateTime oldestCreatedAt, long creditLimitCredits,
                               long defaultLimitCredits, List<UnbilledItemView> items) {
    }

    public record RepayResult(long collectedCredits, long availableCredits,
                              UnbilledView unbilled) {
    }

    public record UnbilledUserView(long userId, long outstandingCredits,
                                   long reservationCredits, long postpaidCredits,
                                   long writtenOffCredits, int itemCount,
                                   LocalDateTime oldestCreatedAt, long creditLimitCredits) {
        static UnbilledUserView from(UnbilledUserSummary summary) {
            return new UnbilledUserView(summary.userId(), summary.outstandingCredits(),
                    summary.reservationCredits(), summary.postpaidCredits(),
                    summary.writtenOffCredits(), summary.itemCount(),
                    summary.oldestCreatedAt(), summary.creditLimitCredits());
        }
    }

    public record UnbilledOverview(long userCount, long totalOutstandingCredits,
                                   LocalDateTime oldestCreatedAt, long defaultLimitCredits,
                                   List<UnbilledUserView> users) {
    }

    public record AdjustmentView(long id, String batchKey, long userId, long amountCredits,
                                 String reason, long operatorId, LocalDateTime createdAt,
                                 boolean created) {
    }

    public record CreditLimitView(long userId, long creditLimitCredits, long defaultLimitCredits,
                                  boolean defaultLimit, LocalDateTime updatedAt,
                                  Long updatedBy) {
    }

    public record CreditLimitList(long defaultLimitCredits, List<CreditLimitView> items) {
    }
}
