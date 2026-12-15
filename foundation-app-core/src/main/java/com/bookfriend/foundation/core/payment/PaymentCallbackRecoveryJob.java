package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import com.bookfriend.foundation.payment.service.PaymentService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PaymentCallbackRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackRecoveryJob.class);

    private final PaymentCallbackMapper callbacks;
    private final PaymentService payments;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final long graceSeconds;
    private final int maxRecords;

    public PaymentCallbackRecoveryJob(
            PaymentCallbackMapper callbacks,
            PaymentService payments,
            MeterRegistry metrics,
            Clock clock,
            @Value("${bookfriend.payment.callback-recovery-grace-seconds:30}") long graceSeconds,
            @Value("${bookfriend.payment.callback-recovery-max-records:50}") int maxRecords) {
        this.callbacks = callbacks;
        this.payments = payments;
        this.metrics = metrics;
        this.clock = clock;
        this.graceSeconds = Math.max(0L, graceSeconds);
        this.maxRecords = Math.max(1, maxRecords);
    }

    @Scheduled(initialDelayString = "${bookfriend.payment.callback-recovery-initial-delay-ms:30000}",
            fixedDelayString = "${bookfriend.payment.callback-recovery-poll-ms:60000}")
    public void poll() {
        try {
            runOnce();
        } catch (RuntimeException error) {
            log.warn("payment callback recovery poll failed error={}",
                    error.getClass().getSimpleName());
        }
    }

    public int runOnce() {
        LocalDateTime cutoff = LocalDateTime.now(clock).minusSeconds(graceSeconds);
        List<PaymentCallbackRecord> records = callbacks.findUnappliedBefore(cutoff, maxRecords);
        int recovered = 0;
        for (PaymentCallbackRecord record : records) {
            if (record.amountCents() == null || record.callbackStatus() == null) {
                continue;
            }
            try {
                payments.applyCallback(new PaymentService.CallbackCommand(
                        record.paymentNo(), record.externalTxnId(), record.amountCents(),
                        record.callbackStatus(), record.reason()), record.payloadSha256(),
                        record.signature());
                recovered++;
                metrics.counter("payment_callback_recovered_total").increment();
            } catch (RuntimeException error) {
                metrics.counter("payment_callback_recovery_failed_total").increment();
                log.warn("payment callback recovery failed paymentNo={} externalTxnId={} error={}",
                        record.paymentNo(), record.externalTxnId(),
                        error.getClass().getSimpleName());
            }
        }
        return recovered;
    }
}
