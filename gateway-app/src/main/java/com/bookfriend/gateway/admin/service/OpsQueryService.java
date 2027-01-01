package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.admin.mapper.OpsQueryMapper;
import com.bookfriend.gateway.admin.model.AdminRequestRow;
import com.bookfriend.gateway.admin.model.AdminUserRow;
import com.bookfriend.gateway.admin.model.KindCountRow;
import com.bookfriend.gateway.aop.service.AuditQueryService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.gateway.upstream.OpsChannelService;
import com.bookfriend.gateway.payment.service.PaymentOpsQueryService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Read-only ops queries: overview aggregates, orders, refunds, users, audit logs, requests.
 *
 * <p>This class is an application-level read composer: orders/refunds, audit logs and channel health
 * are delegated to the owning domains ({@link PaymentOpsQueryService}, {@link AuditQueryService},
 * {@link OpsChannelService}); only the admin-owned cross-domain read model ({@link OpsQueryMapper})
 * stays here.
 */
@Service
public class OpsQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final OpsQueryMapper opsQueryMapper;
    private final PaymentOpsQueryService paymentOpsQueryService;
    private final AuditQueryService auditQueryService;
    private final OpsChannelService opsChannelService;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public OpsQueryService(
            OpsQueryMapper opsQueryMapper,
            PaymentOpsQueryService paymentOpsQueryService,
            AuditQueryService auditQueryService,
            OpsChannelService opsChannelService,
            BusinessCalendar calendar,
            Clock clock) {
        this.opsQueryMapper = opsQueryMapper;
        this.paymentOpsQueryService = paymentOpsQueryService;
        this.auditQueryService = auditQueryService;
        this.opsChannelService = opsChannelService;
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
        for (OpsChannelService.ChannelHealthView row : opsChannelService.health()) {
            channels.add(new ChannelHealth(
                    row.id(),
                    row.provider(),
                    row.baseUrl(),
                    row.status(),
                    row.weight(),
                    row.maxConcurrency(),
                    row.circuitState()));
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
        PaymentOpsQueryService.Page<PaymentOpsQueryService.OrderAdminView> page =
                paymentOpsQueryService.orders(status, userId, beforeId, limit);
        List<OrderAdminView> items = page.items().stream()
                .map(row -> new OrderAdminView(
                        row.id(),
                        row.orderNo(),
                        row.userId(),
                        row.productType(),
                        row.productCode(),
                        row.amountFen(),
                        row.includedMicros(),
                        row.status(),
                        row.channel(),
                        row.channelTradeNo(),
                        row.payUrl(),
                        row.paidAt(),
                        row.closedAt(),
                        row.createdAt()))
                .toList();
        return new Page<>(items, page.nextBeforeId());
    }

    public Page<RefundAdminView> refunds(String orderNo, String status, Long beforeId, Integer limit) {
        PaymentOpsQueryService.Page<PaymentOpsQueryService.RefundAdminView> page =
                paymentOpsQueryService.refunds(orderNo, status, beforeId, limit);
        List<RefundAdminView> items = page.items().stream()
                .map(row -> new RefundAdminView(
                        row.id(),
                        row.refundNo(),
                        row.orderNo(),
                        row.userId(),
                        row.amountFen(),
                        row.reason(),
                        row.status(),
                        row.channelRefundNo(),
                        row.failReason(),
                        row.createdAt(),
                        row.finishedAt()))
                .toList();
        return new Page<>(items, page.nextBeforeId());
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
        AuditQueryService.Page<AuditQueryService.AuditLogView> page =
                auditQueryService.auditLogs(actorId, action, targetType, targetId, beforeId, limit);
        List<AuditLogView> items = page.items().stream()
                .map(row -> new AuditLogView(
                        row.id(),
                        row.actorType(),
                        row.actorId(),
                        row.action(),
                        row.targetType(),
                        row.targetId(),
                        row.beforeJson(),
                        row.afterJson(),
                        row.traceId(),
                        row.createdAt()))
                .toList();
        return new Page<>(items, page.nextBeforeId());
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
