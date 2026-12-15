package com.bookfriend.foundation.payment.callback;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import com.bookfriend.foundation.payment.service.PaymentService;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class PaymentCallbackInboxWorker {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackInboxWorker.class);
    private static final int MAX_ERROR_LENGTH = 1000;

    private final PaymentCallbackMapper callbacks;
    private final PaymentService payments;
    private final PaymentCallbackInboxHooks hooks;
    private final PaymentCallbackInboxMetrics metrics;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final String callbackSecret;
    private final int batchSize;
    private final long leaseSeconds;
    private final int maxAttempts;
    private final long retryBaseMs;
    private final long retryMaxMs;

    public PaymentCallbackInboxWorker(
            PaymentCallbackMapper callbacks, PaymentService payments,
            PaymentCallbackInboxHooks hooks, PaymentCallbackInboxMetrics metrics,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${bookfriend.payment.callback.batch-size:50}") int batchSize,
            @Value("${bookfriend.payment.callback.lease-seconds:30}") long leaseSeconds,
            @Value("${bookfriend.payment.callback.max-attempts:5}") int maxAttempts,
            @Value("${bookfriend.payment.callback.retry-base-ms:1000}") long retryBaseMs,
            @Value("${bookfriend.payment.callback.retry-max-ms:60000}") long retryMaxMs,
            @Value("${bookfriend.payment.mock-callback.secret:}") String callbackSecret) {
        this.callbacks = callbacks;
        this.payments = payments;
        this.hooks = hooks;
        this.metrics = metrics;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.callbackSecret = callbackSecret == null ? "" : callbackSecret;
        this.batchSize = Math.max(1, batchSize);
        this.leaseSeconds = Math.max(1L, leaseSeconds);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryBaseMs = Math.max(0L, retryBaseMs);
        this.retryMaxMs = Math.max(this.retryBaseMs, retryMaxMs);
    }

    @Scheduled(fixedDelayString = "${bookfriend.payment.callback.poll-ms:250}")
    public void poll() {
        try {
            pollOnce();
        } catch (RuntimeException error) {
            log.warn("payment callback inbox poll failed error={}",
                    error.getClass().getSimpleName());
        }
    }

    public int pollOnce() {
        LocalDateTime now = LocalDateTime.now(clock);
        String leaseOwner = "inbox-" + UUID.randomUUID();
        ClaimBatch claimed = claim(now, leaseOwner);
        if (claimed.leaseExpiredDead() > 0) {
            metrics.dead(claimed.leaseExpiredDead());
            log.warn("payment callback inbox lease expired records marked DEAD count={}",
                    claimed.leaseExpiredDead());
        }
        int processed = 0;
        for (ClaimedCallback candidate : claimed.callbacks()) {
            processed += handle(candidate, leaseOwner);
        }
        metrics.refreshGauges();
        return processed;
    }

    private ClaimBatch claim(LocalDateTime now, String leaseOwner) {
        ClaimBatch batch = transaction.execute(status -> {
            List<PaymentCallbackRecord> candidates = callbacks.lockClaimCandidates(now, batchSize);
            List<ClaimedCallback> claimed = new ArrayList<>();
            int leaseExpiredDead = 0;
            LocalDateTime lockedUntil = now.plusSeconds(leaseSeconds);
            for (PaymentCallbackRecord candidate : candidates) {
                int attemptCount = candidate.attemptCount();
                if ("PROCESSING".equals(candidate.status()) && attemptCount >= maxAttempts) {
                    if (callbacks.markLeaseExpiredDead(candidate.id(), now) > 0) {
                        leaseExpiredDead++;
                    }
                    continue;
                }
                if (callbacks.claim(candidate.id(), leaseOwner, lockedUntil, now) > 0) {
                    claimed.add(new ClaimedCallback(candidate.id(), attemptCount + 1));
                }
            }
            return new ClaimBatch(claimed, leaseExpiredDead);
        });
        return batch == null ? new ClaimBatch(List.of(), 0) : batch;
    }

    private int handle(ClaimedCallback candidate, String leaseOwner) {
        try {
            hooks.afterClaim(candidate.id(), leaseOwner);
        } catch (RuntimeException error) {
            log.warn("payment callback hook afterClaim failed id={} error={}", candidate.id(),
                    error.getClass().getSimpleName());
            return 0;
        }
        ProcessOutcome outcome;
        try {
            outcome = process(candidate.id(), leaseOwner);
        } catch (PaymentCallbackExceptions.LeaseLostException lost) {
            log.info("payment callback lease lost id={}", candidate.id());
            return 0;
        } catch (RuntimeException error) {
            recordFailure(candidate, leaseOwner, error);
            return 0;
        }
        if (outcome == ProcessOutcome.PROCESSED) {
            metrics.processed();
            return 1;
        }
        return 0;
    }

    private ProcessOutcome process(long callbackId, String leaseOwner) {
        ProcessOutcome outcome = transaction.execute(status -> {
            PaymentCallbackRecord record = callbacks.lockById(callbackId);
            if (record == null || !"PROCESSING".equals(record.status())
                    || !Objects.equals(leaseOwner, record.leaseOwner())) {
                return ProcessOutcome.SKIPPED;
            }
            verifyRecord(record);
            hooks.beforeApply(record.id());
            payments.applyVerifiedCallback(record);
            hooks.afterApply(record.id());
            int updated = callbacks.markProcessed(record.id(), leaseOwner,
                    LocalDateTime.now(clock));
            if (updated == 0) {
                throw new PaymentCallbackExceptions.LeaseLostException("回调租约已丢失");
            }
            return ProcessOutcome.PROCESSED;
        });
        return outcome == null ? ProcessOutcome.SKIPPED : outcome;
    }

    private void verifyRecord(PaymentCallbackRecord record) {
        if (!record.verified()) {
            throw new PaymentCallbackExceptions.PayloadIntegrityException("未验签的回调记录不允许处理");
        }
        byte[] rawPayload = record.rawPayload();
        if (rawPayload == null) {
            throw new PaymentCallbackExceptions.PayloadIntegrityException("回调原始负载缺失");
        }
        if (!Objects.equals(record.payloadSha256(),
                PaymentChannelProtocol.sha256Hex(rawPayload))) {
            throw new PaymentCallbackExceptions.PayloadIntegrityException("回调负载摘要不一致");
        }
        if (record.signatureTimestamp() == null || record.signatureNonce() == null
                || record.signature() == null || record.signature().isBlank()) {
            throw new PaymentCallbackExceptions.PayloadIntegrityException("回调签名信息缺失");
        }
        boolean valid = HmacSigner.verify(callbackSecret, "POST",
                PaymentChannelProtocol.CALLBACK_PATH,
                String.valueOf(record.signatureTimestamp()), record.signatureNonce(), rawPayload,
                record.signature());
        if (!valid) {
            throw new PaymentCallbackExceptions.PayloadIntegrityException("回调签名重验失败");
        }
    }

    private void recordFailure(ClaimedCallback candidate, String leaseOwner, RuntimeException error) {
        String lastError = truncateError(error);
        LocalDateTime now = LocalDateTime.now(clock);
        try {
            if (candidate.attemptCount() >= maxAttempts) {
                FailureOutcome outcome = transaction.execute(status ->
                        callbacks.markDead(candidate.id(), leaseOwner, lastError, now) > 0
                                ? FailureOutcome.DEAD : FailureOutcome.LEASE_LOST);
                if (outcome == FailureOutcome.DEAD) {
                    metrics.dead();
                    log.warn("payment callback inbox record marked DEAD id={} attempts={}",
                            candidate.id(), candidate.attemptCount());
                }
                return;
            }
            LocalDateTime nextAttemptAt = now.plus(
                    Duration.ofMillis(retryDelayMs(candidate.attemptCount())));
            FailureOutcome outcome = transaction.execute(status ->
                    callbacks.markRetry(candidate.id(), leaseOwner, lastError, nextAttemptAt, now)
                            > 0 ? FailureOutcome.RETRY : FailureOutcome.LEASE_LOST);
            if (outcome == FailureOutcome.RETRY) {
                metrics.retry();
            }
        } catch (RuntimeException failureError) {
            log.warn("payment callback inbox failure record failed id={} error={}",
                    candidate.id(), failureError.getClass().getSimpleName());
        }
    }

    private long retryDelayMs(int attemptCount) {
        long delay = retryBaseMs;
        for (int attempt = 1; attempt < attemptCount && delay < retryMaxMs; attempt++) {
            delay = Math.min(delay * 2L, retryMaxMs);
        }
        return Math.min(delay, retryMaxMs);
    }

    private static String truncateError(RuntimeException error) {
        String message = error.getMessage();
        String text = error.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
        return text.length() > MAX_ERROR_LENGTH ? text.substring(0, MAX_ERROR_LENGTH) : text;
    }

    private enum ProcessOutcome {
        PROCESSED,
        SKIPPED
    }

    private enum FailureOutcome {
        DEAD,
        RETRY,
        LEASE_LOST
    }

    private record ClaimedCallback(long id, int attemptCount) {
    }

    private record ClaimBatch(List<ClaimedCallback> callbacks, int leaseExpiredDead) {
    }
}
