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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final int MAX_AUDIT_ROWS = 5000;
    private static final int EXCERPT_CHARS = 80;
    private static final Logger log = LoggerFactory.getLogger(SupportTimelineService.class);
    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final int MAX_PAGE_SIZE = 200;

    private final SupportTicketMapper ticketMapper;
    private final AuditTrailQuery auditTrailQuery;
    private final UserDirectory userDirectory;
    private final SupportStaffMapper staffMapper;
    private final ObjectMapper objectMapper;

    public SupportTimelineService(
            SupportTicketMapper ticketMapper,
            AuditTrailQuery auditTrailQuery,
            UserDirectory userDirectory,
            SupportStaffMapper staffMapper,
            ObjectMapper objectMapper) {
        this.ticketMapper = ticketMapper;
        this.auditTrailQuery = auditTrailQuery;
        this.userDirectory = userDirectory;
        this.staffMapper = staffMapper;
        this.objectMapper = objectMapper;
    }

    public TimelinePage forOps(String ticketNo) {
        return forOps(ticketNo, null, null);
    }

    /** D6: cursor-paginated timeline, ordered by (at, seq); default 50, max 200 per page. */
    public TimelinePage forOps(String ticketNo, String cursor, Integer limit) {
        SupportTicketRow ticket = requireTicket(ticketNo);
        BuildResult built = build(ticket, true);
        return page(built.entries(), cursor, limit, built.auditTruncated());
    }

    public TimelinePage forReader(long userId, String ticketNo) {
        return forReader(userId, ticketNo, null, null);
    }

    public TimelinePage forReader(long userId, String ticketNo, String cursor, Integer limit) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        BuildResult built = build(ticket, false);
        return page(built.entries(), cursor, limit, built.auditTruncated());
    }

    /** Applies keyset pagination over the fully ordered entries and returns the page + next cursor. */
    private TimelinePage page(List<Entry> entries, String rawCursor, Integer rawLimit, boolean auditTruncated) {
        int size = rawLimit == null ? DEFAULT_PAGE_SIZE : rawLimit;
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "limit 取值范围 1-" + MAX_PAGE_SIZE);
        }
        Cursor cursor = decodeCursor(rawCursor);
        List<Entry> remaining = new ArrayList<>();
        for (Entry entry : entries) {
            if (cursor == null || afterCursor(entry, cursor)) {
                remaining.add(entry);
            }
        }
        boolean hasMore = remaining.size() > size;
        List<Entry> pageEntries = hasMore ? remaining.subList(0, size) : remaining;
        List<TimelineItem> items =
                pageEntries.stream().map(SupportTimelineService::toItem).toList();
        String nextCursor = null;
        if (hasMore && !pageEntries.isEmpty()) {
            Entry last = pageEntries.get(pageEntries.size() - 1);
            nextCursor = encodeCursor(last);
        }
        return new TimelinePage(items, nextCursor, auditTruncated);
    }

    private static boolean afterCursor(Entry entry, Cursor cursor) {
        long atMs = entry.at() == null ? Long.MIN_VALUE : entry.at().toEpochMilli();
        return atMs > cursor.atMs() || (atMs == cursor.atMs() && entry.seq() > cursor.seq());
    }

    private static String encodeCursor(Entry entry) {
        long atMs = entry.at() == null ? Long.MIN_VALUE : entry.at().toEpochMilli();
        String raw = atMs + ":" + entry.seq();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
    }

    private Cursor decodeCursor(String rawCursor) {
        if (rawCursor == null || rawCursor.isBlank()) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(rawCursor), StandardCharsets.US_ASCII);
            String[] parts = raw.split(":");
            if (parts.length != 2) {
                throw new IllegalArgumentException("cursor shape");
            }
            return new Cursor(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
        } catch (RuntimeException e) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "cursor 无效");
        }
    }

    private static TimelineItem toItem(Entry e) {
        return new TimelineItem(e.at(), e.action(), e.label(), e.actorType(), e.actorName(), e.detail());
    }

    /** SUP-27 / D6: success is a structured JSON field check, never a substring of the payload. */
    private boolean isSuccessfulAudit(String afterJson) {
        if (afterJson == null || afterJson.isBlank()) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(afterJson);
            return node != null && "SUCCESS".equals(node.path("result").asText());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return false;
        }
    }

    private SupportTicketRow requireTicket(String ticketNo) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return ticket;
    }

    private BuildResult build(SupportTicketRow ticket, boolean opsView) {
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
        // AUTH-12: the message table is the primary source for the conversation (both sides'
        // replies with excerpts); audit rows only contribute non-message actions.
        for (SupportTicketMessageRow message : messages) {
            boolean reader = "READER".equals(message.getAuthorRole());
            if (reader) {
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
            } else {
                String actorName = opsView ? opsName(String.valueOf(message.getAuthorId())) : "工作人员";
                entries.add(new Entry(
                        seq++,
                        message.getCreatedAt(),
                        "TICKET_REPLIED",
                        "工作人员回复",
                        "OPS",
                        actorName,
                        excerpt(message.getBody())));
            }
        }

        // SUP-28: page through the audit trail by id cursor instead of reading only one capped
        // block; only when the hard safety cap is hit does the timeline report auditTruncated.
        List<AuditTrailQuery.AuditEntry> auditRows = new ArrayList<>();
        boolean auditTruncated = false;
        try {
            Long beforeId = null;
            while (auditRows.size() < MAX_AUDIT_ROWS) {
                List<AuditTrailQuery.AuditEntry> page =
                        auditTrailQuery.pageForTarget("TICKET", ticket.getTicketNo(), beforeId, AUDIT_PAGE_LIMIT);
                if (page == null || page.isEmpty()) {
                    break;
                }
                auditRows.addAll(page);
                if (page.size() < AUDIT_PAGE_LIMIT) {
                    break;
                }
                Long lastId = page.get(page.size() - 1).id();
                if (lastId == null || lastId.equals(beforeId)) {
                    break;
                }
                beforeId = lastId;
                if (auditRows.size() >= MAX_AUDIT_ROWS) {
                    auditTruncated = true;
                }
            }
        } catch (RuntimeException e) {
            // AUTH-12: an audit read failure degrades the timeline to domain facts instead of 500.
            log.warn(
                    "ticket timeline audit trail unavailable; serving message-based timeline only",
                    StructuredArguments.kv("event", "timeline_audit_degraded"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                    e);
            auditRows = List.of();
        }
        // selectPage is newest-first; reverse so tie-breaking stays chronological.
        for (int i = auditRows.size() - 1; i >= 0; i--) {
            AuditTrailQuery.AuditEntry row = auditRows.get(i);
            if (!isSuccessfulAudit(row.afterJson())) {
                continue; // failed attempts (e.g. claim conflicts) are not part of the story
            }
            String action = row.action();
            if ("TICKET_REPLIED".equals(action)) {
                continue; // already represented by the ops message row (message table is primary)
            }
            String label = opsView ? opsLabel(action) : readerLabel(action);
            if (label == null) {
                continue;
            }
            // AUTH-12: use the actor type recorded on the audit row instead of hardcoding OPS.
            String actorType = row.actorType() == null || row.actorType().isBlank() ? "OPS" : row.actorType();
            String actorName;
            if (opsView) {
                actorName = opsName(row.actorId());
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

        // SUP-28: chronological order by (created_at, source id) so ties resolve by row id.
        entries.sort(Comparator.comparing(Entry::at, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(Entry::seq));
        return new BuildResult(entries, auditTruncated);
    }

    private record BuildResult(List<Entry> entries, boolean auditTruncated) {}

    private String opsName(String raw) {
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

    /**
     * One cursor page of timeline entries; {@code nextCursor} is null when there is no more and
     * {@code auditTruncated} is true only when the safety cap on audit rows was reached (SUP-28).
     */
    public record TimelinePage(List<TimelineItem> items, String nextCursor, boolean auditTruncated) {}

    private record Cursor(long atMs, long seq) {}
}
