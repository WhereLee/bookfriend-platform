package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.admin.mapper.OpsQueryMapper;
import com.bookfriend.gateway.admin.model.AdminRequestRow;
import com.bookfriend.gateway.admin.model.AdminUserRow;
import com.bookfriend.gateway.admin.model.KindCountRow;
import com.bookfriend.gateway.aop.AuditMapper;
import com.bookfriend.gateway.aop.model.AuditLogRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.gateway.upstream.ChannelGuard;
import com.bookfriend.gateway.gateway.upstream.mapper.UpstreamChannelMapper;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Read-only ops queries: overview aggregates, orders, refunds, users, audit logs, requests. */
@Service
public class OpsQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final OpsQueryMapper opsQueryMapper;
    private final PaymentOrderMapper paymentOrderMapper;
    private final RefundOrderMapper refundOrderMapper;
    private final AuditMapper auditMapper;
    private final UpstreamChannelMapper channelMapper;
    private final ChannelGuard channelGuard;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public OpsQueryService(
            OpsQueryMapper opsQueryMapper,
            PaymentOrderMapper paymentOrderMapper,
            RefundOrderMapper refundOrderMapper,
            AuditMapper auditMapper,
            UpstreamChannelMapper channelMapper,
            ChannelGuard channelGuard,
            BusinessCalendar calendar,
            Clock clock) {
        this.opsQueryMapper = opsQueryMapper;
        this.paymentOrderMapper = paymentOrderMapper;
        this.refundOrderMapper = refundOrderMapper;
        this.auditMapper = auditMapper;
        this.channelMapper = channelMapper;
        this.channelGuard = channelGuard;
        this.calendar = calendar;
        this.clock = clock;
    }

    public OverviewView overview() {
        Instant now = clock.instant();
        LocalDate bizDate = calendar.bizDate(now);
        Instant from = calendar.startOfDay(bizDate);
        Instant to = calendar.endOfDay(bizDate);
        long grossPaidFen = opsQueryMapper.sumPaidFen();
        long refundedFen = opsQueryMapper.sumRefundedFen();
        Map<String, Long> openReconByKind = new LinkedHashMap<>();
        openReconByKind.put("USAGE", 0L);
        openReconByKind.put("LEDGER", 0L);
        openReconByKind.put("PAYMENT", 0L);
        for (KindCountRow row : opsQueryMapper.countOpenReconByKind()) {
            openReconByKind.put(row.getKind(), row.getCount());
        }
        List<ChannelHealth> channels = new ArrayList<>();
        for (UpstreamChannelRow row : channelMapper.selectAll()) {
            channels.add(new ChannelHealth(
                    row.getId(),
                    row.getProvider(),
                    row.getBaseUrl(),
                    row.getStatus(),
                    row.getWeight(),
                    row.getMaxConcurrency(),
                    channelGuard.breakerState(row.getId())));
        }
        return new OverviewView(
                bizDate.toString(),
                opsQueryMapper.countUsers(),
                opsQueryMapper.countActiveSubscriptions(),
                grossPaidFen,
                refundedFen,
                grossPaidFen - refundedFen,
                opsQueryMapper.sumConsumptionMicros(from, to),
                opsQueryMapper.countRequestsBetween(from, to),
                opsQueryMapper.countErrorRequestsBetween(from, to),
                openReconByKind,
                opsQueryMapper.countOutboxByStatus("PENDING"),
                opsQueryMapper.countOutboxByStatus("FAILED"),
                channels);
    }

    public Page<OrderAdminView> orders(String status, Long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<PaymentOrderRow> rows = paymentOrderMapper.selectForOps(blankToNull(status), userId, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<PaymentOrderRow> page = hasMore ? rows.subList(0, size) : rows;
        List<OrderAdminView> items =
                page.stream().map(OpsQueryService::orderView).toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page<>(items, next);
    }

    public Page<RefundAdminView> refunds(String orderNo, String status, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<RefundOrderRow> rows =
                refundOrderMapper.selectForOps(blankToNull(orderNo), blankToNull(status), beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<RefundOrderRow> page = hasMore ? rows.subList(0, size) : rows;
        List<RefundAdminView> items =
                page.stream().map(OpsQueryService::refundView).toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page<>(items, next);
    }

    public Page<AdminUserRow> users(String query, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<AdminUserRow> rows = opsQueryMapper.selectUsers(blankToNull(query), beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<AdminUserRow> page = hasMore ? rows.subList(0, size) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page<>(page, next);
    }

    public Page<AuditLogView> auditLogs(
            String actorId, String action, String targetType, String targetId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<AuditLogRow> rows = auditMapper.selectPage(
                blankToNull(actorId),
                blankToNull(action),
                blankToNull(targetType),
                blankToNull(targetId),
                beforeId,
                size + 1);
        boolean hasMore = rows.size() > size;
        List<AuditLogRow> page = hasMore ? rows.subList(0, size) : rows;
        List<AuditLogView> items = page.stream()
                .map(row -> new AuditLogView(
                        row.getId(),
                        row.getActorType(),
                        row.getActorId(),
                        row.getAction(),
                        row.getTargetType(),
                        row.getTargetId(),
                        row.getBeforeJson(),
                        row.getAfterJson(),
                        row.getTraceId(),
                        row.getCreatedAt()))
                .toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page<>(items, next);
    }

    public Page<RequestAdminView> requests(Long userId, String status, String model, Long beforeId, Integer limit) {
        return requests(userId, status, model, null, beforeId, limit);
    }

    /**
     * Ops request lookup; {@code requestId} is the exact number a reader reads from their usage
     * detail and quotes when disputing a charge, so ops can locate the single request directly.
     */
    public Page<RequestAdminView> requests(
            Long userId, String status, String model, String requestId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<AdminRequestRow> rows = opsQueryMapper.selectRequests(
                userId, blankToNull(status), blankToNull(model), blankToNull(requestId), beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<AdminRequestRow> page = hasMore ? rows.subList(0, size) : rows;
        List<RequestAdminView> items = page.stream()
                .map(row -> new RequestAdminView(
                        row.getId(),
                        row.getRequestId(),
                        row.getUserId(),
                        row.getModel(),
                        row.isStream(),
                        row.getStatus(),
                        row.getSettleStatus(),
                        row.getPromptTokens(),
                        row.getCompletionTokens(),
                        row.getCostMicros(),
                        row.getUsageSource(),
                        row.getErrorCode(),
                        row.getCreatedAt(),
                        row.getFinishedAt()))
                .toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page<>(items, next);
    }

    private static OrderAdminView orderView(PaymentOrderRow row) {
        return new OrderAdminView(
                row.getId(),
                row.getOrderNo(),
                row.getUserId(),
                row.getProductType(),
                row.getProductCode(),
                row.getAmountFen(),
                row.getIncludedMicros(),
                row.getStatus(),
                row.getChannel(),
                row.getChannelTradeNo(),
                row.getPayUrl(),
                row.getPaidAt(),
                row.getClosedAt(),
                row.getCreatedAt());
    }

    private static RefundAdminView refundView(RefundOrderRow row) {
        return new RefundAdminView(
                row.getId(),
                row.getRefundNo(),
                row.getOrderNo(),
                row.getUserId(),
                row.getAmountFen(),
                row.getReason(),
                row.getStatus(),
                row.getChannelRefundNo(),
                row.getFailReason(),
                row.getCreatedAt(),
                row.getFinishedAt());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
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

    public record Page<T>(List<T> items, Long nextBeforeId) {}

    public record ChannelHealth(
            Long id,
            String provider,
            String baseUrl,
            String status,
            int weight,
            int maxConcurrency,
            String circuitState) {}

    public record OverviewView(
            String bizDate,
            long usersTotal,
            long activeSubscriptions,
            long grossPaidFen,
            long refundedFen,
            long netRevenueFen,
            long consumptionMicrosToday,
            long requestsToday,
            long errorRequestsToday,
            Map<String, Long> openReconByKind,
            long outboxPending,
            long outboxFailed,
            List<ChannelHealth> channels) {}

    public record OrderAdminView(
            Long id,
            String orderNo,
            long userId,
            String productType,
            String productCode,
            long amountFen,
            long includedMicros,
            String status,
            String channel,
            String channelTradeNo,
            String payUrl,
            Instant paidAt,
            Instant closedAt,
            Instant createdAt) {}

    public record RefundAdminView(
            Long id,
            String refundNo,
            String orderNo,
            long userId,
            long amountFen,
            String reason,
            String status,
            String channelRefundNo,
            String failReason,
            Instant createdAt,
            Instant finishedAt) {}

    public record AuditLogView(
            Long id,
            String actorType,
            String actorId,
            String action,
            String targetType,
            String targetId,
            String beforeJson,
            String afterJson,
            String traceId,
            Instant createdAt) {}

    public record RequestAdminView(
            Long id,
            String requestId,
            long userId,
            String model,
            boolean stream,
            String status,
            String settleStatus,
            Integer promptTokens,
            Integer completionTokens,
            Long costMicros,
            String usageSource,
            String errorCode,
            Instant createdAt,
            Instant finishedAt) {}
}
