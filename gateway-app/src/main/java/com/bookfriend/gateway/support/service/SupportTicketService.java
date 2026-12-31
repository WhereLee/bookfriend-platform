package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.admin.service.OpsRefundService;
import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.service.RefundService;
import com.bookfriend.gateway.support.mapper.SupportTicketAttachmentMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketAttachmentRow;
import com.bookfriend.gateway.support.model.SupportTicketMessageRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reader dispute tickets: the reader submits a ticket (optionally pinned to the requestId of a
 * metered reply or the orderNo of a purchase), the ops desk claims, replies, resolves and closes
 * it. Every ops action is audited and every ops state change notifies the reader, so a dispute is
 * a trackable thread instead of an email thread. Nothing here moves money: refunds/adjustments
 * still go through the audited wallet / refund endpoints.
 */
@Service
public class SupportTicketService {

    private static final Logger log = LoggerFactory.getLogger(SupportTicketService.class);
    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_IN_PROGRESS = "IN_PROGRESS";
    public static final String STATUS_RESOLVED = "RESOLVED";
    public static final String STATUS_CLOSED = "CLOSED";
    private static final Set<String> STATUSES = Set.of(STATUS_OPEN, STATUS_IN_PROGRESS, STATUS_RESOLVED, STATUS_CLOSED);
    private static final Set<String> CATEGORIES = Set.of("BILLING", "USAGE", "ACCOUNT", "OTHER");
    private static final Set<String> RESOLUTIONS = Set.of("EXPLAINED", "REFUNDED", "ADJUSTED", "NO_ACTION");
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9_-]{4,80}$");
    private static final Pattern ORDER_NO = Pattern.compile("^[A-Za-z0-9_-]{4,64}$");
    private static final int MAX_OPEN_PER_USER = 5;
    private static final int MAX_LIMIT = 50;
    private static final int DEFAULT_LIMIT = 20;
    private static final int EXCERPT_CHARS = 120;

    private final SupportTicketMapper ticketMapper;
    private final ChatRequestMapper chatRequestMapper;
    private final PaymentOrderMapper orderMapper;
    private final NotificationService notificationService;
    private final SupportTicketAttachmentMapper attachmentMapper;
    private final OpsRefundService opsRefundService;
    private final SupportProperties supportProperties;
    private final Clock clock;

    public SupportTicketService(
            SupportTicketMapper ticketMapper,
            ChatRequestMapper chatRequestMapper,
            PaymentOrderMapper orderMapper,
            NotificationService notificationService,
            SupportTicketAttachmentMapper attachmentMapper,
            OpsRefundService opsRefundService,
            SupportProperties supportProperties,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.chatRequestMapper = chatRequestMapper;
        this.orderMapper = orderMapper;
        this.notificationService = notificationService;
        this.attachmentMapper = attachmentMapper;
        this.opsRefundService = opsRefundService;
        this.supportProperties = supportProperties;
        this.clock = clock;
    }

    // ---------- reader side ----------

    @Transactional(rollbackFor = Exception.class)
    public TicketView create(
            long userId,
            String rawCategory,
            String rawSubject,
            String rawDescription,
            String rawRequestId,
            String rawOrderNo) {
        String category = trim(rawCategory).toUpperCase(Locale.ROOT);
        if (!CATEGORIES.contains(category)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "工单类别不正确");
        }
        String subject = trim(rawSubject);
        if (subject.length() < 4 || subject.length() > 120) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "标题长度需为 4–120 个字符");
        }
        String description = trim(rawDescription);
        if (description.length() < 4 || description.length() > 2000) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "描述长度需为 4–2000 个字符");
        }
        String requestId = blankToNull(rawRequestId);
        if (requestId != null) {
            requestId = requestId.trim();
            if (!REQUEST_ID.matcher(requestId).matches()) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "请求编号格式不正确");
            }
            if (chatRequestMapper.selectDetailByRequestId(userId, requestId) == null) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "请求编号不存在或不属于当前账号");
            }
        }
        String orderNo = blankToNull(rawOrderNo);
        if (orderNo != null) {
            orderNo = orderNo.trim();
            if (!ORDER_NO.matcher(orderNo).matches()) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "订单号格式不正确");
            }
            PaymentOrderRow order = orderMapper.selectByOrderNo(orderNo);
            if (order == null || order.getUserId() != userId) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "订单号不存在或不属于当前账号");
            }
        }
        if (ticketMapper.countOpenByUser(userId) >= MAX_OPEN_PER_USER) {
            throw new ApiException(ErrorCode.CONFLICT, "未结案的工单过多（最多 " + MAX_OPEN_PER_USER + " 个），请等待运营回复或结案后再提交");
        }
        Instant now = clock.instant();
        SupportTicketRow ticket = new SupportTicketRow();
        ticket.setTicketNo("btk_" + Tokens.randomHex(10));
        ticket.setUserId(userId);
        ticket.setCategory(category);
        ticket.setSubject(subject);
        ticket.setRequestId(requestId);
        ticket.setOrderNo(orderNo);
        ticket.setStatus(STATUS_OPEN);
        ticket.setCreatedAt(now);
        ticket.setUpdatedAt(now);
        ticket.setFirstResponseDueAt(now.plusSeconds(supportProperties.getFirstResponseMinutes() * 60L));
        ticket.setResolveDueAt(now.plusSeconds(supportProperties.getResolveMinutes() * 60L));
        ticketMapper.insertTicket(ticket);
        insertMessage(ticket.getId(), "READER", userId, description, now);
        log.info(
                "support ticket opened",
                StructuredArguments.kv("event", "support_ticket_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                StructuredArguments.kv("category", category),
                StructuredArguments.kv("hasRequestId", requestId != null),
                StructuredArguments.kv("hasOrderNo", orderNo != null));
        return toView(ticketMapper.selectByTicketNo(ticket.getTicketNo()), false);
    }

    public TicketPage listForReader(long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<SupportTicketRow> rows = ticketMapper.listByUser(userId, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<SupportTicketRow> page = hasMore ? rows.subList(0, size) : rows;
        List<TicketSummaryView> items =
                page.stream().map(row -> toSummary(row, false)).toList();
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new TicketPage(items, next);
    }

    public TicketView detailForReader(long userId, String ticketNo) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return toView(ticket, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public TicketView replyAsReader(long userId, String ticketNo, String rawBody) {
        String body = requireBody(rawBody);
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案，如需继续请新开工单");
        }
        insertMessage(ticket.getId(), "READER", userId, body, now);
        if (STATUS_RESOLVED.equals(ticket.getStatus())) {
            // The reader is not satisfied with the resolution: reopen so ops sees it again.
            String reopened = ticket.getAssignedOpsId() != null ? STATUS_IN_PROGRESS : STATUS_OPEN;
            if (ticketMapper.reopenResolved(ticket.getId(), reopened, now) != 1) {
                throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
            }
        } else {
            ticketMapper.touch(ticket.getId(), now);
        }
        return toView(ticketMapper.selectByTicketNo(ticketNo), false);
    }

    // ---------- ops side ----------

    public TicketPage listForOps(String rawStatus, Long beforeId, Integer limit) {
        String status = blankToNull(rawStatus);
        if (status != null) {
            status = status.trim().toUpperCase(Locale.ROOT);
            if (!STATUSES.contains(status)) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "工单状态过滤值不正确");
            }
        }
        int size = normalizeLimit(limit);
        List<SupportTicketRow> rows = ticketMapper.listForOps(status, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<SupportTicketRow> page = hasMore ? rows.subList(0, size) : rows;
        List<TicketSummaryView> items =
                page.stream().map(row -> toSummary(row, true)).toList();
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new TicketPage(items, next);
    }

    public TicketView detailForOps(String ticketNo) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return toView(ticket, true);
    }

    @AuditLog(action = "TICKET_CLAIMED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView claim(long operatorId, String ticketNo) {
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案");
        }
        if (STATUS_RESOLVED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已解决，无需认领");
        }
        if (ticket.getAssignedOpsId() != null) {
            if (ticket.getAssignedOpsId() == operatorId) {
                return toView(ticket, true);
            }
            throw new ApiException(ErrorCode.CONFLICT, "工单已由其他运营认领");
        }
        if (ticketMapper.claimOpen(ticket.getId(), operatorId, now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
        }
        log.info(
                "support ticket claimed",
                StructuredArguments.kv("event", "support_ticket_claimed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    @AuditLog(action = "TICKET_REPLIED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView replyAsOps(long operatorId, String ticketNo, String rawBody) {
        String body = requireBody(rawBody);
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案");
        }
        if (STATUS_RESOLVED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已解决，如需补充请等待读者回复重新打开或新开工单");
        }
        if (ticket.getAssignedOpsId() == null) {
            ticketMapper.assignOpsIfUnassigned(ticket.getId(), operatorId, now);
        }
        SupportTicketMessageRow message = insertMessage(ticket.getId(), "OPS", operatorId, body, now);
        ticketMapper.touch(ticket.getId(), now);
        ticketMapper.markFirstResponded(ticket.getId(), now);
        notificationService.ticketReplied(
                ticket.getId(), ticket.getUserId(), ticketNo, ticket.getSubject(), message.getId(), excerpt(body));
        log.info(
                "support ticket replied by ops",
                StructuredArguments.kv("event", "support_ticket_replied"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("messageId", message.getId()));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    @AuditLog(action = "TICKET_RESOLVED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView resolve(long operatorId, String ticketNo, String rawResolution, String rawNote) {
        String resolution = trim(rawResolution).toUpperCase(Locale.ROOT);
        if (!RESOLUTIONS.contains(resolution)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "处理结论不正确");
        }
        String note = trim(rawNote);
        if (note.length() < 4 || note.length() > 500) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "处理说明长度需为 4–500 个字符");
        }
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (STATUS_CLOSED.equals(ticket.getStatus()) || STATUS_RESOLVED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已解决或已结案");
        }
        if ("REFUNDED".equals(resolution) && !hasRefundBacking(ticket)) {
            throw new ApiException(
                    ErrorCode.CONFLICT, "结论为「已退款」前需先对该工单关联订单发起退款（POST /api/ops/tickets/{ticketNo}/refund），或订单已处于已退款状态");
        }
        if (ticket.getAssignedOpsId() == null) {
            ticketMapper.assignOpsIfUnassigned(ticket.getId(), operatorId, now);
        }
        if (ticketMapper.resolve(ticket.getId(), resolution, note, now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
        }
        notificationService.ticketResolved(
                ticket.getId(),
                ticket.getUserId(),
                ticketNo,
                ticket.getSubject(),
                resolutionLabel(resolution),
                note,
                now);
        log.info(
                "support ticket resolved",
                StructuredArguments.kv("event", "support_ticket_resolved"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("resolution", resolution));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    @AuditLog(action = "TICKET_CLOSED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView close(long operatorId, String ticketNo) {
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案");
        }
        if (!STATUS_RESOLVED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单尚未解决，不能直接结案");
        }
        if (ticketMapper.close(ticket.getId(), now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
        }
        log.info(
                "support ticket closed",
                StructuredArguments.kv("event", "support_ticket_closed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    @AuditLog(action = "TICKET_REFUND", targetType = "TICKET", targetId = "#p1")
    public TicketView refundLinkedOrder(long operatorId, String ticketNo, String rawReason) {
        String reason = trim(rawReason);
        if (reason.length() < 4 || reason.length() > 200) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "退款原因长度需为 4–200 个字符");
        }
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案");
        }
        if (ticket.getOrderNo() == null) {
            throw new ApiException(ErrorCode.CONFLICT, "工单未关联订单号，无法发起订单退款");
        }
        if (ticket.getRefundNo() != null) {
            // Already refunded through this ticket: idempotent replay returns the current view.
            return toView(ticket, true);
        }
        // The refund keeps its own transaction + channel call (RefundService) and its own audit
        // (REFUND_APPLY_OPS); the idempotency key is bound to the ticket number so a retry never
        // creates a second refund for the same dispute.
        RefundService.RefundView refund = opsRefundService.applyRefund(
                operatorId, ticket.getOrderNo(), "工单 " + ticketNo + "：" + reason, "support-ticket:" + ticketNo);
        ticketMapper.setRefundNo(ticket.getId(), refund.refundNo(), clock.instant());
        log.info(
                "support ticket refund applied",
                StructuredArguments.kv("event", "support_ticket_refund_applied"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("refundNo", refund.refundNo()),
                StructuredArguments.kv("status", refund.status()));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    // ---------- helpers ----------

    private boolean hasRefundBacking(SupportTicketRow ticket) {
        if (ticket.getRefundNo() != null) {
            return true;
        }
        if (ticket.getOrderNo() == null) {
            return false;
        }
        PaymentOrderRow order = orderMapper.selectByOrderNo(ticket.getOrderNo());
        return order != null && ("REFUNDED".equals(order.getStatus()) || "PARTIAL_REFUNDED".equals(order.getStatus()));
    }

    private SupportTicketMessageRow insertMessage(long ticketId, String role, long authorId, String body, Instant now) {
        SupportTicketMessageRow message = new SupportTicketMessageRow();
        message.setTicketId(ticketId);
        message.setAuthorRole(role);
        message.setAuthorId(authorId);
        message.setBody(body);
        message.setCreatedAt(now);
        ticketMapper.insertMessage(message);
        return message;
    }

    private TicketView toView(SupportTicketRow row, boolean opsView) {
        List<TicketMessageView> messages = ticketMapper.listMessages(row.getId()).stream()
                .map(message -> new TicketMessageView(
                        message.getId(), message.getAuthorRole(), message.getBody(), message.getCreatedAt()))
                .toList();
        List<AttachmentMeta> attachments = attachmentMapper.listByTicket(row.getId()).stream()
                .map(SupportTicketService::toAttachmentMeta)
                .toList();
        return new TicketView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                row.getResolution(),
                row.getResolutionNote(),
                row.getAssignedOpsId(),
                opsView ? row.getUserId() : null,
                opsView ? row.getUserEmail() : null,
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getClosedAt(),
                row.getFirstResponseDueAt(),
                row.getResolveDueAt(),
                row.getFirstRespondedAt(),
                row.getFirstResponseBreachedAt(),
                row.getResolveBreachedAt(),
                row.getRefundNo(),
                messages,
                attachments);
    }

    private static AttachmentMeta toAttachmentMeta(SupportTicketAttachmentRow row) {
        return new AttachmentMeta(
                row.getId(),
                row.getFileName(),
                row.getContentType(),
                row.getSizeBytes(),
                row.getUploaderRole(),
                row.getCreatedAt());
    }

    private static TicketSummaryView toSummary(SupportTicketRow row, boolean opsView) {
        return new TicketSummaryView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                row.getAssignedOpsId(),
                opsView ? row.getUserId() : null,
                opsView ? row.getUserEmail() : null,
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getFirstResponseDueAt(),
                row.getResolveDueAt(),
                row.getFirstResponseBreachedAt(),
                row.getResolveBreachedAt(),
                row.getRefundNo());
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static String requireBody(String rawBody) {
        String body = trim(rawBody);
        if (body.length() < 1 || body.length() > 2000) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "回复内容长度需为 1–2000 个字符");
        }
        return body;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String excerpt(String body) {
        return body.length() <= EXCERPT_CHARS ? body : body.substring(0, EXCERPT_CHARS - 1) + "…";
    }

    private static String resolutionLabel(String resolution) {
        return switch (resolution) {
            case "EXPLAINED" -> "已说明";
            case "REFUNDED" -> "已退款";
            case "ADJUSTED" -> "已调账";
            default -> "无需处理";
        };
    }

    /** One message inside a ticket thread; authorRole is READER or OPS. */
    public record TicketMessageView(long id, String authorRole, String body, Instant createdAt) {}

    /** Public metadata of one ticket attachment (content is fetched through its own download route). */
    public record AttachmentMeta(
            long id, String fileName, String contentType, Integer sizeBytes, String uploaderRole, Instant createdAt) {}

    /**
     * Reader or ops view of a ticket; userId/email/assignee are filled on ops views. The SLA clocks
     * are exposed as raw timestamps plus the two breach stamps so each client can render its own
     * countdown without trusting client clocks.
     */
    public record TicketView(
            String ticketNo,
            String category,
            String subject,
            String status,
            String requestId,
            String orderNo,
            String resolution,
            String resolutionNote,
            Long assignedOpsId,
            Long userId,
            String userEmail,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt,
            Instant closedAt,
            Instant firstResponseDueAt,
            Instant resolveDueAt,
            Instant firstRespondedAt,
            Instant firstResponseBreachedAt,
            Instant resolveBreachedAt,
            String refundNo,
            List<TicketMessageView> messages,
            List<AttachmentMeta> attachments) {}

    public record TicketSummaryView(
            String ticketNo,
            String category,
            String subject,
            String status,
            String requestId,
            String orderNo,
            Long assignedOpsId,
            Long userId,
            String userEmail,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt,
            Instant firstResponseDueAt,
            Instant resolveDueAt,
            Instant firstResponseBreachedAt,
            Instant resolveBreachedAt,
            String refundNo) {}

    public record TicketPage(List<TicketSummaryView> items, Long nextBeforeId) {}
}
