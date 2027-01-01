package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelException;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.channel.VirtualPayChannel;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Payment maintenance jobs: prepay compensation for stale CREATED orders, active query for PAYING
 * orders (repair missed callbacks), closing of expired orders (with close-race detection) and
 * refund query for stuck APPLYING refunds. Every path converges through the idempotent fulfilment.
 */
@Service
public class PaymentMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(PaymentMaintenanceService.class);
    private static final int BATCH_SIZE = 50;

    private final PaymentOrderMapper orderMapper;
    private final RefundOrderMapper refundOrderMapper;
    private final PaymentChannelRegistry channelRegistry;
    private final PaymentFulfillmentService fulfillmentService;
    private final PaymentProperties properties;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public PaymentMaintenanceService(
            PaymentOrderMapper orderMapper,
            RefundOrderMapper refundOrderMapper,
            PaymentChannelRegistry channelRegistry,
            PaymentFulfillmentService fulfillmentService,
            PaymentProperties properties,
            GatewayMetrics metrics,
            Clock clock) {
        this.orderMapper = orderMapper;
        this.refundOrderMapper = refundOrderMapper;
        this.channelRegistry = channelRegistry;
        this.fulfillmentService = fulfillmentService;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** PAYMENT_REPAIR entrypoint: prepay compensation + active query + refund query. */
    public int runRepair() {
        return repairCreated() + queryPaying() + repairApplyingRefunds();
    }

    /** PAYMENT_CLOSE entrypoint: closes expired PAYING orders at the channel. */
    public int runClose() {
        return closeExpired();
    }

    /** Re-prepays CREATED orders older than {@code prepay-repair-after-seconds} with the same outTradeNo. */
    public int repairCreated() {
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(properties.getPrepayRepairAfterSeconds());
        List<PaymentOrderRow> stale = orderMapper.selectCreatedBefore(cutoff, now, BATCH_SIZE);
        PaymentChannel channel = channelRegistry.current();
        int repaired = 0;
        for (PaymentOrderRow order : stale) {
            try {
                PaymentChannel.PrepayResult prepay = channel.prepay(new PaymentChannel.PrepayCommand(
                        order.getOrderNo(),
                        order.getAmountFen(),
                        "BookFriend " + order.getProductCode(),
                        properties.getPublicBaseUrl() + VirtualPayChannel.WEBHOOK_PATH,
                        order.getExpireAt(),
                        "PLAN".equals(order.getProductType()) && "PURCHASE".equals(order.getPurpose())
                                ? Long.toString(order.getUserId())
                                : null));
                if (orderMapper.markPaying(order.getOrderNo(), prepay.channelTradeNo(), prepay.payUrl(), now) == 1) {
                    repaired++;
                    metrics.paymentRepair("PREPAID");
                    metrics.paymentOrder("PAYING");
                    log.info(
                            "stale payment order re-prepaid",
                            StructuredArguments.kv("event", "payment_repair_prepaid"),
                            StructuredArguments.kv("outcome", "ok"),
                            StructuredArguments.kv("orderNo", order.getOrderNo()),
                            StructuredArguments.kv("channelTradeNo", prepay.channelTradeNo()));
                }
            } catch (PaymentChannelException e) {
                metrics.paymentRepair("PREPAY_FAILED");
                log.warn(
                        "payment prepay repair failed",
                        StructuredArguments.kv("event", "payment_repair_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("orderNo", order.getOrderNo()),
                        StructuredArguments.kv("reason", e.code()));
            }
        }
        return repaired;
    }

    /** Queries the channel for PAYING orders whose callback is overdue, or which have expired. */
    public int queryPaying() {
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(properties.getPayingQueryAfterSeconds());
        List<PaymentOrderRow> candidates = orderMapper.selectPayingForQuery(now, cutoff, BATCH_SIZE);
        PaymentChannel channel = channelRegistry.current();
        int resolved = 0;
        for (PaymentOrderRow order : candidates) {
            try {
                PaymentChannel.TradeQueryResult result = channel.query(order.getOrderNo());
                if (result.status() == PaymentChannel.TradeStatus.PAID) {
                    boolean fulfilled = fulfillmentService.onTradePaidFromQuery(
                            order.getOrderNo(),
                            result.channelTradeNo(),
                            result.amountFen(),
                            result.paidAt(),
                            "QUERY",
                            result.agreementNo());
                    if (fulfilled) {
                        resolved++;
                        metrics.paymentRepair("PAID_FOUND");
                        log.info(
                                "missed payment callback repaired by query",
                                StructuredArguments.kv("event", "payment_repair_paid"),
                                StructuredArguments.kv("outcome", "ok"),
                                StructuredArguments.kv("orderNo", order.getOrderNo()),
                                StructuredArguments.kv("repairedBy", "QUERY"));
                    }
                } else if (result.status() == PaymentChannel.TradeStatus.CLOSED) {
                    if (orderMapper.markClosed(order.getOrderNo(), now) == 1) {
                        resolved++;
                        metrics.paymentRepair("CLOSED_FOUND");
                        metrics.paymentOrder("CLOSED");
                        log.info(
                                "channel reports trade closed; local order closed",
                                StructuredArguments.kv("event", "payment_order_closed"),
                                StructuredArguments.kv("outcome", "ok"),
                                StructuredArguments.kv("orderNo", order.getOrderNo()),
                                StructuredArguments.kv("source", "QUERY"));
                    }
                }
            } catch (PaymentChannelException e) {
                metrics.paymentRepair("QUERY_FAILED");
                log.warn(
                        "payment query repair failed",
                        StructuredArguments.kv("event", "payment_repair_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("orderNo", order.getOrderNo()),
                        StructuredArguments.kv("reason", e.code()));
            }
        }
        return resolved;
    }

    /** Closes PAYING orders past their expiry; TRADE_ALREADY_PAID is fulfilled (close race), never dropped. */
    public int closeExpired() {
        Instant now = clock.instant();
        // PAY-7: expired CREATED orders never reached the channel, so close them locally first.
        int closed = orderMapper.closeExpiredCreated(now);
        if (closed > 0) {
            metrics.paymentOrder("CLOSED");
            log.info(
                    "expired created payment orders closed locally",
                    StructuredArguments.kv("event", "payment_order_closed"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("count", closed),
                    StructuredArguments.kv("source", "CLOSE_JOB_CREATED"));
        }
        List<PaymentOrderRow> expired = orderMapper.selectPayingExpired(now, BATCH_SIZE);
        PaymentChannel channel = channelRegistry.current();
        for (PaymentOrderRow order : expired) {
            try {
                PaymentChannel.CloseResult result = channel.close(order.getOrderNo());
                if (result.outcome() == PaymentChannel.CloseOutcome.CLOSED) {
                    if (orderMapper.markClosed(order.getOrderNo(), now) == 1) {
                        closed++;
                        metrics.paymentRepair("CLOSED");
                        metrics.paymentOrder("CLOSED");
                        log.info(
                                "expired payment order closed",
                                StructuredArguments.kv("event", "payment_order_closed"),
                                StructuredArguments.kv("outcome", "ok"),
                                StructuredArguments.kv("orderNo", order.getOrderNo()),
                                StructuredArguments.kv("source", "CLOSE_JOB"));
                    }
                } else {
                    settleCloseRace(order);
                    closed++;
                }
            } catch (PaymentChannelException e) {
                metrics.paymentRepair("CLOSE_FAILED");
                log.warn(
                        "payment close failed",
                        StructuredArguments.kv("event", "payment_repair_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("orderNo", order.getOrderNo()),
                        StructuredArguments.kv("reason", e.code()));
            }
        }
        return closed;
    }

    /** Channel refused to close because the trade is paid: query and fulfil instead of discarding funds. */
    private void settleCloseRace(PaymentOrderRow order) {
        PaymentChannel channel = channelRegistry.current();
        try {
            PaymentChannel.TradeQueryResult result = channel.query(order.getOrderNo());
            if (result.status() == PaymentChannel.TradeStatus.PAID) {
                boolean fulfilled = fulfillmentService.onTradePaidFromQuery(
                        order.getOrderNo(),
                        result.channelTradeNo(),
                        result.amountFen(),
                        result.paidAt(),
                        "QUERY",
                        result.agreementNo());
                metrics.paymentRepair("CLOSE_RACE_PAID");
                if (fulfilled) {
                    log.warn(
                            "close race settled: channel already paid the expired order",
                            StructuredArguments.kv("event", "payment_close_race_paid"),
                            StructuredArguments.kv("outcome", "degraded"),
                            StructuredArguments.kv("orderNo", order.getOrderNo()),
                            StructuredArguments.kv("repairedBy", "QUERY"));
                }
            } else {
                log.warn(
                        "close race: channel refused close but trade is not PAID yet",
                        StructuredArguments.kv("event", "payment_repair_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("orderNo", order.getOrderNo()),
                        StructuredArguments.kv("status", result.status()));
            }
        } catch (PaymentChannelException e) {
            metrics.paymentRepair("CLOSE_RACE_QUERY_FAILED");
            log.warn(
                    "close race follow-up query failed",
                    StructuredArguments.kv("event", "payment_repair_failed"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("orderNo", order.getOrderNo()),
                    StructuredArguments.kv("reason", e.code()));
        }
    }

    /** Queries the channel for APPLYING refunds older than {@code refund-query-after-seconds}. */
    public int repairApplyingRefunds() {
        Instant cutoff = clock.instant().minusSeconds(properties.getRefundQueryAfterSeconds());
        List<RefundOrderRow> applying = refundOrderMapper.selectApplyingBefore(cutoff, BATCH_SIZE);
        PaymentChannel channel = channelRegistry.current();
        int resolved = 0;
        for (RefundOrderRow refund : applying) {
            try {
                PaymentChannel.RefundQueryResult result = channel.queryRefund(refund.getRefundNo());
                if ("SUCCESS".equals(result.status())) {
                    if (fulfillmentService.confirmRefundSuccess(
                            refund.getRefundNo(), result.channelRefundNo(), "QUERY")) {
                        resolved++;
                        metrics.paymentRepair("REFUND_SUCCESS");
                        log.info(
                                "refund confirmed by channel query",
                                StructuredArguments.kv("event", "payment_repair_refund_success"),
                                StructuredArguments.kv("outcome", "ok"),
                                StructuredArguments.kv("refundNo", refund.getRefundNo()));
                    }
                } else if ("FAILED".equals(result.status())) {
                    if (fulfillmentService.markRefundFailed(
                            refund.getRefundNo(), result.channelRefundNo(), "CHANNEL_REFUND_FAILED")) {
                        resolved++;
                        metrics.paymentRepair("REFUND_FAILED");
                    }
                }
            } catch (PaymentChannelException e) {
                metrics.paymentRepair("REFUND_QUERY_FAILED");
                log.warn(
                        "refund query repair failed",
                        StructuredArguments.kv("event", "payment_repair_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("refundNo", refund.getRefundNo()),
                        StructuredArguments.kv("reason", e.code()));
            }
        }
        return resolved;
    }
}
