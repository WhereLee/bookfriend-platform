package com.bookfriend.foundation.common.tx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class DeadlockRetryTemplateTest {

    @Test
    void retriesDeadlockInFreshTransactionAndSucceeds() {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger retries = new AtomicInteger();
        DeadlockRetryTemplate retry = new DeadlockRetryTemplate(tx, 3,
                (operation, error) -> retries.incrementAndGet());

        String result = retry.execute("test", () -> {
            if (attempts.getAndIncrement() == 0) {
                throw new DeadlockLoserDataAccessException("deadlock", new RuntimeException());
            }
            return "ok";
        });

        assertEquals("ok", result);
        assertEquals(2, attempts.get());
        assertEquals(1, retries.get());
        verify(tx, times(2)).getTransaction(any());
        verify(tx, times(1)).rollback(any());
        verify(tx, times(1)).commit(any());
    }

    @Test
    void stopsAfterMaxAttemptsAndDoesNotRetryBusinessErrors() {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        AtomicInteger retries = new AtomicInteger();
        DeadlockRetryTemplate retry = new DeadlockRetryTemplate(tx, 3,
                (operation, error) -> retries.incrementAndGet());

        assertThrows(DeadlockLoserDataAccessException.class, () -> retry.execute("test", () -> {
            throw new DeadlockLoserDataAccessException("deadlock", new RuntimeException());
        }));
        assertEquals(2, retries.get());

        AtomicInteger calls = new AtomicInteger();
        assertThrows(IllegalArgumentException.class, () -> retry.execute("test", () -> {
            calls.incrementAndGet();
            throw new IllegalArgumentException("bad input");
        }));
        assertEquals(1, calls.get());
    }
}
