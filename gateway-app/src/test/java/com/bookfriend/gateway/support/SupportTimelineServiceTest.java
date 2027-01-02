package com.bookfriend.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bookfriend.gateway.port.AuditTrailQuery;
import com.bookfriend.gateway.port.UserDirectory;
import com.bookfriend.gateway.support.mapper.SupportStaffMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketMessageRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import com.bookfriend.gateway.support.service.SupportTimelineService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** AUTH-12: timeline is message-first and degrades gracefully when the audit store is unavailable. */
class SupportTimelineServiceTest {

    @Test
    void timelineFallsBackToMessageTableWhenAuditQueryFails() {
        SupportTicketMapper ticketMapper = mock(SupportTicketMapper.class);
        AuditTrailQuery auditQuery = mock(AuditTrailQuery.class);
        UserDirectory userDirectory = mock(UserDirectory.class);
        SupportStaffMapper staffMapper = mock(SupportStaffMapper.class);

        SupportTicketRow ticket = new SupportTicketRow();
        ticket.setId(1L);
        ticket.setTicketNo("btk_degraded1");
        ticket.setUserId(7L);
        ticket.setCreatedAt(Instant.parse("2027-01-01T00:00:00Z"));
        when(ticketMapper.selectByTicketNo("btk_degraded1")).thenReturn(ticket);

        SupportTicketMessageRow opening = new SupportTicketMessageRow();
        opening.setId(10L);
        opening.setAuthorRole("READER");
        opening.setAuthorId(7L);
        opening.setBody("扣费不对");
        opening.setCreatedAt(Instant.parse("2027-01-01T00:00:01Z"));
        SupportTicketMessageRow reply = new SupportTicketMessageRow();
        reply.setId(11L);
        reply.setAuthorRole("OPS");
        reply.setAuthorId(99L);
        reply.setBody("已核对并处理");
        reply.setCreatedAt(Instant.parse("2027-01-01T00:10:00Z"));
        when(ticketMapper.listMessages(1L)).thenReturn(List.of(opening, reply));

        when(auditQuery.pageForTarget(
                        eq("TICKET"), eq("btk_degraded1"), org.mockito.ArgumentMatchers.isNull(), anyInt()))
                .thenThrow(new IllegalStateException("audit store down"));

        SupportTimelineService service =
                new SupportTimelineService(ticketMapper, auditQuery, userDirectory, staffMapper, new ObjectMapper());
        SupportTimelineService.TimelinePage page = service.forOps("btk_degraded1");

        assertThat(page.items())
                .extracting(SupportTimelineService.TimelineItem::action)
                .containsExactly("TICKET_CREATED", "TICKET_REPLIED");
        assertThat(page.items().get(1).detail()).isEqualTo("已核对并处理");
        assertThat(page.nextCursor()).isNull();
    }
}
