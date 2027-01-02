package com.bookfriend.gateway.query.service;

import com.bookfriend.gateway.billing.service.ReaderSubscriptionService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorAction;
import com.bookfriend.gateway.common.api.ErrorActionProvider;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.metering.service.PricingService;
import com.bookfriend.gateway.query.mapper.ReaderStatsMapper;
import com.bookfriend.gateway.query.model.UsageClientRow;
import com.bookfriend.gateway.query.model.UsageDailyRow;
import com.bookfriend.gateway.query.model.UsageFailedRow;
import com.bookfriend.gateway.query.model.UsageModelRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Reader usage summary: period usage, per-model/per-client breakdown, failed-request accounting,
 * recent burn and estimated days remaining, plus the same actionable options as the 402 error.
 */
@Service
public class UsageSummaryService {

    private static final int DEFAULT_RANGE_DAYS = 30;
    private static final int MAX_RANGE_DAYS = 400;
    private static final int BURN_WINDOW_DAYS = 7;

    private final ReaderStatsMapper statsMapper;
    private final ReaderQueryService readerQueryService;
    private final ReaderSubscriptionService subscriptionService;
    private final ErrorActionProvider errorActionProvider;
    private final PricingService pricingService;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public UsageSummaryService(
            ReaderStatsMapper statsMapper,
            ReaderQueryService readerQueryService,
            ReaderSubscriptionService subscriptionService,
            ErrorActionProvider errorActionProvider,
            PricingService pricingService,
            BusinessCalendar calendar,
            Clock clock) {
        this.statsMapper = statsMapper;
        this.readerQueryService = readerQueryService;
        this.subscriptionService = subscriptionService;
        this.errorActionProvider = errorActionProvider;
        this.pricingService = pricingService;
        this.calendar = calendar;
        this.clock = clock;
    }

    public UsageSummaryView summary(long userId, String fromRaw, String toRaw) {
        Instant now = clock.instant();
        ReaderSubscriptionService.SubscriptionView subscription = subscriptionService.view(userId);
        Instant from;
        Instant to;
        if (fromRaw == null && toRaw == null) {
            to = now.plusSeconds(1);
            from = subscription.active() && subscription.periodStart() != null
                    ? subscription.periodStart()
                    : now.minus(DEFAULT_RANGE_DAYS, ChronoUnit.DAYS);
            if (!to.isAfter(from)) {
                from = to.minusSeconds(1);
            }
        } else if (fromRaw != null && toRaw != null) {
            from = parseInstant(fromRaw, "from");
            to = parseInstant(toRaw, "to");
            if (!to.isAfter(from)) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "to 必须晚于 from");
            }
            if (Duration.between(from, to).compareTo(Duration.ofDays(MAX_RANGE_DAYS)) > 0) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "查询区间不能超过 " + MAX_RANGE_DAYS + " 天");
            }
        } else {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "from 与 to 需同时提供或同时省略");
        }

        ReaderQueryService.WalletView wallet = readerQueryService.wallet(userId);
        int offsetMinutes = calendar.offsetMinutesAt(from);
        List<ModelUsage> byModel = statsMapper.sumByModel(userId, from, to).stream()
                .map(row -> toModelUsage(row))
                .toList();
        List<ClientUsage> byClient = statsMapper.sumByClient(userId, from, to).stream()
                .map(UsageSummaryService::toClientUsage)
                .toList();
        List<DailyUsage> daily = statsMapper.sumDaily(userId, from, to, offsetMinutes).stream()
                .map(UsageSummaryService::toDailyUsage)
                .toList();
        UsageFailedRow failedRow = statsMapper.failedStats(userId, from, to);
        FailedUsage failed = failedRow == null
                ? new FailedUsage(0L, 0L, 0L, 0L)
                : new FailedUsage(
                        failedRow.getFailedCount(),
                        failedRow.getChargedCount(),
                        failedRow.getReleasedCount(),
                        failedRow.getChargedMicros());

        Instant burnFrom = now.minus(BURN_WINDOW_DAYS, ChronoUnit.DAYS);
        long burnWindowMicros = statsMapper.sumCost(userId, burnFrom, now.plusSeconds(1));
        long dailyBurnMicros = burnWindowMicros / BURN_WINDOW_DAYS;
        Long estimatedDaysRemaining = null;
        if (dailyBurnMicros > 0) {
            estimatedDaysRemaining = wallet.totalAvailableMicros() / dailyBurnMicros;
        }
        List<ErrorAction> actions = errorActionProvider.insufficientBalanceActions(userId);
        return new UsageSummaryView(
                from,
                to,
                now,
                wallet,
                subscription,
                byModel,
                byClient,
                daily,
                dailyBurnMicros,
                estimatedDaysRemaining,
                failed,
                actions.isEmpty() ? null : actions);
    }

    private ModelUsage toModelUsage(UsageModelRow row) {
        return new ModelUsage(
                row.getModel(),
                row.getRequests(),
                row.getFailedRequests(),
                row.getPromptTokens(),
                row.getCompletionTokens(),
                row.getCostMicros(),
                pricingService.multiplierFor(row.getModel()));
    }

    private static ClientUsage toClientUsage(UsageClientRow row) {
        return new ClientUsage(row.getClientFeature(), row.getRequests(), row.getFailedRequests(), row.getCostMicros());
    }

    private static DailyUsage toDailyUsage(UsageDailyRow row) {
        return new DailyUsage(row.getDay(), row.getRequests(), row.getCostMicros());
    }

    private static Instant parseInstant(String raw, String name) {
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException e) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, name + " 必须为 ISO-8601 时间");
        }
    }

    public record UsageSummaryView(
            Instant from,
            Instant to,
            Instant generatedAt,
            ReaderQueryService.WalletView wallet,
            ReaderSubscriptionService.SubscriptionView subscription,
            List<ModelUsage> byModel,
            List<ClientUsage> byClient,
            List<DailyUsage> daily,
            long recentDailyBurnMicros,
            Long estimatedDaysRemaining,
            FailedUsage failedRequests,
            List<ErrorAction> actions) {}

    public record ModelUsage(
            String model,
            long requests,
            long failedRequests,
            long promptTokens,
            long completionTokens,
            long costMicros,
            Double multiplier) {}

    public record ClientUsage(String clientFeature, long requests, long failedRequests, long costMicros) {}

    public record DailyUsage(String date, long requests, long costMicros) {}

    public record FailedUsage(long failed, long charged, long released, long chargedMicros) {}
}
