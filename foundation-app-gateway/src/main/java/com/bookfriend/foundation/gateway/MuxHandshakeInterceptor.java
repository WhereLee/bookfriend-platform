package com.bookfriend.foundation.gateway;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;


@Component
public class MuxHandshakeInterceptor implements HandshakeInterceptor {

    static final String ATTR_USER_ID = "bookfriend.userId";
    static final String ATTR_SESSION_ID = "bookfriend.sessionId";

    private final WsTicketService tickets;

    public MuxHandshakeInterceptor(WsTicketService tickets) {
        this.tickets = tickets;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        String query = request.getURI().getRawQuery();
        if (query == null || query.isEmpty()) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        MultiValueMap<String, String> params;
        try {

            params = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
        } catch (IllegalArgumentException invalid) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        List<String> values = params.get("ticket");
        if (params.size() != 1 || values == null || values.size() != 1) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        String rawTicket = values.get(0);
        if (rawTicket == null || rawTicket.isEmpty()) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        String ticketValue;
        try {
            ticketValue = decodeTicketOnce(rawTicket);
        } catch (IllegalArgumentException invalidEncoding) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        WsTicketService.Ticket ticket = ticketValue.isEmpty() ? null : tickets.consume(ticketValue);
        if (ticket == null) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        attributes.put(ATTR_USER_ID, ticket.userId());
        attributes.put(ATTR_SESSION_ID, ticket.sessionId());
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) {
    }


    private static String decodeTicketOnce(String raw) {
        for (int index = 0; index < raw.length(); index++) {
            if (raw.charAt(index) == '%') {
                if (index + 2 >= raw.length()
                        || Character.digit(raw.charAt(index + 1), 16) < 0
                        || Character.digit(raw.charAt(index + 2), 16) < 0) {
                    throw new IllegalArgumentException("非法百分号编码");
                }
                index += 2;
            }
        }
        return UriUtils.decode(raw, StandardCharsets.UTF_8);
    }
}
