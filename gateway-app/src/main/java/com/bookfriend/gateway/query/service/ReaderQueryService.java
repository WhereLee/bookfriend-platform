package com.bookfriend.gateway.query.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.LedgerEntryQuery;
import com.bookfriend.gateway.port.NotificationInbox;
import com.bookfriend.gateway.port.ReaderUsageQuery;
import com.bookfriend.gateway.port.WalletEvidenceQuery;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Reader-scoped read models: wallet snapshot, ledger/usage keyset pages, notification inbox and CSV.
 *
 * <p>Reads other domains only through ports ({@link WalletEvidenceQuery}, {@link LedgerEntryQuery},
 * {@link ReaderUsageQuery}, {@link NotificationInbox}); no mapper or persistence row crosses here.
 */
@Service
public class ReaderQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int CSV_LIMIT = 1000;

    private final WalletEvidenceQuery walletEvidenceQuery;
    private final LedgerEntryQuery ledgerEntryQuery;
    private final ReaderUsageQuery readerUsageQuery;
    private final NotificationInbox notificationInbox;
    private final Clock clock;

    public ReaderQueryService(
            WalletEvidenceQuery walletEvidenceQuery,
            LedgerEntryQuery ledgerEntryQuery,
            ReaderUsageQuery readerUsageQuery,
            NotificationInbox notificationInbox,
            Clock clock) {
        this.walletEvidenceQuery = walletEvidenceQuery;
        this.ledgerEntryQuery = ledgerEntryQuery;
        this.readerUsageQuery = readerUsageQuery;
        this.notificationInbox = notificationInbox;
        this.clock = clock;
    }

    public WalletView wallet(long userId) {
        WalletEvidenceQuery.WalletSnapshot wallet = walletEvidenceQuery.find(userId);
        if (wallet == null) {
            // SUP-31: a reader without a wallet (never bought / never granted) sees an all-zero
            // wallet instead of a 404, so /api/wallet and /api/usage/summary agree on the state.
            return new WalletView(userId, 0L, 0L, 0L, 0L, 0L, 0L, 0L, null);
        }
        long subBalance = wallet.subBalanceMicros();
        long subHeld = wallet.subHeldMicros();
        long packBalance = wallet.packBalanceMicros();
        long packHeld = wallet.packHeldMicros();
        return new WalletView(
                userId,
                subBalance,
                subHeld,
                subBalance - subHeld,
                packBalance,
                packHeld,
                packBalance - packHeld,
                subBalance - subHeld + packBalance - packHeld,
                wallet.updatedAt());
    }

    public LedgerPage ledger(long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        LedgerEntryQuery.Page page = ledgerEntryQuery.pageForUser(userId, beforeId, size);
        List<LedgerItem> items =
                page.items().stream().map(ReaderQueryService::toLedgerItem).toList();
        return new LedgerPage(items, page.nextBeforeId());
    }

    public String ledgerCsv(long userId) {
        StringBuilder csv = new StringBuilder();
        csv.append("id,entry_group,account_type,entry_type,amount_micros,request_id,refund_no,note,created_at\n");
        for (LedgerEntryQuery.Entry row : ledgerEntryQuery.recentForUser(userId, CSV_LIMIT)) {
            csv.append(row.id())
                    .append(',')
                    .append(csvField(row.entryGroup()))
                    .append(',')
                    .append(csvField(row.accountType()))
                    .append(',')
                    .append(csvField(row.entryType()))
                    .append(',')
                    .append(row.amountMicros())
                    .append(',')
                    .append(csvField(row.requestId()))
                    .append(',')
                    .append(csvField(row.refundNo()))
                    .append(',')
                    .append(csvField(row.note()))
                    .append(',')
                    .append(row.createdAt())
                    .append('\n');
        }
        return csv.toString();
    }

    public UsagePage usage(long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        ReaderUsageQuery.Page page = readerUsageQuery.pageForUser(userId, beforeId, size);
        List<UsageItem> items =
                page.items().stream().map(ReaderQueryService::toUsageItem).toList();
        return new UsagePage(items, page.nextBeforeId());
    }

    public UsageDetailView usageDetail(long userId, String requestId) {
        ReaderUsageQuery.RequestDetail row = readerUsageQuery.detailForUser(userId, requestId);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "用量记录不存在");
        }
        return new UsageDetailView(
                row.id(),
                row.requestId(),
                row.model(),
                row.stream(),
                row.status(),
                row.settleStatus(),
                row.promptTokens(),
                row.completionTokens(),
                row.costMicros(),
                row.usageSource(),
                row.errorCode(),
                row.ttftMs(),
                row.totalMs(),
                row.createdAt(),
                row.finishedAt(),
                row.holdMicros(),
                row.priceRuleId(),
                row.inputUnitPrice(),
                row.outputUnitPrice());
    }

    public String usageCsv(long userId) {
        StringBuilder csv = new StringBuilder();
        csv.append("request_id,model,stream,status,settle_status,prompt_tokens,completion_tokens,cost_micros,"
                + "usage_source,error_code,ttft_ms,total_ms,created_at,finished_at\n");
        for (ReaderUsageQuery.RequestDetail row : readerUsageQuery.recentForUser(userId, CSV_LIMIT)) {
            csv.append(csvField(row.requestId()))
                    .append(',')
                    .append(csvField(row.model()))
                    .append(',')
                    .append(row.stream())
                    .append(',')
                    .append(csvField(row.status()))
                    .append(',')
                    .append(csvField(row.settleStatus()))
                    .append(',')
                    .append(nullable(row.promptTokens()))
                    .append(',')
                    .append(nullable(row.completionTokens()))
                    .append(',')
                    .append(nullable(row.costMicros()))
                    .append(',')
                    .append(csvField(row.usageSource()))
                    .append(',')
                    .append(csvField(row.errorCode()))
                    .append(',')
                    .append(nullable(row.ttftMs()))
                    .append(',')
                    .append(nullable(row.totalMs()))
                    .append(',')
                    .append(row.createdAt())
                    .append(',')
                    .append(row.finishedAt())
                    .append('\n');
        }
        return csv.toString();
    }

    public NotificationPage notifications(long userId, Long beforeId, Integer limit, boolean unreadOnly) {
        int size = normalizeLimit(limit);
        NotificationInbox.Page page = notificationInbox.page(userId, beforeId, unreadOnly, size);
        List<NotificationItem> items = page.items().stream()
                .map(ReaderQueryService::toNotificationItem)
                .toList();
        return new NotificationPage(items, page.unreadCount(), page.nextBeforeId());
    }

    public void markRead(long userId, long notificationId) {
        if (!notificationInbox.markRead(userId, notificationId, clock.instant())) {
            throw new ApiException(ErrorCode.NOT_FOUND, "通知不存在");
        }
    }

    public int markAllRead(long userId) {
        return notificationInbox.markAllRead(userId, clock.instant());
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "limit 必须在 1 到 " + MAX_LIMIT + " 之间");
        }
        return limit;
    }

    private static LedgerItem toLedgerItem(LedgerEntryQuery.Entry row) {
        return new LedgerItem(
                row.id(),
                row.entryGroup(),
                row.accountType(),
                row.entryType(),
                row.amountMicros(),
                row.requestId(),
                row.refundNo(),
                row.note(),
                row.createdAt());
    }

    private static UsageItem toUsageItem(ReaderUsageQuery.RequestDetail row) {
        return new UsageItem(
                row.id(),
                row.requestId(),
                row.model(),
                row.stream(),
                row.status(),
                row.settleStatus(),
                row.promptTokens(),
                row.completionTokens(),
                row.costMicros(),
                row.usageSource(),
                row.errorCode(),
                row.ttftMs(),
                row.totalMs(),
                row.createdAt(),
                row.finishedAt());
    }

    private static NotificationItem toNotificationItem(NotificationInbox.NotificationItem row) {
        return new NotificationItem(
                row.id(), row.kind(), row.title(), row.body(), row.read(), row.createdAt(), row.readAt());
    }

    /**
     * SUP-29: spreadsheet formula injection guard. Cells starting with {@code = + - @ tab CR} are
     * neutralised with a leading apostrophe before standard RFC 4180 quoting, so a reader-supplied
     * refund reason like {@code =1+1} is exported as text and never evaluated by Excel/Sheets.
     */
    private static String csvField(String value) {
        if (value == null) {
            return "";
        }
        if (!value.isEmpty() && "=+-@\t\r".indexOf(value.charAt(0)) >= 0) {
            value = "'" + value;
        }
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0 && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    private static String nullable(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** Wallet snapshot (two buckets, held and available amounts in micros). */
    public record WalletView(
            long userId,
            long subBalanceMicros,
            long subHeldMicros,
            long subAvailableMicros,
            long packBalanceMicros,
            long packHeldMicros,
            long packAvailableMicros,
            long totalAvailableMicros,
            Instant updatedAt) {}

    public record LedgerItem(
            long id,
            String entryGroup,
            String accountType,
            String entryType,
            long amountMicros,
            String requestId,
            String refundNo,
            String note,
            Instant createdAt) {}

    public record LedgerPage(List<LedgerItem> items, Long nextBeforeId) {}

    public record UsageItem(
            long id,
            String requestId,
            String model,
            boolean stream,
            String status,
            String settleStatus,
            Integer promptTokens,
            Integer completionTokens,
            Long costMicros,
            String usageSource,
            String errorCode,
            Integer ttftMs,
            Integer totalMs,
            Instant createdAt,
            Instant finishedAt) {}

    public record UsagePage(List<UsageItem> items, Long nextBeforeId) {}

    public record UsageDetailView(
            long id,
            String requestId,
            String model,
            boolean stream,
            String status,
            String settleStatus,
            Integer promptTokens,
            Integer completionTokens,
            Long costMicros,
            String usageSource,
            String errorCode,
            Integer ttftMs,
            Integer totalMs,
            Instant createdAt,
            Instant finishedAt,
            Long holdMicros,
            Long priceRuleId,
            Long inputUnitPriceMicrosPerMillion,
            Long outputUnitPriceMicrosPerMillion) {

        public boolean estimated() {
            return "ESTIMATED".equals(usageSource);
        }
    }

    public record NotificationItem(
            long id, String kind, String title, String body, boolean read, Instant createdAt, Instant readAt) {}

    public record NotificationPage(List<NotificationItem> items, int unreadCount, Long nextBeforeId) {}
}
