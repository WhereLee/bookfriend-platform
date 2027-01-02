package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.payment.service.OpsRefundService;
import com.bookfriend.gateway.payment.service.RefundService;
import com.bookfriend.gateway.port.OrderEvidenceQuery;
import com.bookfriend.gateway.port.RequestEvidenceQuery;
import com.bookfriend.gateway.support.mapper.AssistantRunMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketAttachmentMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.AssistantRunRow;
import com.bookfriend.gateway.support.model.SupportStaffRow;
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
    /** SUP-10: a CLOSED ticket stays reopenable by the reader for this long after closure. */
    private static final long CLOSED_REOPEN_WINDOW_SECONDS = 86400L;

    private static final Set<String> CATEGORIES = Set.of("BILLING", "USAGE", "ACCOUNT", "OTHER");
    private static final Set<String> PRIORITIES = Set.of("P1", "P2", "P3");
    private static final int MAX_TAGS = 6;
    private static final Set<String> RESOLUTIONS = Set.of("EXPLAINED", "REFUNDED", "ADJUSTED", "NO_ACTION");
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9_-]{4,80}$");
    private static final Pattern ORDER_NO = Pattern.compile("^[A-Za-z0-9_-]{4,64}$");
    private static final int MAX_OPEN_PER_USER = 5;
    private static final int MAX_LIMIT = 50;
    private static final int DEFAULT_LIMIT = 20;
    private static final int EXCERPT_CHARS = 120;

    private final SupportTicketMapper ticketMapper;
    private final RequestEvidenceQuery requestEvidenceQuery;
    private final OrderEvidenceQuery orderEvidenceQuery;
    private final NotificationService notificationService;
    private final SupportTicketAttachmentMapper attachmentMapper;
    private final OpsRefundService opsRefundService;
    private final SupportProperties supportProperties;
    private final SupportTriageService triageService;
    private final SupportStaffService staffService;
    private final AssistantRunMapper assistantRunMapper;
    private final Clock clock;

    public SupportTicketService(
            SupportTicketMapper ticketMapper,
            RequestEvidenceQuery requestEvidenceQuery,
            OrderEvidenceQuery orderEvidenceQuery,
            NotificationService notificationService,
            SupportTicketAttachmentMapper attachmentMapper,
            OpsRefundService opsRefundService,
            SupportProperties supportProperties,
            SupportTriageService triageService,
            SupportStaffService staffService,
            AssistantRunMapper assistantRunMapper,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.requestEvidenceQuery = requestEvidenceQuery;
        this.orderEvidenceQuery = orderEvidenceQuery;
        this.notificationService = notificationService;
        this.attachmentMapper = attachmentMapper;
        this.opsRefundService = opsRefundService;
        this.supportProperties = supportProperties;
        this.triageService = triageService;
        this.staffService = staffService;
        this.assistantRunMapper = assistantRunMapper;
        this.clock = clock;
    }

    // ---------- reader side ----------

    @AuditLog(action = "TICKET_CREATED", targetType = "TICKET", targetId = "#result != null ? #result.ticketNo() : #p0")
    @Transactional(rollbackFor = Exception.class)
    public ReaderTicketView create(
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
            if (requestEvidenceQuery.findRequest(userId, requestId) == null) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "请求编号不存在或不属于当前账号");
            }
        }
        String orderNo = blankToNull(rawOrderNo);
        if (orderNo != null) {
            orderNo = orderNo.trim();
            if (!ORDER_NO.matcher(orderNo).matches()) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "订单号格式不正确");
            }
            OrderEvidenceQuery.OrderSnapshot order = orderEvidenceQuery.findOrder(orderNo);
            if (order == null || order.userId() != userId) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "订单号不存在或不属于当前账号");
            }
        }
        // SUP-6: serialize creates per reader so the open-ticket cap holds under concurrency.
        ticketMapper.lockReader(userId);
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
        SupportTriageService.TriageResult triage = triageService.triage(
                category,
                subject,
                description,
                requestId,
                orderNo,
                ticketMapper.listDuplicateCandidates(userId, category, now.minusSeconds(24 * 3600L), 200),
                now);
        // SUP-24: the resolution SLA follows the triaged priority when a per-priority table is set.
        ticket.setFirstResponseDueAt(now.plusSeconds(supportProperties.getFirstResponseMinutes() * 60L));
        ticket.setResolveDueAt(now.plusSeconds(supportProperties.resolveMinutesFor(triage.priority()) * 60L));
        ticket.setPriority(triage.priority());
        ticket.setPrioritySource(triage.prioritySource());
        ticket.setTags(triage.tags());
        ticket.setTriageRule(triage.triageRule());
        ticket.setPossibleDuplicateOf(triage.possibleDuplicateOf());
        ticketMapper.insertTicket(ticket);
        insertMessage(ticket.getId(), "READER", userId, description, now);
        log.info(
                "support ticket opened",
                StructuredArguments.kv("event", "support_ticket_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                StructuredArguments.kv("category", category),
                StructuredArguments.kv("priority", triage.priority()),
                StructuredArguments.kv("triageRule", triage.triageRule()),
                StructuredArguments.kv("duplicate", triage.possibleDuplicateOf() != null),
                StructuredArguments.kv("hasRequestId", requestId != null),
                StructuredArguments.kv("hasOrderNo", orderNo != null));
        return toReaderView(ticketMapper.selectByTicketNo(ticket.getTicketNo()));
    }

    public ReaderTicketPage listForReader(long userId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<SupportTicketRow> rows = ticketMapper.listByUser(userId, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<SupportTicketRow> page = hasMore ? rows.subList(0, size) : rows;
        List<ReaderSummaryView> items =
                page.stream().map(SupportTicketService::toReaderSummary).toList();
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new ReaderTicketPage(items, next);
    }

    public ReaderTicketView detailForReader(long userId, String ticketNo) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return toReaderView(ticket);
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(
            action = "TICKET_READER_REPLIED",
            targetType = "TICKET",
            targetId = "#result != null ? #result.ticketNo() : #p1")
    public ReaderTicketView replyAsReader(long userId, String ticketNo, String rawBody) {
        String body = requireBody(rawBody);
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        Instant closedAfter = now.minusSeconds(CLOSED_REOPEN_WINDOW_SECONDS);
        boolean closedWithinWindow = STATUS_CLOSED.equals(ticket.getStatus())
                && ticket.getClosedAt() != null
                && !ticket.getClosedAt().isBefore(closedAfter);
        if (STATUS_CLOSED.equals(ticket.getStatus()) && !closedWithinWindow) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案超过 24 小时，如需继续请新开工单");
        }
        insertMessage(ticket.getId(), "READER", userId, body, now);
        if (STATUS_RESOLVED.equals(ticket.getStatus()) || closedWithinWindow) {
            // SUP-10: the reader is not satisfied (or replies inside the 24h post-close grace
            // window): reopen so ops sees it again. Reopening a CLOSED ticket is conditional on
            // closed_at still being inside the window, so a concurrent closure cannot be undone
            // by a reply that arrived after the deadline.
            String reopened = ticket.getAssignedOpsId() != null ? STATUS_IN_PROGRESS : STATUS_OPEN;
            Instant newResolveDueAt = now.plusSeconds(supportProperties.resolveMinutesFor(ticket.getPriority()) * 60L);
            int reopenedRows = closedWithinWindow
                    ? ticketMapper.reopenClosed(ticket.getId(), reopened, now, newResolveDueAt, closedAfter)
                    : ticketMapper.reopenResolved(ticket.getId(), reopened, now, newResolveDueAt);
            if (reopenedRows != 1) {
                throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
            }
            // SUP-11: a reopen puts the ticket back on the assignee's desk, so tell them.
            if (ticket.getAssignedOpsId() != null) {
                notificationService.ticketReopened(
                        ticket.getId(), ticket.getAssignedOpsId(), ticketNo, ticket.getSubject());
            }
        } else {
            ticketMapper.touch(ticket.getId(), now);
        }
        return toReaderView(ticketMapper.selectByTicketNo(ticketNo));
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
        // SUP-5: when the operator has a staff profile, claiming must respect duty, category and
        // the open-ticket cap (operators without a profile keep the shared-queue behaviour). The
        // profile row is locked so the capacity check and the claim commit atomically.
        SupportStaffRow staff = staffService.lockByUserId(operatorId);
        if (staff != null) {
            if (!Boolean.TRUE.equals(staff.getOnDuty())) {
                throw new ApiException(ErrorCode.CONFLICT, "当前未在值班，不能认领工单");
            }
            List<String> categories = SupportStaffService.splitCsv(staff.getCategories());
            if (!categories.isEmpty() && !categories.contains(ticket.getCategory())) {
                throw new ApiException(ErrorCode.CONFLICT, "该工作人员不处理此类别工单");
            }
            if (staffService.loadOf(operatorId) >= staff.getMaxOpen()) {
                throw new ApiException(ErrorCode.CONFLICT, "已达同时处理上限");
            }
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
    public TicketView replyAsOps(long operatorId, String ticketNo, String rawBody, Long assistantRunId) {
        String body = requireBody(rawBody);
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        requireAssignedOperator(ticket, operatorId);
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案");
        }
        if (STATUS_RESOLVED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已解决，如需补充请等待读者回复重新打开或新开工单");
        }
        if (assistantRunId != null) {
            AssistantRunRow run = assistantRunMapper.selectById(assistantRunId);
            if (run == null || !run.getTicketId().equals(ticket.getId())) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "助手草稿不存在或不属于本工单");
            }
            if (!"DRAFT".equals(run.getKind())) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "只有回复草稿可以被采用");
            }
            if (run.getCreatedBy() == null || run.getCreatedBy().longValue() != operatorId) {
                // SUP-14: a draft can only be adopted by the operator who generated it.
                throw new ApiException(ErrorCode.FORBIDDEN, "只能采用自己生成的助手草稿");
            }
            if (assistantRunMapper.claimAdoption(assistantRunId, operatorId, now) != 1) {
                // SUP-14: conditional claim makes a draft adoptable at most once, so the adoption
                // rate (adopted / draft runs) can never exceed 100%.
                throw new ApiException(ErrorCode.CONFLICT, "该助手草稿已被采用，不能重复采用");
            }
        }
        if (ticket.getAssignedOpsId() == null) {
            ticketMapper.assignOpsIfUnassigned(ticket.getId(), operatorId, now);
        }
        SupportTicketMessageRow message = insertMessage(ticket.getId(), "OPS", operatorId, body, now);
        if (assistantRunId != null) {
            ticketMapper.setMessageAssistantRun(message.getId(), assistantRunId);
        }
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
        requireAssignedOperator(ticket, operatorId);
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
        requireAssignedOperator(ticket, operatorId);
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
        requireAssignedOperator(ticket, operatorId);
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案");
        }
        if (ticket.getOrderNo() == null) {
            throw new ApiException(ErrorCode.CONFLICT, "工单未关联订单号，无法发起订单退款");
        }
        String idempotencyKey = "support-ticket:" + ticketNo;
        if (ticket.getRefundNo() != null) {
            OrderEvidenceQuery.RefundSnapshot existing = orderEvidenceQuery.findRefund(ticket.getRefundNo());
            if (existing != null && ("SUCCESS".equals(existing.status()) || "APPLYING".equals(existing.status()))) {
                // Refund already succeeded or is still in flight: replay returns the current view.
                return toView(ticket, true);
            }
            // A FAILED (or vanished) refund must not lock the ticket: retry with a distinct
            // idempotency key so the previous COMPLETED record cannot replay the failure forever.
            idempotencyKey = idempotencyKey + ":retry:" + ticket.getRefundNo();
        }
        // The refund keeps its own transaction + channel call (RefundService) and its own audit
        // (REFUND_APPLY_OPS); the idempotency key is bound to the ticket number so a retry never
        // creates a second refund for the same dispute.
        RefundService.RefundView refund = opsRefundService.applyRefund(
                operatorId, ticket.getOrderNo(), null, "工单 " + ticketNo + "：" + reason, idempotencyKey);
        // SUP-8: the refund number is written with a compare-and-set on the old value so a concurrent
        // ticket update can never be silently overwritten by a stale write.
        String previousRefundNo = ticket.getRefundNo();
        if (ticketMapper.setRefundNo(ticket.getId(), refund.refundNo(), previousRefundNo, clock.instant()) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单退款信息已被并发更新，请刷新后核对");
        }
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

    // ---------- dispatch (工作人员 / 派发与认领) ----------

    @AuditLog(action = "TICKET_ASSIGNED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView assign(long operatorId, String ticketNo, Long staffId) {
        if (staffId == null) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请选择工作人员");
        }
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        requireAssignedOperator(ticket, operatorId);
        requireDispatchable(ticket);
        SupportStaffRow staff = staffService.findById(staffId);
        if (staff == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工作人员不存在");
        }
        // SUP-5: lock the staff row before the capacity check so concurrent dispatches serialize.
        staff = staffService.lockByUserId(staff.getUserId());
        if (staff == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工作人员不存在");
        }
        if (!Boolean.TRUE.equals(staff.getOnDuty())) {
            throw new ApiException(ErrorCode.CONFLICT, "该工作人员当前未值班，不能派发");
        }
        java.util.List<String> categories = SupportStaffService.splitCsv(staff.getCategories());
        if (!categories.isEmpty() && !categories.contains(ticket.getCategory())) {
            throw new ApiException(ErrorCode.CONFLICT, "该工作人员不处理此类工单");
        }
        int load = staffService.loadOf(staff.getUserId());
        if (Long.valueOf(staff.getUserId()).equals(ticket.getAssignedOpsId())) {
            load = Math.max(0, load - 1);
        }
        if (load >= staff.getMaxOpen()) {
            throw new ApiException(ErrorCode.CONFLICT, "该工作人员已达同时处理上限");
        }
        if (ticketMapper.assign(ticket.getId(), staff.getUserId(), now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
        }
        log.info(
                "support ticket assigned",
                StructuredArguments.kv("event", "support_ticket_assigned"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("staffUserId", staff.getUserId()),
                StructuredArguments.kv("mode", "manual"));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    @AuditLog(action = "TICKET_RELEASED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView release(long operatorId, String ticketNo) {
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        requireAssignedOperator(ticket, operatorId);
        if (!STATUS_IN_PROGRESS.equals(ticket.getStatus()) || ticket.getAssignedOpsId() == null) {
            throw new ApiException(ErrorCode.CONFLICT, "工单当前不在处理中或未被认领，不能退回待办池");
        }
        if (ticketMapper.release(ticket.getId(), now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
        }
        log.info(
                "support ticket released to pool",
                StructuredArguments.kv("event", "support_ticket_released"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    @AuditLog(action = "TICKET_ASSIGNED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView autoAssign(long operatorId, String ticketNo) {
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        requireAssignedOperator(ticket, operatorId);
        requireDispatchable(ticket);
        SupportStaffService.SuggestView suggest = staffService.suggest(ticket.getCategory());
        SupportStaffService.CandidateView picked = null;
        for (SupportStaffService.CandidateView candidate : suggest.candidates()) {
            if (candidate.eligible()) {
                picked = candidate;
                break;
            }
        }
        if (picked == null) {
            throw new ApiException(ErrorCode.CONFLICT, "当前没有可派发的工作人员（未值班/类别不符/已达上限）");
        }
        // SUP-5: lock the picked staff row and re-check capacity so two auto-assigns cannot race.
        SupportStaffRow lockedStaff = staffService.lockByUserId(picked.userId());
        if (lockedStaff == null || staffService.loadOf(picked.userId()) >= lockedStaff.getMaxOpen()) {
            throw new ApiException(ErrorCode.CONFLICT, "当前没有可派发的工作人员（未值班/类别不符/已达上限）");
        }
        if (ticketMapper.assign(ticket.getId(), picked.userId(), now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单状态已变化，请刷新后重试");
        }
        log.info(
                "support ticket auto assigned",
                StructuredArguments.kv("event", "support_ticket_assigned"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("staffUserId", picked.userId()),
                StructuredArguments.kv("openCount", picked.openCount()),
                StructuredArguments.kv("mode", "auto"));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    @AuditLog(action = "TICKET_RETRIAGED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public TicketView retriage(
            long operatorId, String ticketNo, String rawCategory, String rawPriority, String rawTags) {
        if (rawCategory == null && rawPriority == null && rawTags == null) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "至少需要提供类别、优先级或标签中的一项");
        }
        Instant now = clock.instant();
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        requireAssignedOperator(ticket, operatorId);
        if (STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案，不能改写分诊");
        }
        String category = ticket.getCategory();
        if (rawCategory != null) {
            category = rawCategory.trim().toUpperCase(java.util.Locale.ROOT);
            if (!CATEGORIES.contains(category)) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "工单类别不正确");
            }
        }
        String priority = ticket.getPriority();
        if (rawPriority != null) {
            priority = rawPriority.trim().toUpperCase(java.util.Locale.ROOT);
            if (!PRIORITIES.contains(priority)) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "优先级需为 P1 / P2 / P3");
            }
        }
        String tags = ticket.getTags() == null ? "" : ticket.getTags();
        if (rawTags != null) {
            java.util.LinkedHashSet<String> parsed = new java.util.LinkedHashSet<>();
            for (String part : rawTags.split("[,，;；\\s]+")) {
                String cleaned = part.trim().toUpperCase(java.util.Locale.ROOT);
                if (cleaned.isEmpty()) {
                    continue;
                }
                if (cleaned.length() > 24) {
                    throw new ApiException(ErrorCode.INVALID_REQUEST, "单个标签不能超过 24 个字符");
                }
                parsed.add(cleaned);
            }
            if (parsed.size() > MAX_TAGS) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "标签最多 " + MAX_TAGS + " 个");
            }
            tags = String.join(",", parsed);
        }
        // SUP-24: retriage re-anchors the resolution SLA against the (possibly new) priority.
        Instant newResolveDueAt = now.plusSeconds(supportProperties.resolveMinutesFor(priority) * 60L);
        ticketMapper.updateTriageByOps(ticket.getId(), category, priority, tags, newResolveDueAt, now);
        log.info(
                "support ticket retriaged",
                StructuredArguments.kv("event", "support_ticket_retriaged"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("priority", priority));
        return toView(ticketMapper.selectByTicketNo(ticketNo), true);
    }

    /** Reader rates how the handling went; only after RESOLVED/CLOSED and only once. */
    public ReaderTicketView rate(long userId, String ticketNo, Boolean satisfied, String rawNote) {
        if (satisfied == null) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请选择满意或不满意");
        }
        String note = trim(rawNote);
        if (note.length() > 500) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "评价说明不能超过 500 个字符");
        }
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (!STATUS_RESOLVED.equals(ticket.getStatus()) && !STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单解决后才能评价");
        }
        if (ticket.getSatisfaction() != null) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已评价过");
        }
        if (ticketMapper.rate(ticket.getId(), satisfied ? 1 : 0, note.isEmpty() ? null : note, clock.instant()) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已评价过或状态已变化");
        }
        log.info(
                "support ticket rated",
                StructuredArguments.kv("event", "support_ticket_rated"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("satisfied", satisfied));
        return toReaderView(ticketMapper.selectByTicketNo(ticketNo));
    }

    /** SUP-1: once a ticket is assigned/claimed, only that operator may act on it. */
    private static void requireAssignedOperator(SupportTicketRow ticket, long operatorId) {
        Long assigned = ticket.getAssignedOpsId();
        if (assigned != null && assigned != operatorId) {
            throw new ApiException(ErrorCode.CONFLICT, "该工单已由其他工作人员受理，不能代为操作");
        }
    }

    private static void requireDispatchable(SupportTicketRow ticket) {
        if (STATUS_CLOSED.equals(ticket.getStatus()) || STATUS_RESOLVED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已解决或已结案，不能派发");
        }
    }

    // ---------- helpers ----------

    /** Loads a ticket for read-only helpers (evidence pack); 404 when missing. */
    public SupportTicketRow requireTicket(String ticketNo) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return ticket;
    }

    private boolean hasRefundBacking(SupportTicketRow ticket) {
        // A ticket's refund number only backs a REFUNDED conclusion once the channel/ledger has
        // actually confirmed the refund as SUCCESS; APPLYING or FAILED is not money refunded.
        if (ticket.getRefundNo() != null) {
            OrderEvidenceQuery.RefundSnapshot refund = orderEvidenceQuery.findRefund(ticket.getRefundNo());
            if (refund != null && "SUCCESS".equals(refund.status())) {
                return true;
            }
        }
        if (ticket.getOrderNo() == null) {
            return false;
        }
        OrderEvidenceQuery.OrderSnapshot order = orderEvidenceQuery.findOrder(ticket.getOrderNo());
        return order != null && ("REFUNDED".equals(order.status()) || "PARTIAL_REFUNDED".equals(order.status()));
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
                        message.getId(),
                        message.getAuthorRole(),
                        message.getBody(),
                        message.getCreatedAt(),
                        message.getAssistantRunId()))
                .toList();
        List<AttachmentMeta> attachments = attachmentMapper.listByTicket(row.getId()).stream()
                .map(SupportTicketService::toAttachmentMeta)
                .toList();
        Long assignedOpsId = row.getAssignedOpsId();
        String staffName = null;
        if (assignedOpsId != null) {
            staffName = row.getStaffName() == null ? "工作人员" : row.getStaffName();
            if (!opsView) {
                assignedOpsId = null;
            }
        }
        return new TicketView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                row.getResolution(),
                row.getResolutionNote(),
                assignedOpsId,
                staffName,
                opsView ? row.getUserId() : null,
                opsView ? row.getUserEmail() : null,
                row.getPriority(),
                row.getPrioritySource(),
                SupportStaffService.splitCsv(row.getTags()),
                row.getTriageRule(),
                row.getPossibleDuplicateOf(),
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
                row.getEscalatedAt(),
                row.getAssignedAt(),
                row.getReopenCount(),
                row.getSatisfaction(),
                row.getSatisfactionNote(),
                row.getRatedAt(),
                messages,
                attachments);
    }

    /**
     * SUP-3: reader-facing ticket view. Only reader-visible fields are mapped; internal triage and
     * dispatch data (priority/prioritySource/tags/triageRule/possibleDuplicateOf/escalatedAt/
     * reopenCount/refundNo/userId/userEmail/assignedOpsId) never leave the server for a reader.
     */
    private ReaderTicketView toReaderView(SupportTicketRow row) {
        List<TicketMessageView> messages = ticketMapper.listMessages(row.getId()).stream()
                .map(message -> new TicketMessageView(
                        message.getId(),
                        message.getAuthorRole(),
                        message.getBody(),
                        message.getCreatedAt(),
                        message.getAssistantRunId()))
                .toList();
        List<AttachmentMeta> attachments = attachmentMapper.listByTicket(row.getId()).stream()
                .map(SupportTicketService::toAttachmentMeta)
                .toList();
        String staffName =
                row.getAssignedOpsId() == null ? null : (row.getStaffName() == null ? "工作人员" : row.getStaffName());
        return new ReaderTicketView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                row.getResolution(),
                row.getResolutionNote(),
                staffName,
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getClosedAt(),
                row.getFirstResponseDueAt(),
                row.getResolveDueAt(),
                row.getFirstRespondedAt(),
                row.getFirstResponseBreachedAt(),
                row.getResolveBreachedAt(),
                row.getAssignedAt(),
                row.getSatisfaction(),
                row.getSatisfactionNote(),
                row.getRatedAt(),
                messages,
                attachments);
    }

    private static ReaderSummaryView toReaderSummary(SupportTicketRow row) {
        String staffName =
                row.getAssignedOpsId() == null ? null : (row.getStaffName() == null ? "工作人员" : row.getStaffName());
        return new ReaderSummaryView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                staffName,
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getClosedAt());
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
        Long assignedOpsId = row.getAssignedOpsId();
        String staffName = null;
        if (assignedOpsId != null) {
            staffName = row.getStaffName() == null ? "工作人员" : row.getStaffName();
            if (!opsView) {
                assignedOpsId = null;
            }
        }
        return new TicketSummaryView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                assignedOpsId,
                staffName,
                opsView ? row.getUserId() : null,
                opsView ? row.getUserEmail() : null,
                row.getPriority(),
                SupportStaffService.splitCsv(row.getTags()),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getFirstResponseDueAt(),
                row.getResolveDueAt(),
                row.getFirstResponseBreachedAt(),
                row.getResolveBreachedAt(),
                row.getRefundNo(),
                row.getEscalatedAt(),
                row.getAssignedAt(),
                row.getReopenCount());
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
    public record TicketMessageView(long id, String authorRole, String body, Instant createdAt, Long assistantRunId) {}

    /** Public metadata of one ticket attachment (content is fetched through its own download route). */
    public record AttachmentMeta(
            long id, String fileName, String contentType, Integer sizeBytes, String uploaderRole, Instant createdAt) {}

    /**
     * Reader or ops view of a ticket. Readers never see the assignee's internal user id: they only
     * see {@code staffName} ("工作人员" or the staff display name). Ops views additionally carry
     * userId/email. SLA clocks and triage fields are raw; clients render their own countdown.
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
            String staffName,
            Long userId,
            String userEmail,
            String priority,
            String prioritySource,
            List<String> tags,
            String triageRule,
            String possibleDuplicateOf,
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
            Instant escalatedAt,
            Instant assignedAt,
            Integer reopenCount,
            Integer satisfaction,
            String satisfactionNote,
            Instant ratedAt,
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
            String staffName,
            Long userId,
            String userEmail,
            String priority,
            List<String> tags,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt,
            Instant firstResponseDueAt,
            Instant resolveDueAt,
            Instant firstResponseBreachedAt,
            Instant resolveBreachedAt,
            String refundNo,
            Instant escalatedAt,
            Instant assignedAt,
            Integer reopenCount) {}

    public record TicketPage(List<TicketSummaryView> items, Long nextBeforeId) {}

    /** SUP-3: reader-facing ticket view (no internal triage / dispatch / refund fields). */
    public record ReaderTicketView(
            String ticketNo,
            String category,
            String subject,
            String status,
            String requestId,
            String orderNo,
            String resolution,
            String resolutionNote,
            String staffName,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt,
            Instant closedAt,
            Instant firstResponseDueAt,
            Instant resolveDueAt,
            Instant firstRespondedAt,
            Instant firstResponseBreachedAt,
            Instant resolveBreachedAt,
            Instant assignedAt,
            Integer satisfaction,
            String satisfactionNote,
            Instant ratedAt,
            List<TicketMessageView> messages,
            List<AttachmentMeta> attachments) {}

    /** SUP-3: reader-facing ticket list row. */
    public record ReaderSummaryView(
            String ticketNo,
            String category,
            String subject,
            String status,
            String requestId,
            String orderNo,
            String staffName,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt,
            Instant closedAt) {}

    public record ReaderTicketPage(List<ReaderSummaryView> items, Long nextBeforeId) {}
}
