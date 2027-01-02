package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.notify.service.OutboundMessageService;
import com.bookfriend.gateway.port.UserDirectory;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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
    private static final int SCAN_MAX_BATCHES = 20;
    private static final int AUTO_CLOSE_MAX_BATCHES = 50;
    private static final long CLOSE_SOON_LEAD_SECONDS = 86400L;
    public static final String KIND_FIRST_RESPONSE = "FIRST_RESPONSE";
    public static final String KIND_RESOLVE = "RESOLVE";
    public static final String TEMPLATE = "SUPPORT_SLA_BREACH";
    static final int SCAN_BATCH = 100;

    private final SupportTicketMapper ticketMapper;
    private final OutboundMessageService outboundMessageService;
    private final NotificationService notificationService;
    private final UserDirectory userDirectory;
    private final GatewayMetrics metrics;
    private final SupportProperties supportProperties;
    private final TransactionTemplate requiresNew;
    private final Clock clock;

    public SupportSlaService(
            SupportTicketMapper ticketMapper,
            OutboundMessageService outboundMessageService,
            NotificationService notificationService,
            UserDirectory userDirectory,
            GatewayMetrics metrics,
            SupportProperties supportProperties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.outboundMessageService = outboundMessageService;
        this.notificationService = notificationService;
        this.userDirectory = userDirectory;
        this.metrics = metrics;
        this.supportProperties = supportProperties;
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
    }

    /**
     * Stamps every newly breached SLA clock; safe to run repeatedly and from multiple instances.
     * SUP-26: each ticket is marked (plus escalation release and alert) in its own short
     * {@code REQUIRES_NEW} transaction so one failing alert never rolls back the whole batch, and
     * both clocks are scanned in bounded batches until no overdue ticket is left.
     */
    public ScanResult scan() {
        Instant now = clock.instant();
        int firstResponse = 0;
        int resolve = 0;
        int released = 0;
        for (int batch = 0; batch < SCAN_MAX_BATCHES; batch++) {
            List<SupportTicketRow> firstOverdue = ticketMapper.listFirstResponseOverdue(now, SCAN_BATCH);
            if (firstOverdue.isEmpty()) {
                break;
            }
            int marked = 0;
            for (SupportTicketRow ticket : firstOverdue) {
                try {
                    int[] outcome = requiresNew.execute(status -> markFirstResponse(ticket, now));
                    if (outcome != null) {
                        firstResponse += outcome[0];
                        released += outcome[1];
                        marked += outcome[0];
                    }
                } catch (RuntimeException e) {
                    log.error(
                            "support sla first-response item failed",
                            StructuredArguments.kv("event", "support_ticket_sla_item_failed"),
                            StructuredArguments.kv("outcome", "failed"),
                            StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                            StructuredArguments.kv("kind", KIND_FIRST_RESPONSE),
                            e);
                }
            }
            if (firstOverdue.size() < SCAN_BATCH || marked == 0) {
                break;
            }
        }
        for (int batch = 0; batch < SCAN_MAX_BATCHES; batch++) {
            List<SupportTicketRow> resolveOverdue = ticketMapper.listResolveOverdue(now, SCAN_BATCH);
            if (resolveOverdue.isEmpty()) {
                break;
            }
            int marked = 0;
            for (SupportTicketRow ticket : resolveOverdue) {
                try {
                    int[] outcome = requiresNew.execute(status -> markResolve(ticket, now));
                    if (outcome != null) {
                        resolve += outcome[0];
                        marked += outcome[0];
                    }
                } catch (RuntimeException e) {
                    log.error(
                            "support sla resolve item failed",
                            StructuredArguments.kv("event", "support_ticket_sla_item_failed"),
                            StructuredArguments.kv("outcome", "failed"),
                            StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                            StructuredArguments.kv("kind", KIND_RESOLVE),
                            e);
                }
            }
            if (resolveOverdue.size() < SCAN_BATCH || marked == 0) {
                break;
            }
        }
        return new ScanResult(firstResponse, resolve, released);
    }

    /** One first-response breach inside its own transaction; returns {marked, released}. */
    private int[] markFirstResponse(SupportTicketRow ticket, Instant now) {
        if (ticketMapper.markFirstResponseBreached(ticket.getId(), now) != 1) {
            return new int[] {0, 0};
        }
        int released = 0;
        alert(KIND_FIRST_RESPONSE, ticket, ticket.getFirstResponseDueAt());
        // An assigned ticket that breached first response without any reply goes back to the
        // shared pool so another staff member can pick it up (staff never auto-answers).
        if (ticket.getAssignedOpsId() != null
                && SupportTicketService.STATUS_IN_PROGRESS.equals(ticket.getStatus())
                && ticketMapper.releaseEscalated(ticket.getId(), now) == 1) {
            released = 1;
            metrics.supportSlaBreached("ESCALATED_RELEASE");
            log.warn(
                    "assigned ticket released back to pool after first-response breach",
                    StructuredArguments.kv("event", "support_ticket_escalated_release"),
                    StructuredArguments.kv("outcome", "escalated"),
                    StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                    StructuredArguments.kv("previousAssignee", ticket.getAssignedOpsId()));
        }
        return new int[] {1, released};
    }

    /** One resolve breach inside its own transaction; returns {marked}. */
    private int[] markResolve(SupportTicketRow ticket, Instant now) {
        if (ticketMapper.markResolveBreached(ticket.getId(), now) != 1) {
            return new int[] {0};
        }
        alert(KIND_RESOLVE, ticket, ticket.getResolveDueAt());
        return new int[] {1};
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
        outboundMessageService.sendEmail(alertMailbox(ticket), TEMPLATE, subject, body, null);
        log.warn(
                "support ticket sla breached",
                StructuredArguments.kv("event", "support_ticket_sla_breached"),
                StructuredArguments.kv("outcome", "breached"),
                StructuredArguments.kv("ticketNo", ticket.getTicketNo()),
                StructuredArguments.kv("kind", kind),
                StructuredArguments.kv("dueAt", String.valueOf(dueAt)));
    }

    /**
     * SUP-26: route the alert to the assignee when they exist, else the category mailbox, else the
     * shared ops mailbox.
     */
    private String alertMailbox(SupportTicketRow ticket) {
        if (ticket.getAssignedOpsId() != null) {
            String assigneeEmail = userDirectory.emailOf(ticket.getAssignedOpsId());
            if (assigneeEmail != null && !assigneeEmail.isBlank()) {
                return assigneeEmail;
            }
        }
        java.util.Map<String, String> byCategory = supportProperties.getOpsAlertEmailsByCategory();
        if (byCategory != null && ticket.getCategory() != null) {
            String categoryEmail = byCategory.get(ticket.getCategory());
            if (categoryEmail != null && !categoryEmail.isBlank()) {
                return categoryEmail;
            }
        }
        return supportProperties.getOpsAlertEmail();
    }

    /** Number of tickets that newly breached each clock in one scan. */
    public record ScanResult(int firstResponse, int resolve, int released) {}
}
