package com.bookfriend.foundation.payment.refund;

import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RefundChannelQueryWorker {

    private static final Logger log = LoggerFactory.getLogger(RefundChannelQueryWorker.class);

    public static final String CHANNEL_REFUND_NOT_FOUND = "CHANNEL_REFUND_NOT_FOUND";

    private final RefundMapper refunds;
    private final PaymentChannelClient channel;
    private final RefundChannelSupport support;
    private final RefundMetrics metrics;
    private final RefundSettings settings;

    public RefundChannelQueryWorker(RefundMapper refunds, PaymentChannelClient channel,
                                    RefundChannelSupport support, RefundMetrics metrics,
                                    RefundSettings settings) {
        this.refunds = refunds;
        this.channel = channel;
        this.support = support;
        this.metrics = metrics;
        this.settings = settings;
    }

    @Scheduled(fixedDelayString = "${bookfriend.payment.refund.query-poll-ms:1000}")
    public void poll() {
        try {
            pollOnce();
        } catch (RuntimeException error) {
            log.warn("refund query poll failed error={}", error.getClass().getSimpleName());
        }
    }

    public int pollOnce() {
        try {
            List<String> candidates = refunds.findQueryCandidateRefundNos(support.now(),
                    settings.batchSize());
            int processed = 0;
            for (String refundNo : candidates) {
                try {
                    String owner = support.newLeaseOwner();
                    LocalDateTime claimNow = support.now();
                    if (refunds.claimForQuery(refundNo, owner,
                            claimNow.plusSeconds(settings.leaseSeconds()), claimNow) == 0) {
                        continue;
                    }
                    handleClaimed(refundNo, owner);
                    processed++;
                } catch (RuntimeException error) {
                    log.error("refund query failed refundNo={}", refundNo, error);
                }
            }
            return processed;
        } finally {
            refreshUnknownAged();
        }
    }

    public void refreshUnknownAged() {
        LocalDateTime cutoff = support.now().minusMinutes(settings.unknownAlertAfterMinutes());
        long count;
        try {
            count = refunds.countUnknownAged(cutoff);
        } catch (RuntimeException error) {
            log.warn("refund unknown aged refresh failed error={}",
                    error.getClass().getSimpleName());
            return;
        }
        metrics.updateUnknownAged(count);
        if (count > 0) {
            List<String> sample = List.of();
            try {
                sample = refunds.listUnknownAged(cutoff, 20);
            } catch (RuntimeException error) {
                log.warn("refund unknown aged sample failed error={}",
                        error.getClass().getSimpleName());
            }
            log.error("refund unknown alert: count={} olderThanMinutes={} sample={}", count,
                    settings.unknownAlertAfterMinutes(), sample);
        }
    }

    private Refund handleClaimed(String refundNo, String owner) {
        Refund refund = refunds.findByRefundNo(refundNo);
        if (refund == null) {
            log.warn("refund query skipped: refund missing refundNo={}", refundNo);
            return null;
        }
        if (isBlank(refund.channelRefundNo())) {
            log.warn("refund query skipped: channelRefundNo missing refundNo={}", refundNo);
            return refund;
        }
        int attemptNo = support.nextAttemptNo(refund.refundNo());
        String requestNo = support.newRequestNo();
        long started = System.nanoTime();
        ChannelRefund response = null;
        PaymentChannelException channelError = null;
        RuntimeException unexpected = null;
        try {
            response = channel.queryRefund(refund.channelRefundNo());
        } catch (PaymentChannelException error) {
            channelError = error;
        } catch (RuntimeException error) {
            unexpected = error;
        }
        long durationMs = support.elapsedMillis(started);
        if (channelError != null) {
            String result = RefundChannelOutcomes.exceptionResult(channelError);
            String errorText = RefundChannelOutcomes.errorText(channelError);
            support.record(refund.refundNo(), attemptNo, requestNo,
                    RefundChannelOutcomes.OPERATION_QUERY, result, errorText, durationMs, null);
            support.channelCall("query", result);
            return retryQuery(refund, owner, errorText, null, attemptNo);
        }
        if (unexpected != null) {
            String errorText = "UNKNOWN: " + unexpected.getClass().getSimpleName();
            support.record(refund.refundNo(), attemptNo, requestNo,
                    RefundChannelOutcomes.OPERATION_QUERY, RefundChannelOutcomes.RESULT_UNKNOWN,
                    errorText, durationMs, null);
            support.channelCall("query", RefundChannelOutcomes.RESULT_UNKNOWN);
            return retryQuery(refund, owner, errorText, null, attemptNo);
        }
        if (response == null) {
            support.record(refund.refundNo(), attemptNo, requestNo,
                    RefundChannelOutcomes.OPERATION_QUERY, RefundChannelOutcomes.RESULT_UNKNOWN,
                    CHANNEL_REFUND_NOT_FOUND, durationMs, "not_found");
            support.channelCall("query", RefundChannelOutcomes.RESULT_UNKNOWN);
            return retryQuery(refund, owner, CHANNEL_REFUND_NOT_FOUND, null, attemptNo);
        }
        String result = RefundChannelOutcomes.queryResult(response);
        String failReason = RefundChannelOutcomes.RESULT_FAILED.equals(result)
                ? RefundChannelOutcomes.failReason(response, "CHANNEL_REFUND_FAILED") : null;
        String attemptError = RefundChannelOutcomes.RESULT_FAILED.equals(result) ? failReason
                : (RefundChannelOutcomes.RESULT_UNKNOWN.equals(result)
                ? "UNEXPECTED_CHANNEL_STATUS:" + RefundChannelOutcomes.normalizeStatus(
                        response.status()) : null);
        support.record(refund.refundNo(), attemptNo, requestNo,
                RefundChannelOutcomes.OPERATION_QUERY, result, attemptError, durationMs,
                RefundChannelOutcomes.summarize(response));
        support.channelCall("query", result);
        if (RefundChannelOutcomes.RESULT_SUCCESS.equals(result)) {
            return support.applyChannelSuccess(refund, owner, response, attemptNo);
        }
        if (RefundChannelOutcomes.RESULT_PROCESSING.equals(result)) {
            String channelRefundNo = isBlank(response.channelRefundNo())
                    ? refund.channelRefundNo() : response.channelRefundNo();
            LocalDateTime requestedAt = response.createdAt() != null
                    ? response.createdAt() : null;
            return support.markProcessing(refund, owner, channelRefundNo,
                    RefundChannelOutcomes.CHANNEL_STATUS_PROCESSING, requestedAt, attemptNo);
        }
        if (RefundChannelOutcomes.RESULT_FAILED.equals(result)) {
            return support.markFailed(refund, owner, response.channelRefundNo(),
                    RefundChannelOutcomes.CHANNEL_STATUS_FAILED, failReason, failReason,
                    response.completedAt(), attemptNo);
        }
        String channelStatus = RefundChannelOutcomes.normalizeStatus(response.status());
        return retryQuery(refund, owner,
                "UNEXPECTED_CHANNEL_STATUS:" + channelStatus,
                channelStatus == null ? null : RefundChannelOutcomes.truncate(channelStatus, 24),
                attemptNo);
    }

    private Refund retryQuery(Refund refund, String owner, String lastError,
                              String channelStatus, int attemptNo) {
        LocalDateTime now = support.now();
        return support.markQueryRetry(refund, owner, lastError, channelStatus, attemptNo,
                support.nextQueryAfterBackoff(now, attemptNo));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
