package com.bookfriend.foundation.core.mq;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.outbox.OutboxEvent;
import com.bookfriend.foundation.common.outbox.OutboxMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class OutboxRelayServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    @Test
    void publishesDueEventAndMarksPublished() {
        OutboxMapper outbox = mock(OutboxMapper.class);
        TradeEventPublisher publisher = mock(TradeEventPublisher.class);
        OutboxEvent event = event(1L, 0);
        when(outbox.findDue(NOW, 100)).thenReturn(List.of(event));

        OutboxRelayService relay = new OutboxRelayService(outbox, publisher,
                new SimpleMeterRegistry(), CLOCK, true, 100, 3);
        assertEquals(1, relay.runOnce());
        verify(publisher).publish(event);
        verify(outbox).markPublished(1L, NOW);
    }

    @Test
    void publishFailureSchedulesRetryAndStopsBatch() {
        OutboxMapper outbox = mock(OutboxMapper.class);
        TradeEventPublisher publisher = mock(TradeEventPublisher.class);
        OutboxEvent first = event(1L, 0);
        OutboxEvent second = event(2L, 0);
        when(outbox.findDue(NOW, 100)).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("broker down")).when(publisher).publish(any());

        OutboxRelayService relay = new OutboxRelayService(outbox, publisher,
                new SimpleMeterRegistry(), CLOCK, true, 100, 3);
        assertEquals(0, relay.runOnce());
        verify(outbox).markRetry(1L, NOW.plusSeconds(2), "broker down");
        verify(outbox, never()).markRetry(eq(2L), any(), any());
        verify(outbox, never()).markPublished(anyLong(), any());
    }

    @Test
    void publishFailureMarksDeadAtMaxAttempts() {
        OutboxMapper outbox = mock(OutboxMapper.class);
        TradeEventPublisher publisher = mock(TradeEventPublisher.class);
        OutboxEvent event = event(2L, 2);
        when(outbox.findDue(NOW, 100)).thenReturn(List.of(event));
        doThrow(new IllegalStateException("broker down")).when(publisher).publish(any());

        OutboxRelayService relay = new OutboxRelayService(outbox, publisher,
                new SimpleMeterRegistry(), CLOCK, true, 100, 3);
        assertEquals(0, relay.runOnce());
        verify(outbox).markDead(2L, "broker down");
        verify(outbox, never()).markPublished(anyLong(), any());
    }

    @Test
    void disabledRelayDoesNothing() {
        OutboxMapper outbox = mock(OutboxMapper.class);
        TradeEventPublisher publisher = mock(TradeEventPublisher.class);
        OutboxRelayService relay = new OutboxRelayService(outbox, publisher,
                new SimpleMeterRegistry(), CLOCK, false, 100, 3);
        assertEquals(0, relay.runOnce());
        verify(outbox, never()).findDue(any(), eq(100));
        assertTrue(true);
    }

    private static OutboxEvent event(long id, int attempts) {
        return new OutboxEvent(id, "order", 10L, "order.paid", "{}", "NEW", attempts, NOW, NOW);
    }
}
