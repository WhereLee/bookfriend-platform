package com.bookfriend.gateway.payment.channel;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * SPI every payment provider adapter implements. All operations are idempotent on the merchant
 * order/refund number ({@code outTradeNo}/{@code outRefundNo}).
 */
public interface PaymentChannel {

    String name();

    PrepayResult prepay(PrepayCommand command);

    TradeQueryResult query(String outTradeNo);

    CloseResult close(String outTradeNo);

    RefundResult refund(RefundCommand command);

    RefundQueryResult queryRefund(String outRefundNo);

    /** Merchant-initiated debit on a signed auto-renew agreement; idempotent per {@code outTradeNo}. */
    DebitResult autoDebit(DebitCommand command);

    /** Cancels a signed agreement (idempotent); returns the current agreement status. */
    String cancelAgreement(String agreementNo);

    /** Verifies callback signature, timestamp window and parses the event; throws {@code ApiException}. */
    CallbackEvent verifyAndParseCallback(byte[] rawBody, Map<String, String> headers);

    ChannelBill fetchBill(LocalDate billDate);

    enum TradeStatus {
        CREATED,
        PAID,
        CLOSED,
        UNKNOWN
    }

    enum CloseOutcome {
        CLOSED,
        ALREADY_PAID
    }

    record PrepayCommand(
            String outTradeNo, long amountFen, String subject, String notifyUrl, Instant expireAt, String outUserId) {}

    record PrepayResult(String channelTradeNo, String payUrl) {}

    record TradeQueryResult(
            String channelTradeNo,
            String outTradeNo,
            TradeStatus status,
            long amountFen,
            Instant paidAt,
            String agreementNo) {}

    record CloseResult(CloseOutcome outcome) {}

    record RefundCommand(String outRefundNo, String outTradeNo, long refundAmountFen, String reason) {}

    record RefundResult(String channelRefundNo, String status) {}

    record RefundQueryResult(String channelRefundNo, String status) {}

    record DebitCommand(String outTradeNo, String agreementNo, long amountFen, String subject, String notifyUrl) {}

    record DebitResult(String channelTradeNo, String status) {}

    record CallbackEvent(
            String notifyId,
            String eventType,
            String tradeNo,
            String outTradeNo,
            long amountFen,
            String refundNo,
            String outRefundNo,
            Long refundAmountFen,
            String agreementNo,
            String status) {

        public static final String TRADE_PAID = "TRADE_PAID";
        public static final String TRADE_CLOSED = "TRADE_CLOSED";
        public static final String REFUND_SUCCESS = "REFUND_SUCCESS";
        public static final String REFUND_FAILED = "REFUND_FAILED";
    }

    record ChannelBill(LocalDate billDate, String checksum, List<BillTrade> trades, List<BillRefund> refunds) {}

    record BillTrade(
            String tradeNo, String outTradeNo, long amountFen, String status, Instant paidAt, String agreementNo) {}

    record BillRefund(String refundNo, String outRefundNo, String tradeNo, long amountFen, String status) {}
}
