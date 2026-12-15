package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.domain.CallbackDelivery;
import com.bookfriend.foundation.mockpay.persistence.CallbackDeliveryMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CallbackDeliveryService {

    public record ClaimedDelivery(CallbackDelivery delivery, int attemptNumber) {
    }

    public record ClaimBatch(List<ClaimedDelivery> claimed, List<CallbackDelivery> deadOnClaim) {
    }

    private final CallbackDeliveryMapper deliveries;
    private final TransactionTemplate transaction;

    public CallbackDeliveryService(CallbackDeliveryMapper deliveries,
                                   PlatformTransactionManager transactionManager) {
        this.deliveries = deliveries;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public ClaimBatch claimDue(LocalDateTime now, int batchSize, String leaseOwner,
                               long leaseSeconds) {
        int limit = Math.max(1, batchSize);
        long lease = Math.max(1L, leaseSeconds);
        ClaimBatch batch = transaction.execute(status -> claimInTx(now, limit, leaseOwner, lease));
        return batch == null ? new ClaimBatch(List.of(), List.of()) : batch;
    }

    private ClaimBatch claimInTx(LocalDateTime now, int limit, String leaseOwner, long leaseSeconds) {
        List<CallbackDelivery> rows = deliveries.lockDue(now, limit);
        List<ClaimedDelivery> claimed = new ArrayList<>();
        List<CallbackDelivery> dead = new ArrayList<>();
        LocalDateTime lockedUntil = now.plusSeconds(leaseSeconds);
        for (CallbackDelivery row : rows) {
            int maxAttempts = Math.max(1, row.maxAttempts());
            if (row.attemptCount() >= maxAttempts) {
                if (deliveries.markDeadOnClaim(row.id(), "MAX_ATTEMPTS_EXCEEDED", now) > 0) {
                    dead.add(row);
                }
                continue;
            }
            int updated = deliveries.markProcessing(row.id(), leaseOwner, lockedUntil, now);
            if (updated > 0) {
                claimed.add(new ClaimedDelivery(row, row.attemptCount() + 1));
            }
        }
        return new ClaimBatch(claimed, dead);
    }

    public int markDelivered(long id, String leaseOwner, String signature, LocalDateTime now) {
        return deliveries.markDelivered(id, leaseOwner, signature, now);
    }

    public int markRetry(long id, String leaseOwner, LocalDateTime nextAttemptAt, String lastError,
                         String signature, LocalDateTime now) {
        return deliveries.markRetry(id, leaseOwner, nextAttemptAt, lastError, signature, now);
    }

    public int markDead(long id, String leaseOwner, String lastError, String signature,
                        LocalDateTime now) {
        return deliveries.markDead(id, leaseOwner, lastError, signature, now);
    }
}
