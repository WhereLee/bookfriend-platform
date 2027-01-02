package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Read-only ops queries owned by the payment domain: orders and refunds (keyset paginated). */
@Service
public class PaymentOpsQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    /** OPS-16: enum whitelists so free-form filters never reach SQL. */
    static final Set<String> ORDER_STATUSES =
            Set.of("CREATED", "PAYING", "PAID", "CLOSED", "PARTIAL_REFUNDED", "REFUNDED");

    static final Set<String> REFUND_STATUSES = Set.of("APPLYING", "SUCCESS", "FAILED", "REJECTED");

    private final PaymentOrderMapper paymentOrderMapper;
    private final RefundOrderMapper refundOrderMapper;

    public PaymentOpsQueryService(PaymentOrderMapper paymentOrderMapper, RefundOrderMapper refundOrderMapper) {
        this.paymentOrderMapper = paymentOrderMapper;
        this.refundOrderMapper = refundOrderMapper;
    }

    public Page<OrderAdminView> orders(String status, Long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        String cleanStatus = requireEnum(status, ORDER_STATUSES, "status");
        List<PaymentOrderRow> rows = paymentOrderMapper.selectForOps(cleanStatus, userId, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<PaymentOrderRow> page = hasMore ? rows.subList(0, size) : rows;
        List<OrderAdminView> items =
                page.stream().map(PaymentOpsQueryService::orderView).toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page<>(items, next);
    }

    /** Ops overview: gross paid amount in fen over all captured orders. */
    public long grossPaidFen() {
        return paymentOrderMapper.sumPaidFen();
    }

    /** Ops overview: total refunded amount in fen over SUCCESS refunds. */
    public long refundedFen() {
        return refundOrderMapper.sumSuccessFen();
    }

    public Page<RefundAdminView> refunds(String orderNo, String status, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        String cleanStatus = requireEnum(status, REFUND_STATUSES, "status");
        List<RefundOrderRow> rows =
                refundOrderMapper.selectForOps(blankToNull(orderNo), cleanStatus, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<RefundOrderRow> page = hasMore ? rows.subList(0, size) : rows;
        List<RefundAdminView> items =
                page.stream().map(PaymentOpsQueryService::refundView).toList();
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

    static String requireEnum(String raw, Set<String> allowed, String field) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, field + " 取值不正确");
        }
        return normalized;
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
}
