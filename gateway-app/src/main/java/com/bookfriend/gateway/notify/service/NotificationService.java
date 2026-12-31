package com.bookfriend.gateway.notify.service;

import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.config.NotifyProperties;
import com.bookfriend.gateway.notify.mapper.NotificationMapper;
import com.bookfriend.gateway.query.mapper.ReaderStatsMapper;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Site-inbox notifications: payment success (idempotent per order) and low-balance warnings
 * (deduplicated once per user per business day, {@code Asia/Shanghai} by default). No email/SMS
 * channel by product decision.
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    public static final String KIND_PAYMENT_OK = "PAYMENT_OK";
    public static final String KIND_LOW_BALANCE = "LOW_BALANCE";
    public static final String KIND_QUOTA_WARN = "QUOTA_WARN";
    public static final String KIND_RENEWAL_UPCOMING = "RENEWAL_UPCOMING";
    public static final String KIND_RENEWAL_FAILED = "RENEWAL_FAILED";
    public static final String KIND_SUBSCRIPTION_EXPIRED = "SUBSCRIPTION_EXPIRED";
    public static final String KIND_RENEWAL_AFTER_CANCEL = "RENEWAL_AFTER_CANCEL";
    public static final String KIND_TICKET_REPLY = "TICKET_REPLY";
    public static final String KIND_TICKET_RESOLVED = "TICKET_RESOLVED";
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    private final NotificationMapper notificationMapper;
    private final WalletMapper walletMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final PlanMapper planMapper;
    private final ReaderStatsMapper statsMapper;
    private final NotifyProperties properties;
    private final GatewayMetrics metrics;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public NotificationService(
            NotificationMapper notificationMapper,
            WalletMapper walletMapper,
            SubscriptionMapper subscriptionMapper,
            PlanMapper planMapper,
            ReaderStatsMapper statsMapper,
            NotifyProperties properties,
            GatewayMetrics metrics,
            BusinessCalendar calendar,
            Clock clock) {
        this.notificationMapper = notificationMapper;
        this.walletMapper = walletMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.planMapper = planMapper;
        this.statsMapper = statsMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.calendar = calendar;
        this.clock = clock;
    }

    /** Creates the PAYMENT_OK inbox message once per paid order, then checks low balance. */
    public void paymentSucceeded(String orderNo, long userId, long amountFen, long includedMicros, String productCode) {
        String title = "额度已到账";
        String body = String.format(
                Locale.ROOT,
                "订单 %s 已支付 ¥%d.%02d，额度 %.2f 元已到账。",
                orderNo,
                amountFen / 100,
                amountFen % 100,
                includedMicros / 1_000_000.0);
        insert(KIND_PAYMENT_OK, userId, title, body, "payment_ok:" + orderNo);
        maybeLowBalance(userId);
    }

    /**
     * Emits one LOW_BALANCE notification per user per business day when total available credit
     * ({@code sub + pack balance - held}) is below the configured threshold.
     */
    public void maybeLowBalance(long userId) {
        WalletRow wallet = walletMapper.selectByUserId(userId);
        if (wallet == null) {
            return;
        }
        long available = wallet.getSubBalanceMicros().amount()
                - wallet.getSubHeldMicros().amount()
                + wallet.getPackBalanceMicros().amount()
                - wallet.getPackHeldMicros().amount();
        if (available >= properties.getLowBalanceMicros()) {
            return;
        }
        LocalDate today = calendar.bizDate(clock.instant());
        String title = "余额不足提醒";
        String body = String.format(
                Locale.ROOT,
                "云端可用额度已低于 ¥%.2f（当前可用 %.2f 元），请及时充值额度包以免影响使用。",
                properties.getLowBalanceMicros() / 1_000_000.0,
                available / 1_000_000.0);
        insert(KIND_LOW_BALANCE, userId, title, body, "low_balance:" + userId + ":" + today);
    }

    /** Reminds the reader that the signed auto-renew subscription will be charged soon. */
    public boolean renewalUpcoming(
            long subscriptionId,
            long userId,
            String planName,
            long priceCents,
            Instant periodStart,
            Instant periodEnd) {
        long periodKey = periodStart.getEpochSecond();
        String title = "套餐即将自动续费";
        String body = String.format(
                Locale.ROOT,
                "%s 将于 %s 到期，将自动扣款 ¥%d.%02d 续期；如不需要，可在到期前取消自动续费。",
                planName,
                format(periodEnd),
                priceCents / 100,
                priceCents % 100);
        return insert(KIND_RENEWAL_UPCOMING, userId, title, body, "renew_upcoming:" + subscriptionId + ":" + periodKey);
    }

    /** Notifies that an auto-debit renewal attempt failed while the grace window is still open. */
    public boolean renewalFailed(
            long subscriptionId,
            long userId,
            String planName,
            long priceCents,
            Instant periodStart,
            int failures,
            String reason,
            Instant graceUntil) {
        long periodKey = periodStart.getEpochSecond();
        String title = "自动续费扣款失败（第 " + failures + " 次）";
        String body = String.format(
                Locale.ROOT,
                "%s 自动续费扣款 ¥%d.%02d 未成功（%s）。宽限期至 %s，系统会继续重试；也可手动续订。",
                planName,
                priceCents / 100,
                priceCents % 100,
                reason == null ? "渠道未返回成功" : reason,
                format(graceUntil));
        return insert(
                KIND_RENEWAL_FAILED,
                userId,
                title,
                body,
                "renew_failed:" + subscriptionId + ":" + periodKey + ":" + failures);
    }

    /** Notifies that a subscription reached its period end without auto-renew and entered grace. */
    public boolean renewalGraceEntered(
            long subscriptionId, long userId, String planName, Instant periodStart, Instant graceUntil) {
        long periodKey = periodStart.getEpochSecond();
        String title = "套餐已到期，宽限期内可手动续订";
        String body = String.format(
                Locale.ROOT, "%s 已到期，宽限期至 %s；期间继续可用。续订后将开启新一期，宽限期结束仍未续订将暂停套餐权益。", planName, format(graceUntil));
        return insert(KIND_RENEWAL_FAILED, userId, title, body, "renew_grace:" + subscriptionId + ":" + periodKey);
    }

    /** Notifies that the grace window ended and the subscription expired (balance cleared). */
    public boolean subscriptionExpired(
            long subscriptionId, long userId, String planName, Instant periodStart, Instant now) {
        long periodKey = periodStart.getEpochSecond();
        String title = "套餐已过期";
        String body = String.format(Locale.ROOT, "%s 已过期（%s），未使用的订阅额度已清零。续订即可恢复套餐限流与模型白名单。", planName, format(now));
        return insert(
                KIND_SUBSCRIPTION_EXPIRED, userId, title, body, "sub_expired:" + subscriptionId + ":" + periodKey);
    }

    /**
     * Notifies that a renewal payment completed after the reader had already cancelled auto-renew.
     * Explicit by design: the payment is never silent, and ops handles any unused-period refund.
     */
    public boolean renewedAfterCancel(
            long subscriptionId, long userId, String planName, String orderNo, Instant periodEnd) {
        String title = "取消自动续费后仍完成了一次续费扣款";
        String body = String.format(
                Locale.ROOT,
                "%s 在你申请取消自动续费后仍完成了一次续费（订单 %s），新周期至 %s。如不需要这次续期，请携带订单号联系运营按未使用周期申请退款。",
                planName,
                orderNo,
                format(periodEnd));
        return insert(
                KIND_RENEWAL_AFTER_CANCEL, userId, title, body, "renew_after_cancel:" + subscriptionId + ":" + orderNo);
    }

    private String format(Instant instant) {
        return DATE_TIME.format(ZonedDateTime.ofInstant(instant, calendar.zone()));
    }

    /**
     * Emits one {@code QUOTA_WARN} per subscription period once the used part of the included
     * subscription credits reaches 80%.
     */
    public boolean maybeQuotaWarn(long userId) {
        SubscriptionRow subscription = subscriptionMapper.selectActiveByUserId(userId);
        if (subscription == null) {
            return false;
        }
        PlanRow plan = planMapper.selectById(subscription.getPlanId());
        if (plan == null || plan.getIncludedMicros() <= 0) {
            return false;
        }
        long used = statsMapper.sumConsumption(
                userId,
                Bucket.SUBSCRIPTION.accountType(),
                subscription.getPeriodStart(),
                clock.instant().plusSeconds(1));
        long included = plan.getIncludedMicros();
        if (used * 100 < included * 80) {
            return false;
        }
        String title = "本期套餐额度已用 80%";
        String body = String.format(
                Locale.ROOT,
                "%s 本期额度已使用 %d%%（已用 %.2f 元 / 共 %.2f 元），剩余 %.2f 元。可购买额度包或等待 %s 重置。",
                plan.getName(),
                Math.min(100, used * 100 / included),
                used / 1_000_000.0,
                included / 1_000_000.0,
                Math.max(0, included - used) / 1_000_000.0,
                format(subscription.getPeriodEnd()));
        return insert(
                KIND_QUOTA_WARN,
                userId,
                title,
                body,
                "quota_warn:" + subscription.getId() + ":"
                        + subscription.getPeriodStart().getEpochSecond());
    }

    /** Tells the reader that ops answered their dispute ticket (one notice per ops message). */
    public boolean ticketReplied(
            long ticketId, long userId, String ticketNo, String subject, long messageId, String excerpt) {
        String title = "工单有新回复：" + ticketNo;
        String body = String.format(Locale.ROOT, "%s 的运营回复：%s", subject, excerpt);
        return insert(KIND_TICKET_REPLY, userId, title, body, "ticket_reply:" + ticketId + ":" + messageId);
    }

    /** Tells the reader that ops resolved their dispute ticket, including the conclusion. */
    public boolean ticketResolved(
            long ticketId,
            long userId,
            String ticketNo,
            String subject,
            String resolutionLabel,
            String note,
            Instant resolvedAt) {
        String title = "工单已解决：" + ticketNo;
        String body = String.format(Locale.ROOT, "%s · 处理结论：%s。说明：%s", subject, resolutionLabel, note);
        return insert(
                KIND_TICKET_RESOLVED,
                userId,
                title,
                body,
                "ticket_resolved:" + ticketId + ":" + resolvedAt.getEpochSecond());
    }

    private boolean insert(String kind, long userId, String title, String body, String dedupeKey) {
        Instant now = clock.instant();
        int inserted = notificationMapper.insertIgnore(userId, kind, title, truncate(body), dedupeKey, now);
        if (inserted == 1) {
            metrics.notificationCreated(kind);
            log.info(
                    "notification created",
                    StructuredArguments.kv("event", "notification_created"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("kind", kind),
                    StructuredArguments.kv("dedupeKey", dedupeKey));
            return true;
        }
        return false;
    }

    private static String truncate(String body) {
        return body.length() <= 1000 ? body : body.substring(0, 1000);
    }
}
