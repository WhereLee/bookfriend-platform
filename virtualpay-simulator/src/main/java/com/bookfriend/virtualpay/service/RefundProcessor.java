package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.metrics.VpMetrics;
import com.bookfriend.virtualpay.repo.RefundRepository;
import com.bookfriend.virtualpay.repo.TradeRepository;
import com.bookfriend.virtualpay.repo.VpRefund;
import com.bookfriend.virtualpay.repo.VpTrade;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Simulated channel-side refund processing: PROCESSING refunds become SUCCESS after the configured
 * latency and enqueue a REFUND_SUCCESS callback.
 */
@Service
public class RefundProcessor {

    private static final Logger log = LoggerFactory.getLogger(RefundProcessor.class);
    private static final int BATCH_SIZE = 50;

    private final RefundRepository refundRepository;
    private final TradeRepository tradeRepository;
    private final NotifyService notifyService;
    private final VirtualPayProperties properties;
    private final VpMetrics metrics;
    private final FailureInjection failureInjection;
    private final Clock clock;

    public RefundProcessor(
            RefundRepository refundRepository,
            TradeRepository tradeRepository,
            NotifyService notifyService,
            VirtualPayProperties properties,
            VpMetrics metrics,
            FailureInjection failureInjection,
            Clock clock) {
        this.refundRepository = refundRepository;
        this.tradeRepository = tradeRepository;
        this.notifyService = notifyService;
        this.properties = properties;
        this.metrics = metrics;
        this.failureInjection = failureInjection;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${bf.virtualpay.refund.interval-ms:1000}")
    public void scheduledProcess() {
        processDue();
    }

    public int processDue() {
        Instant cutoff = clock.instant().minusMillis(properties.getRefund().getProcessDelayMs());
        List<VpRefund> due = refundRepository.listProcessingDue(cutoff, BATCH_SIZE);
        int processed = 0;
        for (VpRefund refund : due) {
            if (processOne(refund)) {
                processed++;
            }
        }
        return processed;
    }

    /** Completes one refund when its processing delay elapsed; idempotent via conditional update. */
    public void processIfDue(VpRefund refund) {
        if (!VpRefund.PROCESSING.equals(refund.status())) {
            return;
        }
        Instant dueAt = refund.createdAt().plusMillis(properties.getRefund().getProcessDelayMs());
        if (clock.instant().isBefore(dueAt)) {
            return;
        }
        processOne(refund);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean processOne(VpRefund refund) {
        Instant now = clock.instant();
        VpTrade trade = tradeRepository
                .findByTradeNo(refund.tradeNo())
                .orElseThrow(() -> new IllegalStateException("trade missing for refund " + refund.refundNo()));
        if (failureInjection.refundFail()) {
            // PAY-13: injected channel-side refund failure -> FAILED + REFUND_FAILED callback.
            if (refundRepository.markFailed(refund.refundNo(), now) != 1) {
                return false;
            }
            notifyService.enqueueRefundFailed(refund, trade, now);
            log.warn(
                    "virtualpay refund failed by injection",
                    StructuredArguments.kv("event", "vp_refund_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("refundNo", refund.refundNo()),
                    StructuredArguments.kv("outRefundNo", refund.outRefundNo()));
            return true;
        }
        if (refundRepository.markSuccess(refund.refundNo(), now) != 1) {
            return false;
        }
        notifyService.enqueueRefundSuccess(refund, trade, now);
        metrics.refundSuccess();
        log.info(
                "virtualpay refund succeeded",
                StructuredArguments.kv("event", "vp_refund_success"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("refundNo", refund.refundNo()),
                StructuredArguments.kv("outRefundNo", refund.outRefundNo()),
                StructuredArguments.kv("amountFen", refund.amountFen()));
        return true;
    }
}
