package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.SupportProperties;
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
    public static final String KIND_FIRST_RESPONSE = "FIRST_RESPONSE";
    public static final String KIND_RESOLVE = "RESOLVE";
    public static final String TEMPLATE = "SUPPORT_SLA_BREACH";
    static final int SCAN_BATCH = 100;

    private final SupportTicketMapper ticketMapper;
    private final OutboundMessageService outboundMessageService;
    private final GatewayMetrics metrics;
    private final SupportProperties supportProperties;
    private final Clock clock;

    public SupportSlaService(
            SupportTicketMapper ticketMapper,
            OutboundMessageService outboundMessageService,
            GatewayMetrics metrics,
            SupportProperties supportProperties,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.outboundMessageService = outboundMessageService;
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
        List<SupportTicketRow> firstOverdue = ticketMapper.listFirstResponseOverdue(now, SCAN_BATCH);
        for (SupportTicketRow ticket : firstOverdue) {
            if (ticketMapper.markFirstResponseBreached(ticket.getId(), now) == 1) {
                firstResponse++;
                alert(KIND_FIRST_RESPONSE, ticket, ticket.getFirstResponseDueAt());
            }
        }
        List<SupportTicketRow> resolveOverdue = ticketMapper.listResolveOverdue(now, SCAN_BATCH);
        for (SupportTicketRow ticket : resolveOverdue) {
            if (ticketMapper.markResolveBreached(ticket.getId(), now) == 1) {
                resolve++;
                alert(KIND_RESOLVE, ticket, ticket.getResolveDueAt());
            }
        }
        return new ScanResult(firstResponse, resolve);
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
    public record ScanResult(int firstResponse, int resolve) {}
}
