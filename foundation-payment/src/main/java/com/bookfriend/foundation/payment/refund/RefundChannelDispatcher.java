package com.bookfriend.foundation.payment.refund;

import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.channel.CreateRefundCommand;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RefundChannelDispatcher {

    private static final Logger log = LoggerFactory.getLogger(RefundChannelDispatcher.class);

    public static final String CHANNEL_PAYMENT_NO_MISSING = "CHANNEL_PAYMENT_NO_MISSING";
    public static final String CHANNEL_REFUND_NO_MISSING = "CHANNEL_REFUND_NO_MISSING";
    public static final String CHANNEL_REFUND_NOT_FOUND = "CHANNEL_REFUND_NOT_FOUND";
    private static final long CHANNEL_PAYMENT_MISSING_DELAY_SECONDS = 5L;

    private final RefundMapper refunds;
    private final PaymentMapper payments;
    private final PaymentChannelClient channel;
    private final RefundChannelSupport support;
    private final RefundSettings settings;

    public RefundChannelDispatcher(RefundMapper refunds, PaymentMapper payments,
                                   PaymentChannelClient channel, RefundChannelSupport support,
                                   RefundSettings settings) {
        this.refunds = refunds;
        this.payments = payments;
        this.channel = channel;
        this.support = support;
        this.settings = settings;
    }

    public Refund dispatch(String refundNo) {
        String owner = support.newLeaseOwner();
        LocalDateTime now = support.now();
        if (refunds.claimForDispatch(refundNo, owner,
                now.plusSeconds(settings.leaseSeconds()), now) == 0) {
            return refunds.findByRefundNo(refundNo);
        }
        return handleClaimed(refundNo, owner);
    }

    @Scheduled(fixedDelayString = "${bookfriend.payment.refund.dispatch-poll-ms:1000}")
    public void poll() {
        try {
            dispatchOnce();
        } catch (RuntimeException error) {
            log.warn("refund dispatch poll failed error={}", error.getClass().getSimpleName());
        }
    }

    public int dispatchOnce() {
        List<String> candidates = refunds.findDispatchCandidateRefundNos(support.now(),
                settings.batchSize());
        int processed = 0;
        for (String refundNo : candidates) {
            try {
                String owner = support.newLeaseOwner();
                LocalDateTime claimNow = support.now();
                if (refunds.claimForDispatch(refundNo, owner,
                        claimNow.plusSeconds(settings.leaseSeconds()), claimNow) == 0) {
                    continue;
                }
                handleClaimed(refundNo, owner);
                processed++;
            } catch (RuntimeException error) {
                log.error("refund dispatch failed refundNo={}", refundNo, error);
            }
        }
        return processed;
    }

    private Refund handleClaimed(String refundNo, String owner) {
        Refund refund = refunds.findByRefundNo(refundNo);
        if (refund == null) {
            log.warn("refund dispatch skipped: refund missing refundNo={}", refundNo);
            return null;
        }
        Payment payment = payments.findById(refund.paymentId());
        if (payment == null || isBlank(payment.channelPaymentNo())) {
            return markChannelPaymentMissing(refund, owner);
        }
        if (refund.status() == RefundStatus.UNKNOWN && isBlank(refund.channelRefundNo())) {
            Refund resolved = lookupByMerchantNo(refund, owner);
            if (resolved != null) {
                return resolved;
            }
            refund = refunds.findByRefundNo(refundNo);
            if (refund == null || refund.status() != RefundStatus.UNKNOWN) {
                return refund;
            }
        }
        return createAndApply(refund, payment.channelPaymentNo(), owner);
    }

    private Refund markChannelPaymentMissing(Refund refund, String owner) {
        LocalDateTime now = support.now();
        LocalDateTime nextQueryAt = now.plusSeconds(CHANNEL_PAYMENT_MISSING_DELAY_SECONDS);
        return support.markUnknownForDispatch(refund, owner, CHANNEL_PAYMENT_NO_MISSING,
                RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN, null, null, refund.attemptCount(),
                nextQueryAt);
    }

    private Refund lookupByMerchantNo(Refund refund, String owner) {
        int attemptNo = support.nextAttemptNo(refund.refundNo());
        String requestNo = support.newRequestNo();
        long started = System.nanoTime();
        ChannelRefund response = null;
        PaymentChannelException channelError = null;
        RuntimeException unexpected = null;
        try {
            response = channel.queryRefundByMerchantNo(refund.refundNo());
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
            return retryUnknown(refund, owner, errorText, RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN,
                    null, null, attemptNo);
        }
        if (unexpected != null) {
            String errorText = "UNKNOWN: " + unexpected.getClass().getSimpleName();
            support.record(refund.refundNo(), attemptNo, requestNo,
                    RefundChannelOutcomes.OPERATION_QUERY, RefundChannelOutcomes.RESULT_UNKNOWN,
                    errorText, durationMs, null);
            support.channelCall("query", RefundChannelOutcomes.RESULT_UNKNOWN);
            return retryUnknown(refund, owner, errorText, RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN,
                    null, null, attemptNo);
        }
        if (response == null) {
            support.record(refund.refundNo(), attemptNo, requestNo,
                    RefundChannelOutcomes.OPERATION_QUERY, RefundChannelOutcomes.RESULT_UNKNOWN,
                    CHANNEL_REFUND_NOT_FOUND, durationMs, "not_found");
            support.channelCall("query", RefundChannelOutcomes.RESULT_UNKNOWN);
            return null;
        }
        String result = RefundChannelOutcomes.queryResult(response);
        String attemptError = attemptError(result, response);
        support.record(refund.refundNo(), attemptNo, requestNo,
                RefundChannelOutcomes.OPERATION_QUERY, result, attemptError, durationMs,
                RefundChannelOutcomes.summarize(response));
        support.channelCall("query", result);
        return adoptChannelResponse(refund, owner, response, result, attemptNo);
    }

    private Refund adoptChannelResponse(Refund refund, String owner, ChannelRefund response,
                                        String result, int attemptNo) {
        if (RefundChannelOutcomes.RESULT_SUCCESS.equals(result)) {
            return support.applyChannelSuccess(refund, owner, response, attemptNo);
        }
        if (RefundChannelOutcomes.RESULT_PROCESSING.equals(result)) {
            if (isBlank(response.channelRefundNo())) {
                return retryUnknown(refund, owner, CHANNEL_REFUND_NO_MISSING,
                        RefundChannelOutcomes.CHANNEL_STATUS_PROCESSING, null, null, attemptNo);
            }
            LocalDateTime requestedAt = response.createdAt() != null
                    ? response.createdAt() : support.now();
            return support.markProcessing(refund, owner, response.channelRefundNo(),
                    RefundChannelOutcomes.CHANNEL_STATUS_PROCESSING, requestedAt, attemptNo);
        }
        if (RefundChannelOutcomes.RESULT_FAILED.equals(result)) {
            String failReason = RefundChannelOutcomes.failReason(response,
                    "CHANNEL_REFUND_FAILED");
            return support.markFailed(refund, owner, response.channelRefundNo(),
                    RefundChannelOutcomes.CHANNEL_STATUS_FAILED, failReason, failReason,
                    response.completedAt(), attemptNo);
        }
        String channelStatus = RefundChannelOutcomes.normalizeStatus(response.status());
        String error = "UNEXPECTED_CHANNEL_STATUS:" + channelStatus;
        return retryUnknown(refund, owner, error,
                channelStatus == null ? RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN
                        : RefundChannelOutcomes.truncate(channelStatus, 24),
                response.channelRefundNo(), support.now(), attemptNo);
    }

    private Refund createAndApply(Refund refund, String channelPaymentNo, String owner) {
        LocalDateTime requestNow = support.now();
        int attemptNo = support.nextAttemptNo(refund.refundNo());
        String requestNo = support.newRequestNo();
        long started = System.nanoTime();
        ChannelRefund response = null;
        PaymentChannelException channelError = null;
        RuntimeException unexpected = null;
        try {
            response = channel.createRefund(new CreateRefundCommand(refund.refundNo(),
                    channelPaymentNo, refund.amountCents(), refund.reason()));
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
                    RefundChannelOutcomes.OPERATION_CREATE, result, errorText, durationMs, null);
            support.channelCall("create", result);
            if (channelError.kind() == PaymentChannelException.Kind.REJECTED) {
                return support.markFailed(refund, owner, null,
                        RefundChannelOutcomes.RESULT_REJECTED, errorText, errorText, null,
                        attemptNo);
            }
            return retryUnknown(refund, owner, errorText,
                    RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN, null, requestNow, attemptNo);
        }
        if (unexpected != null) {
            String errorText = "UNKNOWN: " + unexpected.getClass().getSimpleName();
            support.record(refund.refundNo(), attemptNo, requestNo,
                    RefundChannelOutcomes.OPERATION_CREATE, RefundChannelOutcomes.RESULT_UNKNOWN,
                    errorText, durationMs, null);
            support.channelCall("create", RefundChannelOutcomes.RESULT_UNKNOWN);
            return retryUnknown(refund, owner, errorText,
                    RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN, null, requestNow, attemptNo);
        }
        if (response == null) {
            String errorText = "UNKNOWN: 支付渠道返回空响应";
            support.record(refund.refundNo(), attemptNo, requestNo,
                    RefundChannelOutcomes.OPERATION_CREATE, RefundChannelOutcomes.RESULT_UNKNOWN,
                    errorText, durationMs, null);
            support.channelCall("create", RefundChannelOutcomes.RESULT_UNKNOWN);
            return retryUnknown(refund, owner, errorText,
                    RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN, null, requestNow, attemptNo);
        }
        String result = RefundChannelOutcomes.createResult(response);
        String attemptError = attemptError(result, response);
        support.record(refund.refundNo(), attemptNo, requestNo,
                RefundChannelOutcomes.OPERATION_CREATE, result, attemptError, durationMs,
                RefundChannelOutcomes.summarize(response));
        support.channelCall("create", result);
        if (RefundChannelOutcomes.RESULT_SUCCESS.equals(result)) {
            return support.applyChannelSuccess(refund, owner, response, attemptNo);
        }
        if (RefundChannelOutcomes.RESULT_PROCESSING.equals(result)) {
            if (isBlank(response.channelRefundNo())) {
                return retryUnknown(refund, owner, CHANNEL_REFUND_NO_MISSING,
                        RefundChannelOutcomes.CHANNEL_STATUS_PROCESSING, null, requestNow,
                        attemptNo);
            }
            return support.markProcessing(refund, owner, response.channelRefundNo(),
                    RefundChannelOutcomes.CHANNEL_STATUS_PROCESSING, requestNow, attemptNo);
        }
        if (RefundChannelOutcomes.RESULT_FAILED.equals(result)) {
            String failReason = RefundChannelOutcomes.failReason(response,
                    "CHANNEL_REFUND_FAILED");
            return support.markFailed(refund, owner, response.channelRefundNo(),
                    RefundChannelOutcomes.CHANNEL_STATUS_FAILED, failReason, failReason,
                    response.completedAt(), attemptNo);
        }
        String channelStatus = RefundChannelOutcomes.normalizeStatus(response.status());
        String error = "UNEXPECTED_CHANNEL_STATUS:" + channelStatus;
        return retryUnknown(refund, owner, error,
                channelStatus == null ? RefundChannelOutcomes.CHANNEL_STATUS_UNKNOWN
                        : RefundChannelOutcomes.truncate(channelStatus, 24),
                response.channelRefundNo(), requestNow, attemptNo);
    }

    private Refund retryUnknown(Refund refund, String owner, String lastError,
                                String channelStatus, String channelRefundNo,
                                LocalDateTime channelRequestedAt, int attemptNo) {
        LocalDateTime now = support.now();
        return support.markUnknownForDispatch(refund, owner, lastError, channelStatus,
                channelRefundNo, channelRequestedAt, attemptNo,
                support.nextQueryAfterBackoff(now, attemptNo));
    }

    private static String attemptError(String result, ChannelRefund response) {
        if (RefundChannelOutcomes.RESULT_FAILED.equals(result)) {
            return RefundChannelOutcomes.failReason(response, "CHANNEL_REFUND_FAILED");
        }
        if (RefundChannelOutcomes.RESULT_UNKNOWN.equals(result)) {
            return "UNEXPECTED_CHANNEL_STATUS:" + RefundChannelOutcomes.normalizeStatus(
                    response.status());
        }
        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
