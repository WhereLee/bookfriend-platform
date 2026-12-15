package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class WsTicketServiceTest {

    @Test
    void ticketIsOneTimeAndBound() {
        WsTicketService service = service(60);
        String ticket = service.issue(42, "s1|with-pipe");
        WsTicketService.Ticket consumed = service.consume(ticket);
        assertNotNull(consumed);
        assertEquals(42, consumed.userId());
        assertEquals("s1|with-pipe", consumed.sessionId());
        assertNull(service.consume(ticket));
    }

    @Test
    void ticketExpires() throws Exception {
        WsTicketService service = service(1);
        String ticket = service.issue(42, "s1");
        Thread.sleep(1200);
        assertNull(service.consume(ticket));
    }

    @SuppressWarnings("unchecked")
    private static WsTicketService service(long ttlSeconds) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        Map<String, String> store = new ConcurrentHashMap<>();
        when(redis.opsForValue()).thenReturn(ops);
        doAnswer(invocation -> {
            store.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.getAndDelete(anyString())).thenAnswer(
                invocation -> store.remove(invocation.getArgument(0)));
        return new WsTicketService(redis, ttlSeconds);
    }
}
