package com.bookfriend.foundation.gateway;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;


@Service
public class WsTicketService {

    private static final int MAX_ENTRIES = 10_000;

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final Duration ttl;

    public WsTicketService(@Value("${bookfriend.gateway.ws-ticket-ttl-seconds:60}") long ttlSeconds) {
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    public long ttlSeconds() {
        return ttl.toSeconds();
    }

    public String issue(long userId, String sessionId) {
        purge();
        byte[] raw = new byte[24];
        random.nextBytes(raw);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        tickets.put(value, new Ticket(userId, sessionId, Instant.now().plus(ttl)));
        return value;
    }

    public Ticket consume(String value) {
        Ticket ticket = tickets.remove(value);
        if (ticket == null || Instant.now().isAfter(ticket.expiresAt())) {
            return null;
        }
        return ticket;
    }

    private void purge() {
        if (tickets.size() < MAX_ENTRIES) {
            return;
        }
        Instant now = Instant.now();
        tickets.entrySet().removeIf(entry -> now.isAfter(entry.getValue().expiresAt()));
    }

    public record Ticket(long userId, String sessionId, Instant expiresAt) {
    }
}
