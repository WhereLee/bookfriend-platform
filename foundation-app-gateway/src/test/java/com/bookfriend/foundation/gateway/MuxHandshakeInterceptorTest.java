package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketHandler;




class MuxHandshakeInterceptorTest {

    private static final WebSocketHandler NOOP_HANDLER = new WebSocketHandler() {
        @Override
        public void afterConnectionEstablished(
                org.springframework.web.socket.WebSocketSession session) {
        }

        @Override
        public void handleMessage(org.springframework.web.socket.WebSocketSession session,
                                  org.springframework.web.socket.WebSocketMessage<?> message) {
        }

        @Override
        public void handleTransportError(
                org.springframework.web.socket.WebSocketSession session, Throwable exception) {
        }

        @Override
        public void afterConnectionClosed(
                org.springframework.web.socket.WebSocketSession session,
                org.springframework.web.socket.CloseStatus closeStatus) {
        }

        @Override
        public boolean supportsPartialMessages() {
            return false;
        }
    };

    static final class RecordingTickets extends WsTicketService {
        String consumed;
        int calls;

        RecordingTickets() {
            super(org.mockito.Mockito.mock(
                    org.springframework.data.redis.core.StringRedisTemplate.class), 60);
        }

        @Override
        public Ticket consume(String value) {
            calls++;
            consumed = value;
            return new Ticket(42, "s1", java.time.Instant.now().plusSeconds(60));
        }
    }

    private record Handshake(boolean accepted, int status, RecordingTickets tickets,
                            Map<String, Object> attributes) {
    }

    private static Handshake handshake(String rawQuery) {
        RecordingTickets tickets = new RecordingTickets();
        MuxHandshakeInterceptor interceptor = new MuxHandshakeInterceptor(tickets);
        MockHttpServletRequest servletRequest = new MockHttpServletRequest("GET", "/api/remote.mux");
        if (rawQuery != null) {
            servletRequest.setQueryString(rawQuery);
        }
        ServerHttpRequest request = new ServletServerHttpRequest(servletRequest);
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ServerHttpResponse response = new ServletServerHttpResponse(servletResponse);
        Map<String, Object> attributes = new HashMap<>();
        boolean accepted = interceptor.beforeHandshake(request, response, NOOP_HANDLER, attributes);
        return new Handshake(accepted, servletResponse.getStatus(), tickets, attributes);
    }

    @Test
    void percentEncodedTicketIsDecodedExactlyOnce() {
        Handshake plusAndCjk = handshake("ticket=a%2Bb%2Bc%20%E4%B8%AD%E6%96%87");
        assertTrue(plusAndCjk.accepted());
        assertEquals("a+b+c 中文", plusAndCjk.tickets().consumed);
        assertEquals(42L, plusAndCjk.attributes().get(MuxHandshakeInterceptor.ATTR_USER_ID));
        assertEquals("s1", plusAndCjk.attributes().get(MuxHandshakeInterceptor.ATTR_SESSION_ID));


        Handshake once = handshake("ticket=%2520");
        assertTrue(once.accepted());
        assertEquals("%20", once.tickets().consumed);
    }

    @Test
    void literalPlusIsPreserved() {
        Handshake literal = handshake("ticket=abc+def");
        assertTrue(literal.accepted());
        assertEquals("abc+def", literal.tickets().consumed);
    }

    @Test
    void extraOrDuplicateParametersAreRejected() {
        Handshake extra = handshake("ticket=abc&evil=1");
        assertFalse(extra.accepted());
        assertEquals(HttpStatus.UNAUTHORIZED.value(), extra.status());
        assertEquals(0, extra.tickets().calls);

        Handshake duplicate = handshake("ticket=a&ticket=b");
        assertFalse(duplicate.accepted());
        assertEquals(0, duplicate.tickets().calls);

        Handshake wrongName = handshake("noticket=abc");
        assertFalse(wrongName.accepted());
        assertEquals(0, wrongName.tickets().calls);
    }

    @Test
    void missingOrMalformedQueryIsRejected() {
        Handshake missing = handshake(null);
        assertFalse(missing.accepted());
        assertEquals(HttpStatus.UNAUTHORIZED.value(), missing.status());
        assertNull(missing.tickets().consumed);

        Handshake empty = handshake("ticket=");
        assertFalse(empty.accepted());
        assertEquals(HttpStatus.UNAUTHORIZED.value(), empty.status());
        assertEquals(0, empty.tickets().calls);

        Handshake missingName = handshake("=abc");
        assertFalse(missingName.accepted());
        assertEquals(0, missingName.tickets().calls);
    }
}
