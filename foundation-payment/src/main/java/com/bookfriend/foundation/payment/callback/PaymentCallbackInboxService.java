package com.bookfriend.foundation.payment.callback;

import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentCallbackInboxService {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackInboxService.class);
    private static final int MAX_INSERT_ATTEMPTS = 3;
    private static final int CLASSIFY_ATTEMPTS = 2;
    private static final long CLASSIFY_RETRY_DELAY_MS = 20L;

    private final PaymentCallbackMapper callbacks;
    private final PaymentCallbackInboxMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate insertTransaction;

    public PaymentCallbackInboxService(PaymentCallbackMapper callbacks,
                                       PaymentCallbackInboxMetrics metrics,
                                       PlatformTransactionManager transactionManager, Clock clock) {
        this.callbacks = callbacks;
        this.metrics = metrics;
        this.clock = clock;
        this.insertTransaction = new TransactionTemplate(transactionManager);
        this.insertTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public InboxAcceptResult accept(PaymentCallbackInboxEntry entry) {
        LocalDateTime now = LocalDateTime.now(clock);
        for (int attempt = 1; ; attempt++) {
            try {
                InboxAcceptResult result = insertTransaction.execute(status -> store(entry, now));
                if (result == null) {
                    throw new PaymentCallbackExceptions.CallbackConflictException("回调记录写入后未找到");
                }
                if (!result.duplicate()) {
                    metrics.received();
                }
                return result;
            } catch (DuplicateKeyException duplicate) {
                return classifyDuplicate(entry);
            } catch (ConcurrencyFailureException contention) {
                if (attempt >= MAX_INSERT_ATTEMPTS) {
                    throw contention;
                }
                log.warn("payment callback inbox insert contention attempt={}/{} error={}", attempt,
                        MAX_INSERT_ATTEMPTS, contention.getClass().getSimpleName());
            }
        }
    }

    private InboxAcceptResult store(PaymentCallbackInboxEntry entry, LocalDateTime now) {
        PaymentCallbackRecord existing = callbacks.findByPaymentAndExternal(
                entry.paymentNo(), entry.externalTxnId());
        if (existing != null) {
            return duplicateOrConflict(existing, entry.payloadSha256());
        }
        PaymentCallbackRecord otherPayment = callbacks.findByExternalTxnId(entry.externalTxnId());
        if (otherPayment != null) {
            throw new PaymentCallbackExceptions.CallbackConflictException("渠道流水号已关联其他支付单");
        }
        callbacks.insertInbox(entry.paymentNo(), entry.externalTxnId(), entry.payloadSha256(),
                entry.signature(), entry.rawPayload(), entry.signatureTimestamp(),
                entry.signatureNonce(), now, entry.amountCents(), entry.callbackStatus(),
                entry.reason(), now, now);
        PaymentCallbackRecord stored = callbacks.findByPaymentAndExternal(
                entry.paymentNo(), entry.externalTxnId());
        if (stored == null) {
            throw new PaymentCallbackExceptions.CallbackConflictException("回调记录写入后未找到");
        }
        return new InboxAcceptResult(stored.id(), false, stored.status());
    }

    private InboxAcceptResult classifyDuplicate(PaymentCallbackInboxEntry entry) {
        for (int attempt = 1; attempt <= CLASSIFY_ATTEMPTS; attempt++) {
            PaymentCallbackRecord existing = callbacks.findByPaymentAndExternal(
                    entry.paymentNo(), entry.externalTxnId());
            if (existing != null) {
                return duplicateOrConflict(existing, entry.payloadSha256());
            }
            PaymentCallbackRecord otherPayment = callbacks.findByExternalTxnId(
                    entry.externalTxnId());
            if (otherPayment != null) {
                throw new PaymentCallbackExceptions.CallbackConflictException(
                        "渠道流水号已关联其他支付单");
            }
            if (attempt < CLASSIFY_ATTEMPTS) {
                sleepQuietly(CLASSIFY_RETRY_DELAY_MS);
            }
        }
        throw new PaymentCallbackExceptions.CallbackConflictException("回调记录并发冲突，请重试");
    }

    private InboxAcceptResult duplicateOrConflict(PaymentCallbackRecord existing,
                                                  String payloadSha256) {
        if (Objects.equals(existing.payloadSha256(), payloadSha256)) {
            return new InboxAcceptResult(existing.id(), true, existing.status());
        }
        throw new PaymentCallbackExceptions.CallbackConflictException("同一回调键的负载摘要不一致");
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public record InboxAcceptResult(long callbackId, boolean duplicate, String status) {
    }
}
