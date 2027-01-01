package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.AuditTrailQuery;
import com.bookfriend.gateway.port.UserDirectory;
import com.bookfriend.gateway.support.mapper.SupportStaffMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportStaffRow;
import com.bookfriend.gateway.support.model.SupportTicketMessageRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Ticket timeline: merges the reader-visible facts (created / reader follow-ups / rating) with the
 * success-only audit trail ({@code @AuditLog} on ticket actions). The ops view names the acting
 * operator; the reader view hides internal dispatch/triage events and never exposes operator ids
 * or emails (staff appear as "工作人员").
 */
@Service
public class SupportTimelineService {

    private static final int AUDIT_PAGE_LIMIT = 500;
    private static final int EXCERPT_CHARS = 80;

    private final SupportTicketMapper ticketMapper;
    private final AuditTrailQuery auditTrailQuery;
    private final UserDirectory userDirectory;
    private final SupportStaffMapper staffMapper;

    public SupportTimelineService(
            SupportTicketMapper ticketMapper,
            AuditTrailQuery auditTrailQuery,
            UserDirectory userDirectory,
            SupportStaffMapper staffMapper) {
        this.ticketMapper = ticketMapper;
        this.auditTrailQuery = auditTrailQuery;
        this.userDirectory = userDirectory;
        this.staffMapper = staffMapper;
    }

    public List<TimelineItem> forOps(String ticketNo) {
        SupportTicketRow ticket = requireTicket(ticketNo);
        return build(ticket, true);
    }

    public List<TimelineItem> forReader(long userId, String ticketNo) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return build(ticket, false);
    }

    private SupportTicketRow requireTicket(String ticketNo) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return ticket;
    }

    private List<TimelineItem> build(SupportTicketRow ticket, boolean opsView) {
        List<Entry> entries = new ArrayList<>();
        long seq = 0;
        entries.add(new Entry(
                seq++,
                ticket.getCreatedAt(),
                "TICKET_CREATED",
                opsView ? "读者提交工单" : "提交工单",
                "READER",
                opsView ? "读者" : "你",
                null));

        List<SupportTicketMessageRow> messages = ticketMapper.listMessages(ticket.getId());
        long firstReaderMessageId = Long.MAX_VALUE;
        for (SupportTicketMessageRow message : messages) {
            Long messageId = message.getId();
            if ("READER".equals(message.getAuthorRole())
                    && messageId != null
                    && messageId.longValue() < firstReaderMessageId) {
                firstReaderMessageId = messageId.longValue();
            }
        }
        for (SupportTicketMessageRow message : messages) {
            if (!"READER".equals(message.getAuthorRole())) {
                continue;
            }
            Long messageId = message.getId();
            if (messageId != null && messageId.longValue() == firstReaderMessageId) {
                continue; // the opening description is represented by TICKET_CREATED
            }
            entries.add(new Entry(
                    seq++,
                    message.getCreatedAt(),
                    "READER_REPLIED",
                    opsView ? "读者补充说明" : "补充说明",
                    "READER",
                    opsView ? "读者" : "你",
                    excerpt(message.getBody())));
        }

        List<AuditTrailQuery.AuditEntry> auditRows =
                auditTrailQuery.latestForTarget("TICKET", ticket.getTicketNo(), AUDIT_PAGE_LIMIT);
        // selectPage is newest-first; reverse so tie-breaking stays chronological.
        for (int i = auditRows.size() - 1; i >= 0; i--) {
            AuditTrailQuery.AuditEntry row = auditRows.get(i);
            if (row.afterJson() == null || !row.afterJson().contains("SUCCESS")) {
                continue; // failed attempts (e.g. claim conflicts) are not part of the story
            }
            String action = row.action();
            String label = opsView ? opsLabel(action) : readerLabel(action);
            if (label == null) {
                continue;
            }
            String actorType = "OPS";
            String actorName;
            if (opsView) {
                actorName = operatorName(row);
            } else {
                actorName = "工作人员";
            }
            entries.add(new Entry(seq++, row.createdAt(), action, label, actorType, actorName, null));
        }

        if (ticket.getRatedAt() != null) {
            String detail = (Integer.valueOf(1).equals(ticket.getSatisfaction()) ? "满意" : "不满意");
            if (ticket.getSatisfactionNote() != null
                    && !ticket.getSatisfactionNote().isBlank()) {
                detail = detail + " · " + ticket.getSatisfactionNote();
            }
            entries.add(new Entry(
                    seq++,
                    ticket.getRatedAt(),
                    "TICKET_RATED",
                    opsView ? "读者评价" : "提交评价",
                    "READER",
                    opsView ? "读者" : "你",
                    detail));
        }

        entries.sort(Comparator.comparing(Entry::at, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(Entry::seq));
        return entries.stream()
                .map(e -> new TimelineItem(e.at(), e.action(), e.label(), e.actorType(), e.actorName(), e.detail()))
                .toList();
    }

    private String operatorName(AuditTrailQuery.AuditEntry row) {
        String raw = row.actorId();
        if (raw == null || raw.isBlank()) {
            return "系统";
        }
        try {
            long userId = Long.parseLong(raw);
            SupportStaffRow staff = staffMapper.selectByUserId(userId);
            if (staff != null
                    && staff.getDisplayName() != null
                    && !staff.getDisplayName().isBlank()) {
                return staff.getDisplayName();
            }
            String email = userDirectory.emailOf(userId);
            if (email != null) {
                return email;
            }
            return "运营 #" + userId;
        } catch (NumberFormatException e) {
            return "系统";
        }
    }

    private static String opsLabel(String action) {
        return switch (action) {
            case "TICKET_CLAIMED" -> "工作人员认领";
            case "TICKET_REPLIED" -> "工作人员回复";
            case "TICKET_RESOLVED" -> "给出处理结论";
            case "TICKET_CLOSED" -> "工单结案";
            case "TICKET_REFUND" -> "对关联订单发起退款";
            case "TICKET_ASSIGNED" -> "派发工单";
            case "TICKET_RELEASED" -> "退回待办池";
            case "TICKET_RETRIAGED" -> "改写分诊";
            // Represented by domain facts (created / reader reply) or not timeline-worthy.
            case "TICKET_CREATED", "TICKET_READER_REPLIED", "TICKET_ATTACHMENT_ADDED", "ASSISTANT_GENERATED" -> null;
            default -> action;
        };
    }

    /** Reader-visible subset; internal dispatch/triage actions return null. */
    private static String readerLabel(String action) {
        return switch (action) {
            case "TICKET_CLAIMED" -> "工作人员已接单";
            case "TICKET_REPLIED" -> "工作人员回复";
            case "TICKET_RESOLVED" -> "处理结论已给出";
            case "TICKET_CLOSED" -> "工单已结案";
            case "TICKET_REFUND" -> "已发起退款（原路退回）";
            default -> null;
        };
    }

    private static String excerpt(String body) {
        if (body == null) {
            return null;
        }
        String text = body.strip();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= EXCERPT_CHARS ? text : text.substring(0, EXCERPT_CHARS - 1) + "…";
    }

    private record Entry(
            long seq, Instant at, String action, String label, String actorType, String actorName, String detail) {}

    /** One timeline entry. Reader views only contain reader-safe labels and generic actor names. */
    public record TimelineItem(
            Instant at, String action, String label, String actorType, String actorName, String detail) {}
}
