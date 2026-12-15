package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.domain.ChannelPaymentStatus;
import com.bookfriend.foundation.mockpay.domain.ChannelRefund;
import com.bookfriend.foundation.mockpay.domain.ChannelRefundStatus;
import com.bookfriend.foundation.mockpay.domain.RefundResult;
import com.bookfriend.foundation.mockpay.domain.RefundStateMachine;
import com.bookfriend.foundation.mockpay.persistence.ChannelPaymentMapper;
import com.bookfriend.foundation.mockpay.persistence.ChannelRefundMapper;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import com.bookfriend.foundation.mockpay.web.ChannelApiException;
import com.bookfriend.foundation.mockpay.web.dto.CompleteRefundRequest;
import com.bookfriend.foundation.mockpay.web.dto.CreateRefundRequest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ChannelRefundService {

    private static final Logger log = LoggerFactory.getLogger(ChannelRefundService.class);
    private static final int MAX_MERCHANT_NO_LENGTH = 64;
    private static final int MAX_REASON_LENGTH = 500;
    private static final int DUE_AUTO_BATCH = 100;
    private static final String DEFAULT_FAIL_REASON = "REFUND_FAILED";

    private final ChannelRefundMapper refunds;
    private final ChannelPaymentMapper payments;
    private final ChannelProperties properties;
    private final MockPayTestControl testControl;
    private final MockPayMetrics metrics;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public ChannelRefundService(ChannelRefundMapper refunds, ChannelPaymentMapper payments,
                                ChannelProperties properties, MockPayTestControl testControl,
                                MockPayMetrics metrics,
                                PlatformTransactionManager transactionManager, Clock clock) {
        this.refunds = refunds;
        this.payments = payments;
        this.properties = properties;
        this.testControl = testControl;
        this.metrics = metrics;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public RefundCreation create(CreateRefundRequest request) {
        ValidatedRefund input = validateCreate(request);
        RefundCreation result;
        try {
            result = transaction.execute(status -> createInTx(input));
        } catch (DuplicateKeyException duplicate) {
            ChannelRefund existing = refunds.findByMerchantRefundNo(input.merchantRefundNo());
            if (existing == null) {
                throw ChannelApiException.stateConflict("退款单创建冲突，请重试");
            }
            result = replay(existing, input);
        }
        if (result == null) {
            throw ChannelApiException.stateConflict("退款单创建冲突，请重试");
        }
        if (result.created()) {
            metrics.refund("created");
        }
        return result;
    }

    public ChannelRefund complete(String channelRefundNo, CompleteRefundRequest request) {
        if (request == null) {
            throw ChannelApiException.validation("请求体不能为空");
        }
        RefundResult result;
        try {
            result = RefundResult.parse(request.result());
        } catch (IllegalArgumentException error) {
            throw ChannelApiException.validation(error.getMessage());
        }
        String reason = normalizeReason(request.reason());
        RefundCompletion completion = transaction.execute(
                status -> completeInTx(channelRefundNo, result, reason));
        if (completion == null) {
            throw ChannelApiException.stateConflict("退款单状态更新冲突，请重试");
        }
        if (completion.metricEvent() != null) {
            metrics.refund(completion.metricEvent());
        }
        return completion.refund();
    }

    public ChannelRefund get(String channelRefundNo) {
        ChannelRefund refund = refunds.findByChannelRefundNo(channelRefundNo);
        if (refund == null) {
            throw ChannelApiException.notFound("退款单不存在");
        }
        return refund;
    }

    public ChannelRefund getByMerchant(String merchantRefundNo) {
        ChannelRefund refund = refunds.findByMerchantRefundNo(merchantRefundNo);
        if (refund == null) {
            throw ChannelApiException.notFound("退款单不存在");
        }
        return refund;
    }

    public int completeDueAuto() {
        LocalDateTime now = ChannelTime.now(clock);
        List<ChannelRefund> due = refunds.findDueAuto(now, DUE_AUTO_BATCH);
        int completed = 0;
        for (ChannelRefund candidate : due) {
            RefundCompletion completion = transaction.execute(
                    status -> completeAutoInTx(candidate.channelRefundNo()));
            if (completion != null && completion.metricEvent() != null) {
                metrics.refund(completion.metricEvent());
                completed++;
            }
        }
        if (completed > 0) {
            log.info("mockpay auto completed {} refunds", completed);
        }
        return completed;
    }

    private RefundCreation createInTx(ValidatedRefund input) {
        LocalDateTime now = ChannelTime.now(clock);
        ChannelRefund existing = refunds.findByMerchantRefundNo(input.merchantRefundNo());
        if (existing != null) {
            return replay(existing, input);
        }
        ChannelPayment payment = payments.lockByChannelPaymentNo(input.channelPaymentNo());
        if (payment == null) {
            throw ChannelApiException.notFound("支付单不存在");
        }
        if (payment.status() != ChannelPaymentStatus.PAID) {
            throw ChannelApiException.stateConflict("支付单未支付成功，不能退款");
        }
        ChannelRefund raced = refunds.lockByMerchantRefundNo(input.merchantRefundNo());
        if (raced != null) {
            return replay(raced, input);
        }
        List<ChannelRefund> existingRefunds = refunds.lockByPayment(input.channelPaymentNo());
        long notFailed = existingRefunds.stream()
                .filter(refund -> refund.status() != ChannelRefundStatus.FAILED)
                .mapToLong(ChannelRefund::amountCents)
                .sum();
        if (notFailed + input.amountCents() > payment.amountCents()) {
            throw ChannelApiException.stateConflict("退款金额超过支付金额");
        }
        boolean autoComplete = properties.getRefund().isAutoComplete()
                && testControl.isAutoCompleteRefunds();
        LocalDateTime autoCompleteAt = null;
        RefundResult plannedOutcome = null;
        if (autoComplete) {
            long delayMillis = Math.max(0, testControl.refundCompletionDelayMillis());
            autoCompleteAt = now.plusNanos(delayMillis * 1_000_000L);
            plannedOutcome = testControl.claimNextRefundOutcome();
        }
        String channelRefundNo = "MREF-" + newId();
        if (plannedOutcome == RefundResult.FAILED) {
            testControl.bindRefundOutcome(channelRefundNo, RefundResult.FAILED);
        }
        refunds.insert(channelRefundNo, input.merchantRefundNo(), input.channelPaymentNo(),
                input.amountCents(), input.reason(), autoCompleteAt, now);
        ChannelRefund created = refunds.findByChannelRefundNo(channelRefundNo);
        if (created == null) {
            throw new IllegalStateException("退款单创建后未能读取");
        }
        return new RefundCreation(created, true);
    }

    private RefundCreation replay(ChannelRefund existing, ValidatedRefund input) {
        if (!existing.channelPaymentNo().equals(input.channelPaymentNo())
                || existing.amountCents() != input.amountCents()
                || !Objects.equals(existing.reason(), input.reason())) {
            throw ChannelApiException.idempotencyConflict("幂等键冲突：退款单参数不一致");
        }
        return new RefundCreation(existing, false);
    }

    private RefundCompletion completeInTx(String channelRefundNo, RefundResult result,
                                          String reason) {
        LocalDateTime now = ChannelTime.now(clock);
        ChannelRefund locked = refunds.lockByChannelRefundNo(channelRefundNo);
        if (locked == null) {
            throw ChannelApiException.notFound("退款单不存在");
        }
        RefundStateMachine.Decision decision = RefundStateMachine.decide(locked.status(), result);
        return switch (decision) {
            case CONFLICT -> throw ChannelApiException.stateConflict(
                    "退款单已处于终态，不能变更为 " + result.name());
            case IDEMPOTENT -> new RefundCompletion(locked, null);
            case SUCCEED -> applyTerminal(locked, ChannelRefundStatus.SUCCEEDED, null, now,
                    "succeeded");
            case FAIL -> applyTerminal(locked, ChannelRefundStatus.FAILED,
                    reason == null ? DEFAULT_FAIL_REASON : reason, now, "failed");
        };
    }

    private RefundCompletion completeAutoInTx(String channelRefundNo) {
        LocalDateTime now = ChannelTime.now(clock);
        ChannelRefund locked = refunds.lockByChannelRefundNo(channelRefundNo);
        if (locked == null || locked.status() != ChannelRefundStatus.PROCESSING
                || locked.autoCompleteAt() == null || locked.autoCompleteAt().isAfter(now)) {
            return null;
        }
        RefundResult outcome = testControl.takeBoundRefundOutcome(channelRefundNo);
        if (outcome == null || outcome == RefundResult.SUCCEEDED) {
            return applyTerminal(locked, ChannelRefundStatus.SUCCEEDED, null, now, "succeeded");
        }
        return applyTerminal(locked, ChannelRefundStatus.FAILED, DEFAULT_FAIL_REASON, now, "failed");
    }

    private RefundCompletion applyTerminal(ChannelRefund locked, ChannelRefundStatus status,
                                           String failReason, LocalDateTime now,
                                           String metricEvent) {
        int updated = refunds.markTerminal(locked.id(), status.name(), failReason, now);
        if (updated != 1) {
            throw ChannelApiException.stateConflict("退款单状态更新冲突，请重试");
        }
        testControl.takeBoundRefundOutcome(locked.channelRefundNo());
        ChannelRefund refreshed = refunds.findByChannelRefundNo(locked.channelRefundNo());
        if (refreshed == null) {
            throw new IllegalStateException("退款单更新后未能读取");
        }
        return new RefundCompletion(refreshed, metricEvent);
    }

    private static ValidatedRefund validateCreate(CreateRefundRequest request) {
        if (request == null) {
            throw ChannelApiException.validation("请求体不能为空");
        }
        String merchantRefundNo = request.merchantRefundNo();
        if (merchantRefundNo == null || merchantRefundNo.isBlank()) {
            throw ChannelApiException.validation("merchantRefundNo 不能为空");
        }
        if (merchantRefundNo.length() > MAX_MERCHANT_NO_LENGTH) {
            throw ChannelApiException.validation("merchantRefundNo 长度不能超过 "
                    + MAX_MERCHANT_NO_LENGTH);
        }
        String channelPaymentNo = request.channelPaymentNo();
        if (channelPaymentNo == null || channelPaymentNo.isBlank()) {
            throw ChannelApiException.validation("channelPaymentNo 不能为空");
        }
        if (channelPaymentNo.length() > MAX_MERCHANT_NO_LENGTH) {
            throw ChannelApiException.validation("channelPaymentNo 长度不能超过 "
                    + MAX_MERCHANT_NO_LENGTH);
        }
        if (request.amountCents() == null || request.amountCents() <= 0) {
            throw ChannelApiException.validation("amountCents 必须大于 0");
        }
        String reason = normalizeReason(request.reason());
        return new ValidatedRefund(merchantRefundNo, channelPaymentNo, request.amountCents(), reason);
    }

    private static String normalizeReason(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > MAX_REASON_LENGTH
                ? trimmed.substring(0, MAX_REASON_LENGTH) : trimmed;
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public record RefundCreation(ChannelRefund refund, boolean created) {
    }

    private record RefundCompletion(ChannelRefund refund, String metricEvent) {
    }

    private record ValidatedRefund(String merchantRefundNo, String channelPaymentNo,
                                   long amountCents, String reason) {
    }
}
