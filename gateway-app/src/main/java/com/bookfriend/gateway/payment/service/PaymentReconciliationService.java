package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelException;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import com.bookfriend.gateway.port.ReconciliationSink;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Payment reconciliation (merchant orders/refunds vs channel daily bill). Diffs are written as
 * {@code reconciliation_items(kind=PAYMENT, status=OPEN)} and never mutate orders or ledger; the
 * only automatic action is the idempotent {@code onTradePaid} repair for channel-paid orders.
 */
@Service
public class PaymentReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliationService.class);
    private static final Set<String> PAID_FAMILY = Set.of("PAID", "PARTIAL_REFUNDED", "REFUNDED");
    private static final long FEN_TO_MICROS = 10_000L;
    private static final int NOTE_MAX = 255;

    private final PaymentChannelRegistry channelRegistry;
    private final PaymentOrderMapper orderMapper;
    private final RefundOrderMapper refundOrderMapper;
    private final PaymentFulfillmentService fulfillmentService;
    private final ReconciliationSink reconciliationSink;
    private final GatewayMetrics metrics;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public PaymentReconciliationService(
            PaymentChannelRegistry channelRegistry,
            PaymentOrderMapper orderMapper,
            RefundOrderMapper refundOrderMapper,
            PaymentFulfillmentService fulfillmentService,
            ReconciliationSink reconciliationSink,
            GatewayMetrics metrics,
            BusinessCalendar calendar,
            Clock clock) {
        this.channelRegistry = channelRegistry;
        this.orderMapper = orderMapper;
        this.refundOrderMapper = refundOrderMapper;
        this.fulfillmentService = fulfillmentService;
        this.reconciliationSink = reconciliationSink;
        this.metrics = metrics;
        this.calendar = calendar;
        this.clock = clock;
    }

    /** Runs the payment reconciliation for one business date and returns the number of new diff items. */
    public int run(LocalDate bizDate) {
        PaymentChannel channel = channelRegistry.current();
        PaymentChannel.ChannelBill bill;
        try {
            bill = channel.fetchBill(bizDate);
        } catch (PaymentChannelException e) {
            throw new ApiException(ErrorCode.PAYMENT_CHANNEL_UNAVAILABLE, "无法获取渠道日账单");
        }
        Instant now = clock.instant();
        Instant from = calendar.startOfDay(bizDate);
        Instant to = calendar.endOfDay(bizDate);
        long runId = reconciliationSink.ensureRun("PAYMENT", bizDate, now);
        int created = 0;

        Map<String, PaymentChannel.BillTrade> billTrades = new LinkedHashMap<>();
        Map<String, String> tradeNoToOutTradeNo = new LinkedHashMap<>();
        for (PaymentChannel.BillTrade trade : bill.trades()) {
            billTrades.put(trade.outTradeNo(), trade);
            tradeNoToOutTradeNo.put(trade.tradeNo(), trade.outTradeNo());
        }
        for (PaymentChannel.BillTrade billTrade : bill.trades()) {
            if (!"PAID".equals(billTrade.status())) {
                continue;
            }
            PaymentOrderRow local = orderMapper.selectByOrderNo(billTrade.outTradeNo());
            if (local == null) {
                created += diff(
                        runId,
                        billTrade.outTradeNo(),
                        0L,
                        fenToMicros(billTrade.amountFen()),
                        "LONG_PAID_UNKNOWN_ORDER",
                        "channel paid but local order missing",
                        now);
                continue;
            }
            if (local.getAmountFen() != billTrade.amountFen()) {
                created += diff(
                        runId,
                        local.getOrderNo(),
                        fenToMicros(local.getAmountFen()),
                        fenToMicros(billTrade.amountFen()),
                        "AMOUNT_MISMATCH",
                        "local amount differs from channel bill",
                        now);
                continue;
            }
            if (!PAID_FAMILY.contains(local.getStatus())) {
                try {
                    boolean fulfilled = fulfillmentService.onTradePaidFromQuery(
                            local.getOrderNo(),
                            billTrade.tradeNo(),
                            billTrade.amountFen(),
                            billTrade.paidAt(),
                            "RECON",
                            billTrade.agreementNo());
                    if (fulfilled) {
                        // PAY-16: the auto-repair healed the order; record it as resolved history
                        // instead of an OPEN diff that ops has to ignore later.
                        reconciliationSink.insertItem(new ReconciliationSink.NewReconItem(
                                runId,
                                "PAYMENT",
                                null,
                                local.getOrderNo(),
                                0L,
                                fenToMicros(billTrade.amountFen()),
                                -fenToMicros(billTrade.amountFen()),
                                "LONG_PAID_REPAIRED",
                                "RESOLVED",
                                "channel paid, local unfulfilled; repaired by RECON",
                                now,
                                null));
                    } else {
                        created += diff(
                                runId,
                                local.getOrderNo(),
                                0L,
                                fenToMicros(billTrade.amountFen()),
                                "LONG_PAID_REPAIRED",
                                "already fulfilled",
                                now);
                    }
                } catch (RuntimeException e) {
                    created += diff(
                            runId,
                            local.getOrderNo(),
                            0L,
                            fenToMicros(billTrade.amountFen()),
                            "LONG_PAID_NOT_FULFILLED",
                            "auto repair failed: " + e.getClass().getSimpleName(),
                            now);
                }
            }
        }

        for (PaymentOrderRow local : orderMapper.selectPaidBetween(from, to)) {
            PaymentChannel.BillTrade billTrade = billTrades.get(local.getOrderNo());
            if (billTrade == null || !"PAID".equals(billTrade.status())) {
                created += diff(
                        runId,
                        local.getOrderNo(),
                        fenToMicros(local.getAmountFen()),
                        0L,
                        "SHORT_LOCAL_PAID_NOT_IN_CHANNEL",
                        "local PAID but channel bill has no PAID trade",
                        now);
            }
        }

        Map<String, PaymentChannel.BillRefund> billRefunds = new LinkedHashMap<>();
        for (PaymentChannel.BillRefund billRefund : bill.refunds()) {
            billRefunds.put(billRefund.outRefundNo(), billRefund);
        }
        for (PaymentChannel.BillRefund billRefund : bill.refunds()) {
            if (!"SUCCESS".equals(billRefund.status())) {
                continue;
            }
            RefundOrderRow localRefund = refundOrderMapper.selectByRefundNo(billRefund.outRefundNo());
            long localMicros = localRefund == null ? 0L : fenToMicros(localRefund.getAmountFen());
            if (localRefund == null || !"SUCCESS".equals(localRefund.getStatus())) {
                String orderKey = localRefund != null
                        ? localRefund.getOrderNo()
                        : tradeNoToOutTradeNo.getOrDefault(billRefund.tradeNo(), billRefund.tradeNo());
                created += diff(
                        runId,
                        orderKey,
                        localMicros,
                        fenToMicros(billRefund.amountFen()),
                        "REFUND_DIFF_CHANNEL_ONLY",
                        "channel refund SUCCESS but local refund not SUCCESS (" + billRefund.outRefundNo() + ")",
                        now);
            } else if (localRefund.getAmountFen() != billRefund.amountFen()) {
                created += diff(
                        runId,
                        localRefund.getOrderNo(),
                        localMicros,
                        fenToMicros(billRefund.amountFen()),
                        "REFUND_AMOUNT_MISMATCH",
                        "local refund amount differs from channel (" + billRefund.outRefundNo() + ")",
                        now);
            }
        }
        for (RefundOrderRow localRefund : refundOrderMapper.selectSuccessBetween(from, to)) {
            if (!billRefunds.containsKey(localRefund.getRefundNo())) {
                created += diff(
                        runId,
                        localRefund.getOrderNo(),
                        fenToMicros(localRefund.getAmountFen()),
                        0L,
                        "REFUND_DIFF_LOCAL_ONLY",
                        "local refund SUCCESS but channel bill has no SUCCESS refund (" + localRefund.getRefundNo()
                                + ")",
                        now);
            }
        }
        log.info(
                "payment reconciliation finished",
                StructuredArguments.kv("event", "payment_recon_finished"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("bizDate", bizDate.toString()),
                StructuredArguments.kv("diffItemsCreated", created));
        return created;
    }

    private int diff(
            long runId, String orderNo, long localMicros, long externalMicros, String type, String note, Instant now) {
        // PAY-6: dedupe by (run, stable key) so a rerun (even after the item was resolved) and
        // concurrent runs cannot open a second diff; the DB unique index backstops the count check.
        String dedupeKey = type + ":" + orderNo;
        if (dedupeKey.length() > 64) {
            dedupeKey = dedupeKey.substring(0, 64);
        }
        if (reconciliationSink.countByDedupe(runId, dedupeKey) > 0) {
            return 0;
        }
        String safeNote = note.length() <= NOTE_MAX ? note : note.substring(0, NOTE_MAX);
        try {
            reconciliationSink.insertItem(new ReconciliationSink.NewReconItem(
                    runId,
                    "PAYMENT",
                    null,
                    orderNo,
                    localMicros,
                    externalMicros,
                    localMicros - externalMicros,
                    type,
                    "OPEN",
                    safeNote,
                    now,
                    dedupeKey));
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            return 0;
        }
        metrics.reconDiffOpen("PAYMENT", type);
        log.warn(
                "payment reconciliation diff created",
                StructuredArguments.kv("event", "recon_diff_created"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("kind", "PAYMENT"),
                StructuredArguments.kv("itemType", type),
                StructuredArguments.kv("orderNo", orderNo),
                StructuredArguments.kv("diffMicros", localMicros - externalMicros));
        return 1;
    }

    private static long fenToMicros(long fen) {
        return fen * FEN_TO_MICROS;
    }
}
