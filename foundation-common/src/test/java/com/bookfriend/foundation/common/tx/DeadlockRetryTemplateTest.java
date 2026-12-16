package com.bookfriend.foundation.common.tx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class DeadlockRetryTemplateTest {

    @Test
    void retriesDeadlockTransactionAndCountsListener() {
        PlatformTransactionManager transactions = transactionManager();
        List<String> retried = new ArrayList<>();
        DeadlockRetryTemplate retry = new DeadlockRetryTemplate(transactions, 3,
                (operation, error) -> retried.add(operation));
        AtomicInteger attempts = new AtomicInteger();

        String result = retry.execute("payment.confirm", () -> {
            if (attempts.incrementAndGet() == 1) {
                throw deadlock();
            }
            return "ok";
        });

        assertEquals("ok", result);
        assertEquals(2, attempts.get());
        assertEquals(List.of("payment.confirm"), retried);
        verify(transactions, times(2)).getTransaction(any());
        verify(transactions, times(1)).rollback(any(TransactionStatus.class));
        verify(transactions, times(1)).commit(any(TransactionStatus.class));
    }

    @Test
    void stopsAfterMaxAttemptsAndRethrowsDeadlock() {
        PlatformTransactionManager transactions = transactionManager();
        List<String> retried = new ArrayList<>();
        DeadlockRetryTemplate retry = new DeadlockRetryTemplate(transactions, 2,
                (operation, error) -> retried.add(operation));
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(DeadlockLoserDataAccessException.class, () -> retry.execute("quota.settle", () -> {
            attempts.incrementAndGet();
            throw deadlock();
        }));

        assertEquals(2, attempts.get());
        assertEquals(List.of("quota.settle"), retried);
        verify(transactions, times(2)).rollback(any(TransactionStatus.class));
    }

    @Test
    void doesNotRetryNonRetryableFailure() {
        PlatformTransactionManager transactions = transactionManager();
        List<String> retried = new ArrayList<>();
        DeadlockRetryTemplate retry = new DeadlockRetryTemplate(transactions, 3,
                (operation, error) -> retried.add(operation));
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> retry.execute("quota.reserve", () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("business failure");
        }));

        assertEquals(1, attempts.get());
        assertEquals(List.of(), retried);
        verify(transactions, times(1)).rollback(any(TransactionStatus.class));
    }

    private static PlatformTransactionManager transactionManager() {
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        return transactions;
    }

    private static DeadlockLoserDataAccessException deadlock() {
        return new DeadlockLoserDataAccessException("deadlock", new SQLException("1213", "40001", 1213));
    }
}
