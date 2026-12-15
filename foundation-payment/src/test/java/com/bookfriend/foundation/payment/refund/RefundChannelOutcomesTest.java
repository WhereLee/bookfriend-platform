package com.bookfriend.foundation.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class RefundChannelOutcomesTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);

    @Test
    void createResponseMapsChannelStatusToResultTokens() {
        assertEquals("SUCCESS", RefundChannelOutcomes.createResult(response("SUCCEEDED")));
        assertEquals("PROCESSING", RefundChannelOutcomes.createResult(response("PROCESSING")));
        assertEquals("FAILED", RefundChannelOutcomes.createResult(response("FAILED")));
        assertEquals("UNKNOWN", RefundChannelOutcomes.createResult(response("REQUESTED")));
        assertEquals("UNKNOWN", RefundChannelOutcomes.createResult(response(null)));
        assertEquals("UNKNOWN", RefundChannelOutcomes.createResult(null));
    }

    @Test
    void queryResponseMapsMissingRecordToUnknown() {
        assertEquals("UNKNOWN", RefundChannelOutcomes.queryResult(null));
        assertEquals("SUCCESS", RefundChannelOutcomes.queryResult(response("SUCCEEDED")));
        assertEquals("PROCESSING", RefundChannelOutcomes.queryResult(response("processing")));
        assertEquals("FAILED", RefundChannelOutcomes.queryResult(response("FAILED")));
    }

    @Test
    void exceptionKindsMapToMetricResults() {
        assertEquals("TIMEOUT", RefundChannelOutcomes.exceptionResult(
                new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT, "t", 0)));
        assertEquals("UNAVAILABLE", RefundChannelOutcomes.exceptionResult(
                new PaymentChannelException(PaymentChannelException.Kind.UNAVAILABLE, "u", 0)));
        assertEquals("CIRCUIT_OPEN", RefundChannelOutcomes.exceptionResult(
                new PaymentChannelException(PaymentChannelException.Kind.CIRCUIT_OPEN, "c", 0)));
        assertEquals("REJECTED", RefundChannelOutcomes.exceptionResult(
                new PaymentChannelException(PaymentChannelException.Kind.REJECTED, "r", 400)));
        assertEquals("UNKNOWN", RefundChannelOutcomes.exceptionResult(
                new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN, "x", 0)));
        assertEquals("UNKNOWN", RefundChannelOutcomes.exceptionResult((PaymentChannelException) null));
    }

    @Test
    void backoffStartsAtBaseDoublesAndCapsAtMax() {
        assertEquals(2000L, RefundChannelOutcomes.backoffMillis(1, 2000L, 60000L));
        assertEquals(4000L, RefundChannelOutcomes.backoffMillis(2, 2000L, 60000L));
        assertEquals(8000L, RefundChannelOutcomes.backoffMillis(3, 2000L, 60000L));
        assertEquals(16000L, RefundChannelOutcomes.backoffMillis(4, 2000L, 60000L));
        assertEquals(32000L, RefundChannelOutcomes.backoffMillis(5, 2000L, 60000L));
        assertEquals(60000L, RefundChannelOutcomes.backoffMillis(6, 2000L, 60000L));
        assertEquals(60000L, RefundChannelOutcomes.backoffMillis(60, 2000L, 60000L));
        assertEquals(50L, RefundChannelOutcomes.backoffMillis(1, 50L, 60000L));
        assertEquals(200L, RefundChannelOutcomes.backoffMillis(3, 50L, 200L));
        assertEquals(1L, RefundChannelOutcomes.backoffMillis(0, 1L, 10L));
    }

    @Test
    void errorTextAndSummaryAreTruncated() {
        PaymentChannelException error = new PaymentChannelException(
                PaymentChannelException.Kind.TIMEOUT, "支付渠道调用超时", 0);
        assertEquals("TIMEOUT: 支付渠道调用超时", RefundChannelOutcomes.errorText(error));
        assertEquals("TIMEOUT", RefundChannelOutcomes.errorText(
                new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT, " ", 0)));
        assertNull(RefundChannelOutcomes.summarize(null));
        String summary = RefundChannelOutcomes.summarize(response("SUCCEEDED"));
        assertTrue(summary.contains("status=SUCCEEDED"));
        assertTrue(summary.contains("channelRefundNo=MREF-1"));
        assertEquals(10, RefundChannelOutcomes.truncate("0123456789abcdef", 10).length());
        assertNull(RefundChannelOutcomes.truncate(null, 10));
        assertEquals("fallback", RefundChannelOutcomes.failReason(response("FAILED"), "fallback"));
        assertEquals("渠道失败", RefundChannelOutcomes.failReason(failed("渠道失败"), "fallback"));
    }

    private static ChannelRefund response(String status) {
        return new ChannelRefund("MREF-1", "REF-1", "MPAY-1", 400L, status, null, null, NOW, NOW);
    }

    private static ChannelRefund failed(String reason) {
        return new ChannelRefund("MREF-1", "REF-1", "MPAY-1", 400L, "FAILED", reason, NOW, NOW,
                NOW);
    }
}
