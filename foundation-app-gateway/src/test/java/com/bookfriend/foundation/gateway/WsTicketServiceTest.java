package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class WsTicketServiceTest {

    @Test
    void ticketIsOneTimeAndBound() {
        WsTicketService service = new WsTicketService(60);
        String ticket = service.issue(42, "s1");
        WsTicketService.Ticket consumed = service.consume(ticket);
        assertNotNull(consumed);
        assertEquals(42, consumed.userId());
        assertEquals("s1", consumed.sessionId());
        assertNull(service.consume(ticket));
    }

    @Test
    void ticketExpires() throws Exception {
        WsTicketService service = new WsTicketService(1);
        String ticket = service.issue(42, "s1");
        Thread.sleep(1200);
        assertNull(service.consume(ticket));
    }
}
