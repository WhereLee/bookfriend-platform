package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.notify.service.OutboundMessageService;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SLA clocks for support tickets. Deadlines are stamped on the ticket at creation; this service
 * scans for unclaimed breaches (first response not sent in time, or resolution overdue), stamps
 * the breach once (conditional UPDATE makes concurrent scans harmless) and raises a mock email
 * alert to the ops mailbox plus a metric. It never changes ticket status and never moves money.
 */
@Service
public class SupportSlaService {

    private static final Logger log = LoggerFactory.getLogger(SupportSlaService.class);
    private static final int AUTO_CLOSE_BATCH = 200;
    private static final int AUTO_CLOSE_MAX_BATCHES = 50;
    private static final long CLOSE_SOON_LEAD_SECONDS = 86400L;
    public static final String KIND_FIRST_RESPONSE = "FIRST_RESPONSE";
    public static final String KIND_RESOLVE = "RESOLVE";
    public static final String TEMPLATE = "SUPPORT_SLA_BREACH";
    static final int SCAN_BATCH = 100;

    private final SupportTicketMapper ticketMapper;
    private final OutboundMessageService outboundMessageService;
    private final NotificationService notificationService;
    private final GatewayMetrics metrics;
    private final SupportProperties supportProperties;
    private final Clock clock;

    public SupportSlaService(
            SupportTicketMapper ticketMapper,
            OutboundMessageService outboundMessageService,
            NotificationService notificationService,
            GatewayMetrics metrics,
            SupportProperties supportProperties,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.outboundMessageService = outboundMessageService;
        this.notificationService = notificationService;
        this.metrics = metrics;
        this.supportProperties = supportProperties;
        this.clock = clock;
    }

    /** Stamps every newly breached SLA clock; safe to run repeatedly and from multiple instances. */
    @Transactional(rollbackFor = Exception.class)
    public ScanResult scan() {
        Instant now = clock.instant();
        int firstResponse = 0;
        int resolve = 0;
        int released = 0;
        List<SupportTicketRow> firstOverdue = ticketMapper.listFirstResponseOverdue(now, SCAN_BATCH);
        for (SupportTicketRow ticket : firstOverdue) {
            if (ticketMapper.markFirstResponseBreached(ticket.getId(), now) == 1) {
                firstResponse++;
                alert(KIND_FIRST_RESPONSE, ticket, ticket.getFirstResponseDueAt());
                // An assigned ticket that breached first response without any reply goes back to
                // the shared pool so another staff member can pick it up (staff never auto-answers).
                if (ticket.getAssignedOpsId() != null
                        && SupportTicketService.STATUS_IN_PROGRESS.equals(ticket.getStatus())
                        && ticketMapper.releaseEscalated(ticket.getId(), now) == 1) {
                    released++;
                    metrics.supportSlaBreached("ESCALATED_RELEASE");
                    log.warn(
                            "assigned ticket released back to pool after first-response breach",
                            StructuredArguments.kv("event", "support_ticket_escalated_release"),
                            StructuredArguments.kv("outcome", "escalated"),
                            StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                            StructuredArguments.kv("previousAssignee", ticket.getAssignedOpsId()));
                }
            }
        }
        List<SupportTicketRow> resolveOverdue = ticketMapper.listResolveOverdue(now, SCAN_BATCH);
        for (SupportTicketRow ticket : resolveOverdue) {
            if (ticketMapper.markResolveBreached(ticket.getId(), now) == 1) {
                resolve++;
                alert(KIND_RESOLVE, ticket, ticket.getResolveDueAt());
            }
        }
        return new ScanResult(firstResponse, resolve, released);
    }

    /**
     * SUP-10: sends a {@code TICKET_CLOSE_SOON} in-app notice to the reader 24h before a resolved
     * ticket is auto-closed. The {@code close_reminder_at} marker makes it once per resolve cycle.
     */
    @Transactional(rollbackFor = Exception.class)
    public int remindCloseSoon() {
        Instant now = clock.instant();
        long autoCloseSeconds = supportProperties.getAutoCloseDays() * 86400L;
        Instant closeCutoff = now.minusSeconds(autoCloseSeconds);
        Instant remindBefore = now.minusSeconds(Math.max(0L, autoCloseSeconds - CLOSE_SOON_LEAD_SECONDS));
        int reminded = 0;
        for (int batch = 0; batch < AUTO_CLOSE_MAX_BATCHES; batch++) {
            List<SupportTicketRow> due = ticketMapper.listCloseSoon(remindBefore, closeCutoff, AUTO_CLOSE_BATCH);
            if (due.isEmpty()) {
                break;
            }
            for (SupportTicketRow ticket : due) {
                if (ticketMapper.markCloseReminder(ticket.getId(), now) == 1) {
                    reminded++;
                    notificationService.ticketCloseSoon(
                            ticket.getId(),
                            ticket.getUserId(),
                            ticket.getTicketNo(),
                            supportProperties.getAutoCloseDays());
                }
            }
            if (due.size() < AUTO_CLOSE_BATCH) {
                break;
            }
        }
        if (reminded > 0) {
            log.info(
                    "resolved tickets reminded before auto close",
                    StructuredArguments.kv("event", "support_ticket_close_soon_reminded"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("reminded", reminded));
        }
        return reminded;
    }

    /** Auto-closes RESOLVED tickets the reader did not follow up within {@code auto-close-days}. */
    @Transactional(rollbackFor = Exception.class)
    public int autoCloseResolved() {
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(supportProperties.getAutoCloseDays() * 86400L);
        // SUP-10: close in bounded batches so a large backlog never holds one long table lock.
        int closed = 0;
        for (int batch = 0; batch < AUTO_CLOSE_MAX_BATCHES; batch++) {
            int affected = ticketMapper.closeResolvedBefore(cutoff, now, AUTO_CLOSE_BATCH);
            closed += affected;
            if (affected < AUTO_CLOSE_BATCH) {
                break;
            }
        }
        if (closed > 0) {
            log.info(
                    "resolved tickets auto closed",
                    StructuredArguments.kv("event", "support_ticket_auto_closed"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("closed", closed),
                    StructuredArguments.kv("cutoff", cutoff.toString()));
        }
        return closed;
    }

    private void alert(String kind, SupportTicketRow ticket, Instant dueAt) {
        metrics.supportSlaBreached(kind);
        String subject = "[" + kind + "] 工单 " + ticket.getTicketNo() + " 已超时";
        String body = "工单 " + ticket.getTicketNo()
                + "（类别 " + ticket.getCategory() + "，状态 " + ticket.getStatus() + "）"
                + "的" + (KIND_FIRST_RESPONSE.equals(kind) ? "首次响应" : "解决")
                + "时限已于 " + dueAt + " 到期，标题：" + ticket.getSubject();
        outboundMessageService.sendEmail(supportProperties.getOpsAlertEmail(), TEMPLATE, subject, body, null);
        log.warn(
                "support ticket sla breached",
                StructuredArguments.kv("event", "support_ticket_sla_breached"),
                StructuredArguments.kv("outcome", "breached"),
                StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                StructuredArguments.kv("kind", kind),
                StructuredArguments.kv("dueAt", String.valueOf(dueAt)));
    }

    /** Number of tickets that newly breached each clock in one scan. */
    public record ScanResult(int firstResponse, int resolve, int released) {}
}
