package com.bookfriend.foundation.payment.refund;

import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class RefundChannelSupport {

    private static final Logger log = LoggerFactory.getLogger(RefundChannelSupport.class);

    private final RefundMapper refunds;
    private final RefundAttemptMapper attempts;
    private final RefundSuccessApplier applier;
    private final RefundMetrics metrics;
    private final RefundSettings settings;
    private final Clock clock;

    public RefundChannelSupport(RefundMapper refunds, RefundAttemptMapper attempts,
                                RefundSuccessApplier applier, RefundMetrics metrics,
                                RefundSettings settings, Clock clock) {
        this.refunds = refunds;
        this.attempts = attempts;
        this.applier = applier;
        this.metrics = metrics;
        this.settings = settings;
        this.clock = clock;
    }

    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    public String newLeaseOwner() {
        return "refund-" + UUID.randomUUID();
    }

    public String newRequestNo() {
        return "RA-" + UUID.randomUUID();
    }

    public int nextAttemptNo(String refundNo) {
        return attempts.maxAttemptNo(refundNo) + 1;
    }

    public long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    public long backoffMillis(int attemptNo) {
        return RefundChannelOutcomes.backoffMillis(attemptNo, settings.queryIntervalMs(),
                settings.queryMaxBackoffMs());
    }

    public LocalDateTime nextQueryAfterInterval(LocalDateTime now) {
        return now.plusNanos(settings.queryIntervalMs() * 1_000_000L);
    }

    public LocalDateTime nextQueryAfterBackoff(LocalDateTime now, int attemptNo) {
        return now.plusNanos(backoffMillis(attemptNo) * 1_000_000L);
    }

    public void channelCall(String operation, String result) {
        metrics.channelCall(operation, result);
    }

    public void record(String refundNo, int attemptNo, String requestNo, String operation,
                       String result, String errorMessage, long durationMs,
                       String responseSummary) {
        try {
            attempts.insert(refundNo, attemptNo, requestNo, operation, result,
                    RefundChannelOutcomes.truncate(errorMessage, 500), durationMs,
                    RefundChannelOutcomes.truncate(responseSummary, 1000), now());
        } catch (RuntimeException error) {
            log.warn("refund attempt record failed refundNo={} attemptNo={} operation={} error={}",
                    refundNo, attemptNo, operation, error.getClass().getSimpleName());
        }
    }

    public Refund applyChannelSuccess(Refund refund, String owner, ChannelRefund response,
                                      int attemptNo) {
        LocalDateTime now = now();
        LocalDateTime completedAt = response.completedAt() != null ? response.completedAt() : now;
        String channelRefundNo = response.channelRefundNo() == null
                || response.channelRefundNo().isBlank()
                ? refund.channelRefundNo() : response.channelRefundNo();
        if (attemptNo > 0) {
            refunds.bumpAttemptCount(refund.refundNo(), attemptNo);
        }
        try {
            return applier.applyRefundSuccess(refund.refundNo(), channelRefundNo, completedAt, now);
        } catch (RuntimeException error) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw error;
            }
            metrics.applyFailure();
            String message = "APPLY_FAILED: " + (error.getMessage() == null
                    ? error.getClass().getSimpleName() : error.getMessage());
            LocalDateTime retryNow = now();
            log.error("refund apply success failed refundNo={} channelRefundNo={}",
                    refund.refundNo(), channelRefundNo, error);
            int updated = refunds.markChannelSuccessPending(refund.refundNo(), channelRefundNo,
                    completedAt, RefundChannelOutcomes.truncate(message, 1000),
                    nextQueryAfterInterval(retryNow), attemptNo, retryNow);
            if (updated == 0) {
                metrics.leaseLost();
            }
            return refunds.findByRefundNo(refund.refundNo());
        }
    }

    public Refund markProcessing(Refund refund, String owner, String channelRefundNo,
                                 String channelStatus, LocalDateTime channelRequestedAt,
                                 int attemptNo) {
        LocalDateTime now = now();
        int updated = refunds.markProcessing(refund.refundNo(), owner, channelRefundNo,
                channelStatus, channelRequestedAt, nextQueryAfterInterval(now), attemptNo, now);
        if (updated == 0) {
            metrics.leaseLost();
            log.warn("refund lease lost while marking processing refundNo={}", refund.refundNo());
        } else if (refund.status() != RefundStatus.PROCESSING) {
            metrics.state(RefundStatus.PROCESSING);
        }
        return refunds.findByRefundNo(refund.refundNo());
    }

    public Refund markFailed(Refund refund, String owner, String channelRefundNo,
                             String channelStatus, String failedReason, String lastError,
                             LocalDateTime completedAt, int attemptNo) {
        LocalDateTime now = now();
        int updated = refunds.markFailed(refund.refundNo(), owner, channelRefundNo, channelStatus,
                RefundChannelOutcomes.truncate(failedReason, 500),
                RefundChannelOutcomes.truncate(lastError, 1000), completedAt, attemptNo, now);
        if (updated == 0) {
            metrics.leaseLost();
            log.warn("refund lease lost while marking failed refundNo={}", refund.refundNo());
        } else {
            metrics.state(RefundStatus.FAILED);
            log.info("refund failed refundNo={} reason={}", refund.refundNo(), failedReason);
        }
        return refunds.findByRefundNo(refund.refundNo());
    }

    public Refund markUnknownForDispatch(Refund refund, String owner, String lastError,
                                         String channelStatus, String channelRefundNo,
                                         LocalDateTime channelRequestedAt, int attemptNo,
                                         LocalDateTime nextQueryAt) {
        LocalDateTime now = now();
        boolean transition = refund.status() != RefundStatus.UNKNOWN;
        int updated = refunds.markUnknownForDispatch(refund.refundNo(), owner,
                RefundChannelOutcomes.truncate(lastError == null ? "UNKNOWN" : lastError, 1000),
                channelStatus, channelRefundNo, channelRequestedAt, nextQueryAt, attemptNo, now);
        if (updated == 0) {
            metrics.leaseLost();
            log.warn("refund lease lost while marking unknown refundNo={}", refund.refundNo());
        } else if (transition) {
            metrics.state(RefundStatus.UNKNOWN);
            metrics.unknownTransition();
        }
        log.warn("refund dispatch pending refundNo={} error={} nextQueryAt={}",
                refund.refundNo(), lastError, nextQueryAt);
        return refunds.findByRefundNo(refund.refundNo());
    }

    public Refund markQueryRetry(Refund refund, String owner, String lastError,
                                 String channelStatus, int attemptNo, LocalDateTime nextQueryAt) {
        LocalDateTime now = now();
        int updated = refunds.markQueryRetry(refund.refundNo(), owner,
                RefundChannelOutcomes.truncate(lastError == null ? "UNKNOWN" : lastError, 1000),
                channelStatus, nextQueryAt, attemptNo, now);
        if (updated == 0) {
            metrics.leaseLost();
            log.warn("refund lease lost while marking query retry refundNo={}", refund.refundNo());
        }
        log.warn("refund query pending refundNo={} status={} error={} nextQueryAt={}",
                refund.refundNo(), refund.status(), lastError, nextQueryAt);
        return refunds.findByRefundNo(refund.refundNo());
    }
}
