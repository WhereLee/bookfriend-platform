package com.bookfriend.foundation.common.tx;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class DeadlockRetryTemplate {

    private static final Logger log = LoggerFactory.getLogger(DeadlockRetryTemplate.class);

    private final TransactionTemplate transaction;
    private final int maxAttempts;
    private final BiConsumer<String, RuntimeException> retryListener;

    public DeadlockRetryTemplate(PlatformTransactionManager transactionManager, int maxAttempts,
                                 BiConsumer<String, RuntimeException> retryListener) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryListener = retryListener == null ? (operation, error) -> { } : retryListener;
    }

    public <T> T execute(String operation, Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return work.get();
        }
        for (int attempt = 1; ; attempt++) {
            try {
                return transaction.execute(status -> work.get());
            } catch (RuntimeException error) {
                if (!isRetryable(error) || attempt >= maxAttempts) {
                    throw error;
                }
                retryListener.accept(operation, error);
                log.warn("deadlock retry operation={} attempt={}/{} error={}", operation,
                        attempt + 1, maxAttempts, error.getClass().getSimpleName());
                backoff(attempt);
            }
        }
    }

    public void executeWithoutResult(String operation, Runnable work) {
        execute(operation, () -> {
            work.run();
            return null;
        });
    }

    public static boolean isRetryable(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof PessimisticLockingFailureException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static void backoff(int attempt) {
        long delayMs = ThreadLocalRandom.current().nextLong(5L, 20L) * attempt;
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("deadlock retry interrupted", interrupted);
        }
    }
}
