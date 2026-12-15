package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.CallbackEventType;
import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.domain.PaymentResult;
import com.bookfriend.foundation.mockpay.domain.PaymentStateMachine;
import com.bookfriend.foundation.mockpay.persistence.ChannelPaymentMapper;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import com.bookfriend.foundation.mockpay.web.ChannelApiException;
import com.bookfriend.foundation.mockpay.web.dto.ConfirmPaymentRequest;
import com.bookfriend.foundation.mockpay.web.dto.CreatePaymentRequest;
import java.net.URI;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ChannelPaymentService {

    private static final Logger log = LoggerFactory.getLogger(ChannelPaymentService.class);
    private static final int MAX_MERCHANT_NO_LENGTH = 64;
    private static final int MAX_SUBJECT_LENGTH = 256;
    private static final int MAX_NOTIFY_URL_LENGTH = 512;
    private static final int MAX_REASON_LENGTH = 500;
    private static final int EXPIRE_BATCH = 100;
    private static final int EXPIRE_MAX_BATCHES = 20;

    private final ChannelPaymentMapper payments;
    private final String payUrlBase;
    private final CallbackEnqueuer callbacks;
    private final MockPayMetrics metrics;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public ChannelPaymentService(ChannelPaymentMapper payments, ChannelProperties properties,
                                 CallbackEnqueuer callbacks, MockPayMetrics metrics,
                                 PlatformTransactionManager transactionManager, Clock clock) {
        this.payments = payments;
        String base = properties.getPayUrlBase() == null || properties.getPayUrlBase().isBlank()
                ? "http://mock-payment:8091" : properties.getPayUrlBase().trim();
        this.payUrlBase = base.replaceAll("/+$", "");
        this.callbacks = callbacks;
        this.metrics = metrics;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public PaymentCreation create(CreatePaymentRequest request) {
        ValidatedPayment input = validateCreate(request);
        PaymentCreation result;
        try {
            result = transaction.execute(status -> createInTx(input));
        } catch (DuplicateKeyException duplicate) {
            ChannelPayment existing = payments.findByMerchantPaymentNo(input.merchantPaymentNo());
            if (existing == null) {
                throw ChannelApiException.stateConflict("支付单创建冲突，请重试");
            }
            result = replay(existing, input);
        }
        if (result == null) {
            throw ChannelApiException.stateConflict("支付单创建冲突，请重试");
        }
        if (result.created()) {
            metrics.payment("created");
        }
        return result;
    }

    public ConfirmOutcome confirm(String channelPaymentNo, ConfirmPaymentRequest request) {
        if (request == null) {
            throw ChannelApiException.validation("请求体不能为空");
        }
        PaymentResult result;
        try {
            result = PaymentResult.parse(request.result());
        } catch (IllegalArgumentException error) {
            throw ChannelApiException.validation(error.getMessage());
        }
        String reason = normalizeReason(request.reason());
        ConfirmOutcome outcome = transaction.execute(
                status -> confirmInTx(channelPaymentNo, result, reason));
        if (outcome == null) {
            throw ChannelApiException.stateConflict("支付单状态更新冲突，请重试");
        }
        if (outcome.metricEvent() != null) {
            metrics.payment(outcome.metricEvent());
        }
        return outcome;
    }

    public ChannelPayment get(String channelPaymentNo) {
        ChannelPayment payment = payments.findByChannelPaymentNo(channelPaymentNo);
        if (payment == null) {
            throw ChannelApiException.notFound("支付单不存在");
        }
        return payment;
    }

    public ChannelPayment find(String channelPaymentNo) {
        return payments.findByChannelPaymentNo(channelPaymentNo);
    }

    public ChannelPayment getByMerchant(String merchantPaymentNo) {
        ChannelPayment payment = payments.findByMerchantPaymentNo(merchantPaymentNo);
        if (payment == null) {
            throw ChannelApiException.notFound("支付单不存在");
        }
        return payment;
    }

    public int expireOverdue() {
        LocalDateTime now = ChannelTime.now(clock);
        int total = 0;
        for (int batch = 0; batch < EXPIRE_MAX_BATCHES; batch++) {
            List<Long> candidateIds = payments.findExpiredCandidateIds(now, EXPIRE_BATCH);
            if (candidateIds == null || candidateIds.isEmpty()) {
                break;
            }
            for (Long id : candidateIds) {
                if (id != null) {
                    total += payments.expireIfDue(id, now);
                }
            }
            if (candidateIds.size() < EXPIRE_BATCH) {
                break;
            }
        }
        if (total > 0) {
            metrics.payment("expired", total);
            log.info("mockpay expired {} payment orders", total);
        }
        return total;
    }

    private PaymentCreation createInTx(ValidatedPayment input) {
        LocalDateTime now = ChannelTime.now(clock);
        ChannelPayment existing = payments.findByMerchantPaymentNo(input.merchantPaymentNo());
        if (existing != null) {
            return replay(existing, input);
        }
        String channelPaymentNo = "MPAY-" + newId();
        String payUrl = payUrlBase + "/mockpay/cashier/" + channelPaymentNo;
        payments.insert(channelPaymentNo, input.merchantPaymentNo(), input.amountCents(),
                input.subject(), payUrl, input.expireAt(), input.notifyUrl(), now);
        ChannelPayment created = payments.findByChannelPaymentNo(channelPaymentNo);
        if (created == null) {
            throw new IllegalStateException("支付单创建后未能读取");
        }
        return new PaymentCreation(created, true);
    }

    private PaymentCreation replay(ChannelPayment existing, ValidatedPayment input) {
        if (existing.amountCents() != input.amountCents()
                || !existing.expireAt().truncatedTo(ChronoUnit.MILLIS).equals(input.expireAt())
                || !existing.notifyUrl().equals(input.notifyUrl())) {
            throw ChannelApiException.idempotencyConflict("幂等键冲突：支付单参数不一致");
        }
        return new PaymentCreation(existing, false);
    }

    private ConfirmOutcome confirmInTx(String channelPaymentNo, PaymentResult result, String reason) {
        LocalDateTime now = ChannelTime.now(clock);
        ChannelPayment locked = payments.lockByChannelPaymentNo(channelPaymentNo);
        if (locked == null) {
            throw ChannelApiException.notFound("支付单不存在");
        }
        PaymentStateMachine.Decision decision = PaymentStateMachine.decide(locked.status(), result);
        return switch (decision) {
            case CONFLICT -> throw ChannelApiException.stateConflict("支付单已支付成功，不能确认失败");
            case IDEMPOTENT -> new ConfirmOutcome(locked, null);
            case PAY -> markPaidAndEnqueue(locked, now, "paid");
            case LATE_PAY -> markPaidAndEnqueue(locked, now, "late_paid");
            case FAIL -> markFailedAndEnqueue(locked, reason, now);
        };
    }

    private ConfirmOutcome markPaidAndEnqueue(ChannelPayment locked, LocalDateTime now,
                                              String metricEvent) {
        String externalTxnId = "MPTXN-" + newId();
        payments.markPaid(locked.id(), externalTxnId, now);
        ChannelPayment updated = payments.findByChannelPaymentNo(locked.channelPaymentNo());
        if (updated == null) {
            throw new IllegalStateException("支付单更新后未能读取");
        }
        LocalDateTime occurredAt = updated.paidAt() == null ? now : updated.paidAt();
        callbacks.enqueuePaymentEvent(updated, CallbackEventType.PAYMENT_SUCCEEDED, null,
                occurredAt);
        return new ConfirmOutcome(updated, metricEvent);
    }

    private ConfirmOutcome markFailedAndEnqueue(ChannelPayment locked, String reason,
                                                LocalDateTime now) {
        String externalTxnId = "MPFAIL-" + newId();
        String failReason = reason == null ? "PAYMENT_FAILED" : reason;
        payments.markFailed(locked.id(), externalTxnId, failReason, now);
        ChannelPayment updated = payments.findByChannelPaymentNo(locked.channelPaymentNo());
        if (updated == null) {
            throw new IllegalStateException("支付单更新后未能读取");
        }
        callbacks.enqueuePaymentEvent(updated, CallbackEventType.PAYMENT_FAILED, failReason, now);
        return new ConfirmOutcome(updated, "failed");
    }

    private static ValidatedPayment validateCreate(CreatePaymentRequest request) {
        if (request == null) {
            throw ChannelApiException.validation("请求体不能为空");
        }
        String merchantPaymentNo = request.merchantPaymentNo();
        if (merchantPaymentNo == null || merchantPaymentNo.isBlank()) {
            throw ChannelApiException.validation("merchantPaymentNo 不能为空");
        }
        if (merchantPaymentNo.length() > MAX_MERCHANT_NO_LENGTH) {
            throw ChannelApiException.validation("merchantPaymentNo 长度不能超过 "
                    + MAX_MERCHANT_NO_LENGTH);
        }
        if (request.amountCents() == null || request.amountCents() <= 0) {
            throw ChannelApiException.validation("amountCents 必须大于 0");
        }
        if (request.expireAt() == null) {
            throw ChannelApiException.validation("expireAt 不能为空");
        }
        String subject = request.subject();
        if (subject != null && subject.length() > MAX_SUBJECT_LENGTH) {
            throw ChannelApiException.validation("subject 长度不能超过 " + MAX_SUBJECT_LENGTH);
        }
        String notifyUrl = validateNotifyUrl(request.notifyUrl());
        return new ValidatedPayment(merchantPaymentNo, request.amountCents(), subject,
                request.expireAt().truncatedTo(ChronoUnit.MILLIS), notifyUrl);
    }

    private static String validateNotifyUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ChannelApiException.validation("notifyUrl 不能为空");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_NOTIFY_URL_LENGTH) {
            throw ChannelApiException.validation("notifyUrl 长度不能超过 " + MAX_NOTIFY_URL_LENGTH);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException error) {
            throw ChannelApiException.validation("notifyUrl 不合法");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw ChannelApiException.validation("notifyUrl 必须为 http 或 https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw ChannelApiException.validation("notifyUrl 缺少主机名");
        }
        if (uri.getRawFragment() != null) {
            throw ChannelApiException.validation("notifyUrl 不能包含 fragment");
        }
        try {
            PaymentChannelProtocol.callbackTarget(trimmed);
        } catch (IllegalArgumentException error) {
            throw ChannelApiException.validation("notifyUrl 缺少路径");
        }
        return trimmed;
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

    public record PaymentCreation(ChannelPayment payment, boolean created) {
    }

    public record ConfirmOutcome(ChannelPayment payment, String metricEvent) {
    }

    private record ValidatedPayment(String merchantPaymentNo, long amountCents, String subject,
                                    LocalDateTime expireAt, String notifyUrl) {
    }
}
