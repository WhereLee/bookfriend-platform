package com.bookfriend.gateway.query.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.gateway.model.ChatRequestViewRow;
import com.bookfriend.gateway.notify.mapper.NotificationMapper;
import com.bookfriend.gateway.notify.model.NotificationRow;
import com.bookfriend.gateway.wallet.mapper.LedgerMapper;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.LedgerEntryViewRow;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/** Reader-scoped read models: wallet snapshot, ledger/usage keyset pages, notification inbox and CSV. */
@Service
public class ReaderQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int CSV_LIMIT = 1000;

    private final WalletMapper walletMapper;
    private final LedgerMapper ledgerMapper;
    private final ChatRequestMapper chatRequestMapper;
    private final NotificationMapper notificationMapper;
    private final Clock clock;

    public ReaderQueryService(
            WalletMapper walletMapper,
            LedgerMapper ledgerMapper,
            ChatRequestMapper chatRequestMapper,
            NotificationMapper notificationMapper,
            Clock clock) {
        this.walletMapper = walletMapper;
        this.ledgerMapper = ledgerMapper;
        this.chatRequestMapper = chatRequestMapper;
        this.notificationMapper = notificationMapper;
        this.clock = clock;
    }

    public WalletView wallet(long userId) {
        WalletRow wallet = walletMapper.selectByUserId(userId);
        if (wallet == null) {
            // SUP-31: a reader without a wallet (never bought / never granted) sees an all-zero
            // wallet instead of a 404, so /api/wallet and /api/usage/summary agree on the state.
            return new WalletView(userId, 0L, 0L, 0L, 0L, 0L, 0L, 0L, null);
        }
        long subBalance = wallet.getSubBalanceMicros().amount();
        long subHeld = wallet.getSubHeldMicros().amount();
        long packBalance = wallet.getPackBalanceMicros().amount();
        long packHeld = wallet.getPackHeldMicros().amount();
        return new WalletView(
                userId,
                subBalance,
                subHeld,
                subBalance - subHeld,
                packBalance,
                packHeld,
                packBalance - packHeld,
                subBalance - subHeld + packBalance - packHeld,
                wallet.getUpdatedAt());
    }

    public LedgerPage ledger(long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<LedgerEntryViewRow> rows = ledgerMapper.selectByUser(userId, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<LedgerEntryViewRow> page = hasMore ? rows.subList(0, size) : rows;
        List<LedgerItem> items =
                page.stream().map(ReaderQueryService::toLedgerItem).toList();
        Long nextBeforeId = hasMore ? items.get(items.size() - 1).id() : null;
        return new LedgerPage(items, nextBeforeId);
    }

    public String ledgerCsv(long userId) {
        StringBuilder csv = new StringBuilder();
        csv.append("id,entry_group,account_type,entry_type,amount_micros,request_id,refund_no,note,created_at\n");
        for (LedgerEntryViewRow row : ledgerMapper.selectByUser(userId, null, CSV_LIMIT)) {
            csv.append(row.getId())
                    .append(',')
                    .append(csvField(row.getEntryGroup()))
                    .append(',')
                    .append(csvField(row.getAccountType()))
                    .append(',')
                    .append(csvField(row.getEntryType()))
                    .append(',')
                    .append(row.getAmountMicros())
                    .append(',')
                    .append(csvField(row.getRequestId()))
                    .append(',')
                    .append(csvField(row.getRefundNo()))
                    .append(',')
                    .append(csvField(row.getNote()))
                    .append(',')
                    .append(row.getCreatedAt())
                    .append('\n');
        }
        return csv.toString();
    }

    public UsagePage usage(long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<ChatRequestViewRow> rows = chatRequestMapper.selectByUser(userId, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<ChatRequestViewRow> page = hasMore ? rows.subList(0, size) : rows;
        List<UsageItem> items =
                page.stream().map(ReaderQueryService::toUsageItem).toList();
        Long nextBeforeId = hasMore ? items.get(items.size() - 1).id() : null;
        return new UsagePage(items, nextBeforeId);
    }

    public UsageDetailView usageDetail(long userId, String requestId) {
        ChatRequestViewRow row = chatRequestMapper.selectDetailByRequestId(userId, requestId);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "用量记录不存在");
        }
        return new UsageDetailView(
                row.getId(),
                row.getRequestId(),
                row.getModel(),
                row.isStream(),
                row.getStatus(),
                row.getSettleStatus(),
                row.getPromptTokens(),
                row.getCompletionTokens(),
                row.getCostMicros(),
                row.getUsageSource(),
                row.getErrorCode(),
                row.getTtftMs(),
                row.getTotalMs(),
                row.getCreatedAt(),
                row.getFinishedAt(),
                row.getHoldMicros(),
                row.getPriceRuleId(),
                row.getInputUnitPrice(),
                row.getOutputUnitPrice());
    }

    public String usageCsv(long userId) {
        StringBuilder csv = new StringBuilder();
        csv.append("request_id,model,stream,status,settle_status,prompt_tokens,completion_tokens,cost_micros,"
                + "usage_source,error_code,ttft_ms,total_ms,created_at,finished_at\n");
        for (ChatRequestViewRow row : chatRequestMapper.selectByUser(userId, null, CSV_LIMIT)) {
            csv.append(csvField(row.getRequestId()))
                    .append(',')
                    .append(csvField(row.getModel()))
                    .append(',')
                    .append(row.isStream())
                    .append(',')
                    .append(csvField(row.getStatus()))
                    .append(',')
                    .append(csvField(row.getSettleStatus()))
                    .append(',')
                    .append(nullable(row.getPromptTokens()))
                    .append(',')
                    .append(nullable(row.getCompletionTokens()))
                    .append(',')
                    .append(nullable(row.getCostMicros()))
                    .append(',')
                    .append(csvField(row.getUsageSource()))
                    .append(',')
                    .append(csvField(row.getErrorCode()))
                    .append(',')
                    .append(nullable(row.getTtftMs()))
                    .append(',')
                    .append(nullable(row.getTotalMs()))
                    .append(',')
                    .append(row.getCreatedAt())
                    .append(',')
                    .append(row.getFinishedAt())
                    .append('\n');
        }
        return csv.toString();
    }

    public NotificationPage notifications(long userId, Long beforeId, Integer limit, boolean unreadOnly) {
        int size = normalizeLimit(limit);
        List<NotificationRow> rows = notificationMapper.selectByUser(userId, beforeId, unreadOnly, size + 1);
        boolean hasMore = rows.size() > size;
        List<NotificationRow> page = hasMore ? rows.subList(0, size) : rows;
        List<NotificationItem> items =
                page.stream().map(ReaderQueryService::toNotificationItem).toList();
        Long nextBeforeId = hasMore ? items.get(items.size() - 1).id() : null;
        return new NotificationPage(items, notificationMapper.countUnread(userId), nextBeforeId);
    }

    public void markRead(long userId, long notificationId) {
        NotificationRow owned = notificationMapper.selectOwned(userId, notificationId);
        if (owned == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "通知不存在");
        }
        notificationMapper.markRead(userId, notificationId, clock.instant());
    }

    public int markAllRead(long userId) {
        return notificationMapper.markAllRead(userId, clock.instant());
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

    private static LedgerItem toLedgerItem(LedgerEntryViewRow row) {
        return new LedgerItem(
                row.getId(),
                row.getEntryGroup(),
                row.getAccountType(),
                row.getEntryType(),
                row.getAmountMicros(),
                row.getRequestId(),
                row.getRefundNo(),
                row.getNote(),
                row.getCreatedAt());
    }

    private static UsageItem toUsageItem(ChatRequestViewRow row) {
        return new UsageItem(
                row.getId(),
                row.getRequestId(),
                row.getModel(),
                row.isStream(),
                row.getStatus(),
                row.getSettleStatus(),
                row.getPromptTokens(),
                row.getCompletionTokens(),
                row.getCostMicros(),
                row.getUsageSource(),
                row.getErrorCode(),
                row.getTtftMs(),
                row.getTotalMs(),
                row.getCreatedAt(),
                row.getFinishedAt());
    }

    private static NotificationItem toNotificationItem(NotificationRow row) {
        return new NotificationItem(
                row.getId(),
                row.getKind(),
                row.getTitle(),
                row.getBody(),
                row.getReadAt() != null,
                row.getCreatedAt(),
                row.getReadAt());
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

    private static String csv(String header, List<String> rows) {
        StringBuilder builder = new StringBuilder(header).append('\n');
        for (String row : rows) {
            builder.append(row).append('\n');
        }
        return builder.toString();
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
