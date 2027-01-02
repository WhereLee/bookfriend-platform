package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.aop.service.AuditQueryService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.config.MetadataCache;
import com.bookfriend.gateway.gateway.upstream.OpsChannelService;
import com.bookfriend.gateway.payment.service.PaymentOpsQueryService;
import com.bookfriend.gateway.port.ConsumptionQuery;
import com.bookfriend.gateway.port.OpsReconQuery;
import com.bookfriend.gateway.port.OpsRequestQuery;
import com.bookfriend.gateway.port.OpsSubscriptionQuery;
import com.bookfriend.gateway.port.OpsUserQuery;
import com.bookfriend.gateway.port.OutboxOpsPort;
import com.bookfriend.gateway.port.WalletEvidenceQuery;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Read-only ops queries: overview aggregates, orders, refunds, users, audit logs, requests.
 *
 * <p>This class is an application-level read composer with no SQL of its own: every domain owns its
 * rows behind a read port/service ({@link OpsUserQuery}, {@link OpsSubscriptionQuery},
 * {@link PaymentOpsQueryService}, {@link ConsumptionQuery}, {@link OpsRequestQuery},
 * {@link OpsReconQuery}, {@link OutboxOpsPort}, {@link AuditQueryService},
 * {@link OpsChannelService}) and admin only joins their views into ops DTOs.
 */
@Service
public class OpsQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_QUERY_CHARS = 64;
    private static final String OVERVIEW_CACHE_KEY = "ops:overview";
    /** OPS-16: request status whitelist (ADMITTED/STREAMING/terminal outcomes). */
    private static final Set<String> REQUEST_STATUSES =
            Set.of("ADMITTED", "STREAMING", "COMPLETED", "UPSTREAM_FAILED", "CLIENT_CANCELLED", "TIMEOUT");

    private final OpsUserQuery opsUserQuery;
    private final WalletEvidenceQuery walletEvidenceQuery;
    private final OpsSubscriptionQuery opsSubscriptionQuery;
    private final PaymentOpsQueryService paymentOpsQueryService;
    private final ConsumptionQuery consumptionQuery;
    private final OpsRequestQuery opsRequestQuery;
    private final OpsReconQuery opsReconQuery;
    private final OutboxOpsPort outboxOpsPort;
    private final AuditQueryService auditQueryService;
    private final OpsChannelService opsChannelService;
    private final BusinessCalendar calendar;
    private final MetadataCache metadataCache;
    private final Clock clock;

    public OpsQueryService(
            OpsUserQuery opsUserQuery,
            WalletEvidenceQuery walletEvidenceQuery,
            OpsSubscriptionQuery opsSubscriptionQuery,
            PaymentOpsQueryService paymentOpsQueryService,
            ConsumptionQuery consumptionQuery,
            OpsRequestQuery opsRequestQuery,
            OpsReconQuery opsReconQuery,
            OutboxOpsPort outboxOpsPort,
            AuditQueryService auditQueryService,
            OpsChannelService opsChannelService,
            BusinessCalendar calendar,
            MetadataCache metadataCache,
            Clock clock) {
        this.opsUserQuery = opsUserQuery;
        this.walletEvidenceQuery = walletEvidenceQuery;
        this.opsSubscriptionQuery = opsSubscriptionQuery;
        this.paymentOpsQueryService = paymentOpsQueryService;
        this.consumptionQuery = consumptionQuery;
        this.opsRequestQuery = opsRequestQuery;
        this.opsReconQuery = opsReconQuery;
        this.outboxOpsPort = outboxOpsPort;
        this.auditQueryService = auditQueryService;
        this.opsChannelService = opsChannelService;
        this.calendar = calendar;
        this.metadataCache = metadataCache;
        this.clock = clock;
    }

    /** OPS-22: the multi-aggregate overview is cached for the metadata TTL (disables when TTL=0). */
    public OverviewView overview() {
        return metadataCache.getOrLoad(OVERVIEW_CACHE_KEY, this::loadOverview);
    }

    private OverviewView loadOverview() {
        Instant now = clock.instant();
        LocalDate bizDate = calendar.bizDate(now);
        Instant from = calendar.startOfDay(bizDate);
        Instant to = calendar.endOfDay(bizDate);
        long grossPaidFen = paymentOpsQueryService.grossPaidFen();
        long refundedFen = paymentOpsQueryService.refundedFen();
        Map<String, Long> openReconByKind = new LinkedHashMap<>();
        openReconByKind.put("USAGE", 0L);
        openReconByKind.put("LEDGER", 0L);
        openReconByKind.put("PAYMENT", 0L);
        openReconByKind.putAll(opsReconQuery.countOpenByKind());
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
        Instant oldestOpen = opsReconQuery.oldestOpenCreatedAt();
        Long oldestOpenReconAgeHours = oldestOpen == null
                ? null
                : Math.max(0L, Duration.between(oldestOpen, now).toHours());
        return new OverviewView(
                bizDate.toString(),
                opsUserQuery.countAll(),
                opsUserQuery.countDisabled(),
                opsSubscriptionQuery.countActive(),
                grossPaidFen,
                refundedFen,
                grossPaidFen - refundedFen,
                consumptionQuery.platformConsumption(from, to),
                opsRequestQuery.countBetween(from, to),
                opsRequestQuery.countErrorsBetween(from, to),
                openReconByKind,
                oldestOpenReconAgeHours,
                outboxOpsPort.countByStatus("PENDING"),
                outboxOpsPort.countByStatus("FAILED"),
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

    public Page<UserAdminView> users(String query, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        String cleanQuery = blankToNull(query);
        if (cleanQuery != null && cleanQuery.length() > MAX_QUERY_CHARS) {
            // OPS-16: bound the search term; LIKE wildcard escaping lives in the auth-owned adapter.
            throw new ApiException(ErrorCode.INVALID_REQUEST, "query 长度不能超过 " + MAX_QUERY_CHARS + " 个字符");
        }
        OpsUserQuery.Page page = opsUserQuery.page(cleanQuery, beforeId, size);
        List<Long> userIds =
                page.items().stream().map(OpsUserQuery.UserSummary::id).toList();
        Map<Long, WalletEvidenceQuery.WalletSnapshot> wallets = walletEvidenceQuery.snapshots(userIds);
        List<UserAdminView> items = new ArrayList<>(page.items().size());
        for (OpsUserQuery.UserSummary user : page.items()) {
            WalletEvidenceQuery.WalletSnapshot wallet = wallets.get(user.id());
            long subBalance = wallet == null ? 0L : wallet.subBalanceMicros();
            long subHeld = wallet == null ? 0L : wallet.subHeldMicros();
            long packBalance = wallet == null ? 0L : wallet.packBalanceMicros();
            long packHeld = wallet == null ? 0L : wallet.packHeldMicros();
            items.add(new UserAdminView(
                    user.id(),
                    user.email(),
                    user.role(),
                    user.status(),
                    user.createdAt(),
                    subBalance,
                    subHeld,
                    packBalance,
                    packHeld));
        }
        return new Page<>(items, page.nextBeforeId());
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

    /**
     * Ops request lookup; {@code requestId} is the exact number a reader reads from their usage
     * detail and quotes when disputing a charge, so ops can locate the single request directly.
     * OPS-16: status is checked against the request state machine and model against a strict
     * identifier pattern before either reaches SQL.
     */
    public Page<RequestAdminView> requests(
            Long userId, String status, String model, String requestId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        String cleanStatus = normalizeRequestStatus(status);
        String cleanModel = normalizeModel(model);
        OpsRequestQuery.Page page =
                opsRequestQuery.page(userId, cleanStatus, cleanModel, blankToNull(requestId), beforeId, size);
        List<RequestAdminView> items = page.items().stream()
                .map(row -> new RequestAdminView(
                        row.id(),
                        row.requestId(),
                        row.userId(),
                        row.model(),
                        row.stream(),
                        row.status(),
                        row.settleStatus(),
                        row.promptTokens(),
                        row.completionTokens(),
                        row.costMicros(),
                        row.usageSource(),
                        row.errorCode(),
                        row.createdAt(),
                        row.finishedAt()))
                .toList();
        return new Page<>(items, page.nextBeforeId());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String normalizeRequestStatus(String raw) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        if (!REQUEST_STATUSES.contains(normalized)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "status 取值不正确");
        }
        return normalized;
    }

    private static String normalizeModel(String raw) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        if (value.length() > 64 || !value.matches("^[A-Za-z0-9._:\\-/]{1,64}$")) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "model 格式不正确");
        }
        return value;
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
            long disabledUsers,
            long activeSubscriptions,
            long grossPaidFen,
            long refundedFen,
            long netRevenueFen,
            long consumptionMicrosToday,
            long requestsToday,
            long errorRequestsToday,
            Map<String, Long> openReconByKind,
            Long oldestOpenReconAgeHours,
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

    /** Ops view of an account joined with its wallet balances (zero balances when no wallet). */
    public record UserAdminView(
            long id,
            String email,
            String role,
            String status,
            Instant createdAt,
            long subBalanceMicros,
            long subHeldMicros,
            long packBalanceMicros,
            long packHeldMicros) {}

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
