package com.bookfriend.gateway.wallet.service;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Per-user in-JVM serialization gate for wallet-mutating transactions (admission hold, settlement,
 * release). Serializing on a striped fair {@link ReentrantLock} before the transaction starts
 * prevents hundreds of same-wallet requests from each holding a Hikari connection while queued on
 * the hot wallet row lock (which exhausted the pool in 500-way same-wallet load tests), while the
 * database row lock/conditional UPDATE remains the sole authority for money correctness across
 * instances. Virtual threads waiting on ReentrantLock do not pin carrier threads.
 */
@Component
public class WalletGate {

    private static final int STRIPES = 512;
    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];

    public WalletGate() {
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new ReentrantLock(true);
        }
    }

    public <T> T call(long userId, Supplier<T> action) {
        ReentrantLock lock = lockFor(userId);
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public void run(long userId, Runnable action) {
        call(userId, () -> {
            action.run();
            return null;
        });
    }

    private ReentrantLock lockFor(long userId) {
        return locks[(int) Math.floorMod(userId, STRIPES)];
    }
}
